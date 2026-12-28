package com.gnss.ntrip.geotorget

import com.gnss.ntrip.data.GeotorgetSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import java.util.Locale

enum class JonosfarLevel {
    LOW,      // < 10 mm
    MODERATE, // 10 <= värde <= 20 mm
    HIGH      // > 20 mm
}

data class JonosfarAssessment(
    val level: JonosfarLevel,
    val shortLabel: String,
    val explanation: String
)

data class JonosfarReading(
    val gpsTime: String,
    val variabilityMm: Double,
    val assessment: JonosfarAssessment
) {
    /** Extraherar klockslag (HH:mm:ss) ur ISO-tidstämpeln från Jonosfär Direkt. */
    fun formattedTimeShort(): String {
        val tIdx = gpsTime.indexOf('T')
        if (tIdx >= 0 && tIdx + 1 < gpsTime.length) {
            return gpsTime.substring(tIdx + 1).take(8)
        }
        return gpsTime
    }
}

/**
 * Klient för Lantmäteriets Geotorget-API "Jonosfär Direkt v1.0":
 *   GET https://api.lantmateriet.se/iono/1.0/variabilities/latest?latitude={lat}&longitude={lon}
 *
 * Använder samma Basic Auth-inloggning (användarnamn & lösenord) som övriga Geotorget-tjänster.
 * Svarar med JSON: { "gpsTime": "2025-11-07T23:59:30", "variability": 7.98 } (millimeter).
 */
object JonosfarDirektClient {

    const val DEFAULT_BASE_URL = "https://api.lantmateriet.se/iono/1.0"
    const val SUCCESS_REFRESH_INTERVAL_MS = 15L * 60L * 1000L // 15 minuter efter lyckad hämtning
    const val FAILURE_RETRY_INTERVAL_MS = 60L * 1000L         // 1 minut fallback-omförsök vid fel/offline

    const val EXPLANATION_LOW =
        "Mätosäkerheten ökar obetydligt (<15% i vertikalt) och möjligheten att få fixlösning påverkas inte."
    const val EXPLANATION_MODERATE =
        "Mätosäkerheten ökar gradvis upp till 60 % och möjligheten att få fixlösning minskar gradvis."
    const val EXPLANATION_HIGH =
        "Mätningarna har låg tillförlitlighet och det är mycket svårt att få fixlösning."

    /**
     * Avgör om en automatisk hämtning från Jonosfär Direkt bör startas:
     * - Efter lyckad hämtning: vänta 15 minuter.
     * - Efter misslyckat försök (t.ex. offline): försök igen efter 1 minut som fallback.
     * - När internet precis blir tillgängligt: hämta direkt om vi saknar mätvärde, senaste
     *   försöket misslyckades eller om 15-minutersintervallet löpt ut.
     */
    fun shouldAutoFetch(
        nowMs: Long,
        lastSuccessMs: Long,
        lastAttemptMs: Long,
        lastAttemptFailed: Boolean,
        isFetchInProgress: Boolean,
        networkJustBecameAvailable: Boolean = false,
        successIntervalMs: Long = SUCCESS_REFRESH_INTERVAL_MS,
        failureRetryIntervalMs: Long = FAILURE_RETRY_INTERVAL_MS
    ): Boolean {
        if (isFetchInProgress) return false
        if (lastAttemptMs <= 0L) return true
        if (networkJustBecameAvailable) {
            return lastSuccessMs <= 0L ||
                lastAttemptFailed ||
                (nowMs - lastSuccessMs) >= successIntervalMs
        }
        if (lastAttemptFailed) {
            return (nowMs - lastAttemptMs) >= failureRetryIntervalMs
        }
        return (nowMs - lastSuccessMs) >= successIntervalMs
    }

    fun buildLatestUrl(
        latitudeDeg: Double,
        longitudeDeg: Double,
        baseUrl: String = DEFAULT_BASE_URL
    ): String {
        val cleanBase = baseUrl.trim().trimEnd('/')
        return String.format(
            Locale.US,
            "%s/variabilities/latest?latitude=%.6f&longitude=%.6f",
            cleanBase,
            latitudeDeg,
            longitudeDeg
        )
    }

    /**
     * Klassificerar jonosfärsvariabilitet (i mm) enligt Swepos jonosfärsmonitor.
     */
    fun assessVariability(variabilityMm: Double): JonosfarAssessment = when {
        variabilityMm < 10.0 -> JonosfarAssessment(
            level = JonosfarLevel.LOW,
            shortLabel = "Låg (< 10 mm)",
            explanation = EXPLANATION_LOW
        )
        variabilityMm <= 20.0 -> JonosfarAssessment(
            level = JonosfarLevel.MODERATE,
            shortLabel = "Förhöjd (10–20 mm)",
            explanation = EXPLANATION_MODERATE
        )
        else -> JonosfarAssessment(
            level = JonosfarLevel.HIGH,
            shortLabel = "Hög (> 20 mm)",
            explanation = EXPLANATION_HIGH
        )
    }

    fun parseLatestResponse(jsonText: String): JonosfarReading {
        val obj = JSONObject(jsonText)
        if (!obj.has("variability") || obj.isNull("variability")) {
            error("Svaret från Jonosfär Direkt saknar fältet 'variability'.")
        }
        val variability = obj.getDouble("variability")
        if (!variability.isFinite()) {
            error("Ogiltigt variabilitetsvärde från Jonosfär Direkt.")
        }
        val gpsTime = obj.optString("gpsTime", "").trim()
        return JonosfarReading(
            gpsTime = gpsTime,
            variabilityMm = variability,
            assessment = assessVariability(variability)
        )
    }

    suspend fun fetchLatest(
        settings: GeotorgetSettings,
        latitudeDeg: Double,
        longitudeDeg: Double,
        baseUrl: String = DEFAULT_BASE_URL
    ): Result<JonosfarReading> = withContext(Dispatchers.IO) {
        runCatching {
            require(settings.username.isNotBlank() && settings.password.isNotBlank()) {
                "Ange användarnamn och lösenord till Geotorget under Inställningar."
            }

            val urlStr = buildLatestUrl(latitudeDeg, longitudeDeg, baseUrl)
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 10_000
                readTimeout = 15_000
                setRequestProperty("Accept", "application/json")
                setRequestProperty("User-Agent", "GnssNtripApp/1.16")
                val rawCreds = "${settings.username}:${settings.password}".toByteArray(Charsets.UTF_8)
                val b64 = Base64.getEncoder().encodeToString(rawCreds)
                setRequestProperty("Authorization", "Basic $b64")
            }

            try {
                val code = conn.responseCode
                val stream = if (code in 200..299) conn.inputStream else conn.errorStream
                val body = stream?.use { input ->
                    BufferedReader(InputStreamReader(input, Charsets.UTF_8)).readText()
                }.orEmpty()

                when (code) {
                    in 200..299 -> parseLatestResponse(body)
                    401 -> error("Inloggning nekad (HTTP 401) – kontrollera Geotorget användarnamn/lösenord.")
                    403 -> error("Åtkomst nekad (HTTP 403) – kontrollera att 'Jonosfär Direkt' är beställd på Geotorget.")
                    400, 404 -> error("Ingen jonosfärsdata för positionen (HTTP $code – utanför Sverige?).")
                    else -> error("Jonosfär Direkt svarade HTTP $code.")
                }
            } finally {
                conn.disconnect()
            }
        }
    }
}
