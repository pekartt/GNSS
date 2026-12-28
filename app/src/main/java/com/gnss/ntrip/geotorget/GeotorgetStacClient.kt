package com.gnss.ntrip.geotorget

import android.graphics.Bitmap
import android.util.Base64
import com.gnss.ntrip.data.GeotorgetSettings
import com.gnss.ntrip.geodesy.Sweref99TmConverter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

data class StacOrtofotoItem(
    val id: String,
    val collection: String,
    val dataHref: String,
    val thumbnailHref: String?,
    val flygar: Int,
    val resolutionM: Double,
    val spectralType: String,
    val projCode: String,
    val minEasting: Double,
    val minNorthing: Double,
    val maxEasting: Double,
    val maxNorthing: Double
)

data class OrtofotoTile(
    val bitmap: Bitmap,
    val minEasting: Double,
    val minNorthing: Double,
    val maxEasting: Double,
    val maxNorthing: Double,
    val layer: String
)

/**
 * Klient för Lantmäteriets avgiftsfria produkt "Ortofoto Nedladdning" via STAC-API
 * (https://api.lantmateriet.se/stac-bild/v1) och Cloud Optimized GeoTIFF (COG) i SWEREF 99 TM (EPSG:3006).
 *
 * - Söker upp nyaste kostnadsfria ortofoto i SWEREF 99 TM som täcker aktuell punkt
 * - Hämtar enbart de få COG-rutor som behövs via HTTP Range-förfrågningar med HTTP Basic Auth
 */
object GeotorgetStacClient {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 20_000

    fun buildSearchUrl(baseUrl: String, latDeg: Double, lonDeg: Double): String {
        val clean = baseUrl.trim().trimEnd('/')
        val d = 0.0005
        val bbox = String.format(
            Locale.US,
            "%.6f,%.6f,%.6f,%.6f",
            lonDeg - d,
            latDeg - d,
            lonDeg + d,
            latDeg + d
        )
        return "$clean/search?bbox=$bbox&limit=25"
    }

    /**
     * Tolkar STAC FeatureCollection JSON och väljer bästa avgiftsfria ortofoto i SWEREF 99 TM
     * (filtrerar bort betaltjänsten orto-dsm-cog / Sant ortofoto och föredrar färg + senaste år + högst upplösning).
     */
    fun selectBestOrtofotoItem(
        searchJson: String,
        targetNorthing: Double,
        targetEasting: Double
    ): StacOrtofotoItem? {
        val root = JSONObject(searchJson)
        val features = root.optJSONArray("features") ?: return null
        val candidates = mutableListOf<StacOrtofotoItem>()

        for (i in 0 until features.length()) {
            val feat = features.optJSONObject(i) ?: continue
            val id = feat.optString("id", "")
            val collection = feat.optString("collection", "")
            val props = feat.optJSONObject("properties") ?: continue
            val assets = feat.optJSONObject("assets") ?: continue
            val dataAsset = assets.optJSONObject("data") ?: continue
            val href = dataAsset.optString("href", "")
            if (href.isBlank()) continue

            // Filtrera bort avgiftsbelagda "Sant ortofoto / Ythöjdmodell" (orto-dsm-cog / orto-yhm)
            if (collection.equals("orto-dsm-cog", ignoreCase = true) ||
                href.contains("/orto-yhm/", ignoreCase = true)
            ) {
                continue
            }

            val projCode = dataAsset.optString("proj:code", "")
                .ifBlank { props.optString("proj:code", "") }
            if (!projCode.equals("EPSG:3006", ignoreCase = true)) continue

            val projBbox = dataAsset.optJSONArray("proj:bbox") ?: props.optJSONArray("proj:bbox") ?: continue
            if (projBbox.length() < 4) continue
            val minE = projBbox.optDouble(0, Double.NaN)
            val minN = projBbox.optDouble(1, Double.NaN)
            val maxE = projBbox.optDouble(2, Double.NaN)
            val maxN = projBbox.optDouble(3, Double.NaN)
            if (minE.isNaN() || minN.isNaN() || maxE.isNaN() || maxN.isNaN()) continue

            // Kontrollera att SWEREF 99 TM-rutan faktiskt täcker vår punkt
            if (targetEasting < minE || targetEasting > maxE ||
                targetNorthing < minN || targetNorthing > maxN
            ) {
                continue
            }

            val flygar = props.optInt("flygar", 0)
            val res = props.optDouble("upplosning", 1.0)
            val spectral = props.optString("spektraltyp", "").lowercase(Locale.US)
            val thumbHref = assets.optJSONObject("thumbnail")?.optString("href", "")?.takeIf { it.isNotBlank() }

            candidates.add(
                StacOrtofotoItem(
                    id = id,
                    collection = collection,
                    dataHref = href,
                    thumbnailHref = thumbHref,
                    flygar = flygar,
                    resolutionM = res,
                    spectralType = spectral,
                    projCode = projCode,
                    minEasting = minE,
                    minNorthing = minN,
                    maxEasting = maxE,
                    maxNorthing = maxN
                )
            )
        }

        return candidates.sortedWith(
            compareByDescending<StacOrtofotoItem> { isColorSpectral(it.spectralType) }
                .thenByDescending { it.flygar }
                .thenBy { it.resolutionM }
        ).firstOrNull()
    }

    private fun isColorSpectral(spectral: String): Boolean {
        return spectral.contains("rgb") || spectral.contains("farg") || spectral.contains("färg")
    }

    /**
     * Hämtar ett högupplöst utsnitt ur Lantmäteriets Ortofoto Nedladdning (COG i SWEREF 99 TM)
     * centrerat på (centerEasting, centerNorthing).
     */
    suspend fun fetchOrtofoto(
        settings: GeotorgetSettings,
        centerNorthing: Double,
        centerEasting: Double,
        halfSpanMeters: Double,
        sizePx: Int = 640
    ): Result<OrtofotoTile> = withContext(Dispatchers.IO) {
        if (settings.stacUrl.isBlank()) {
            return@withContext Result.failure(IllegalArgumentException("Ange STAC-URL för Geotorget i Inställningar."))
        }
        if (settings.username.isBlank() || settings.password.isBlank()) {
            return@withContext Result.failure(
                IllegalArgumentException("Ange användarnamn och lösenord för Geotorget i Inställningar.")
            )
        }

        try {
            // 1. Sök efter ortofoto i STAC-katalogen vid aktuell position
            val (latDeg, lonDeg) = Sweref99TmConverter.sweref99TmToGeodetic(centerNorthing, centerEasting)
            val searchUrl = buildSearchUrl(settings.stacUrl, latDeg, lonDeg)
            val searchJson = httpGetString(searchUrl, settings.username, settings.password)

            val item = selectBestOrtofotoItem(searchJson, centerNorthing, centerEasting)
                ?: return@withContext Result.failure(
                    IllegalStateException("Hittade inget SWEREF 99 TM-ortofoto i STAC för aktuell position.")
                )

            // 2. Läs endast nödvändiga COG-tiles via HTTP Range med Basic Auth
            val reqMinE = centerEasting - halfSpanMeters
            val reqMaxE = centerEasting + halfSpanMeters
            val reqMinN = centerNorthing - halfSpanMeters
            val reqMaxN = centerNorthing + halfSpanMeters

            val rangeSource = HttpBasicRangeSource(
                url = item.dataHref,
                username = settings.username,
                password = settings.password
            )

            val bitmap = CogRangeReader.readSweref99TmBitmap(
                source = rangeSource,
                fileMinEasting = item.minEasting,
                fileMinNorthing = item.minNorthing,
                fileMaxEasting = item.maxEasting,
                fileMaxNorthing = item.maxNorthing,
                reqMinEasting = reqMinE,
                reqMinNorthing = reqMinN,
                reqMaxEasting = reqMaxE,
                reqMaxNorthing = reqMaxN,
                outWidth = sizePx,
                outHeight = sizePx
            )

            val label = buildString {
                if (item.flygar > 0) append(item.flygar)
                if (item.resolutionM > 0.0) {
                    if (isNotEmpty()) append(" • ")
                    append(String.format(Locale.US, "%.2f m", item.resolutionM))
                }
            }.ifBlank { item.id }

            Result.success(
                OrtofotoTile(
                    bitmap = bitmap,
                    minEasting = reqMinE,
                    minNorthing = reqMinN,
                    maxEasting = reqMaxE,
                    maxNorthing = reqMaxN,
                    layer = label
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun httpGetString(urlString: String, username: String, password: String): String {
        val conn = openConnection(urlString, username, password)
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.use { it.readBytes() } ?: ByteArray(0)
            checkHttpStatus(code, "STAC-sökning")
            return String(body, Charsets.UTF_8)
        } finally {
            conn.disconnect()
        }
    }

    private class HttpBasicRangeSource(
        private val url: String,
        private val username: String,
        private val password: String
    ) : RangeByteSource {
        override fun readRange(offset: Long, length: Int): ByteArray {
            if (length <= 0) return ByteArray(0)
            val end = offset + length - 1
            val conn = openConnection(url, username, password)
            try {
                conn.setRequestProperty("Range", "bytes=$offset-$end")
                val code = conn.responseCode
                checkHttpStatus(code, "Ortofoto-hämtning")
                if (code != HttpURLConnection.HTTP_PARTIAL && code != HttpURLConnection.HTTP_OK) {
                    throw IOException("Oväntad HTTP-status $code vid Range-anrop.")
                }
                return conn.inputStream.use { it.readBytes() }
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun checkHttpStatus(code: Int, context: String) {
        when (code) {
            HttpURLConnection.HTTP_OK, HttpURLConnection.HTTP_PARTIAL -> return
            HttpURLConnection.HTTP_UNAUTHORIZED ->
                throw IllegalStateException("Geotorget nekade inloggning (HTTP 401). Kontrollera användarnamn och lösenord.")
            HttpURLConnection.HTTP_FORBIDDEN ->
                throw IllegalStateException("Saknar behörighet på Geotorget (HTTP 403). Kontrollera att du beställt 'Ortofoto Nedladdning'.")
            else ->
                throw IOException("$context misslyckades (HTTP $code).")
        }
    }

    private fun openConnection(urlString: String, username: String, password: String): HttpURLConnection {
        return (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "GnssNtripApp/1.3")
            if (username.isNotBlank()) {
                val token = Base64.encodeToString(
                    "$username:$password".toByteArray(Charsets.UTF_8),
                    Base64.NO_WRAP
                )
                setRequestProperty("Authorization", "Basic $token")
            }
        }
    }
}
