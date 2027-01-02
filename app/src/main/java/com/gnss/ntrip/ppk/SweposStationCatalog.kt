package com.gnss.ntrip.ppk

import android.content.Context
import com.gnss.ntrip.geodesy.EcefCoordinate
import com.gnss.ntrip.geodesy.Sweref99TmConverter
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

data class SweposStation(
    val name: String,
    val marker: String,
    val fileId: String,
    val calcClass: String,
    val x: Double,
    val y: Double,
    val z: Double,
    val latitudeDeg: Double,
    val longitudeDeg: Double
) {
    val fileIdUpper: String
        get() = fileId.trim().uppercase(Locale.US)

    val markerBase4: String
        get() = marker.substringBefore('.').trim().uppercase(Locale.US)

    val isDefinitive: Boolean
        get() = calcClass.equals("Definitiv", ignoreCase = true)
}

/**
 * Katalog över Swepos-stationer inläst från Lantmäteriets officiella "Hämta koordinatlista" (CSV).
 *
 * Används för att:
 * - visa svenska ortsnamn och beräkningsklass i stationsväljaren
 * - sortera Swepos-stationer efter avstånd (km) från roverns ungefärliga position i .ubx-filen
 * - översätta EUREF-stationskoder (t.ex. MAR6 -> 6MAR, ONSA -> 0ONS) till Swepos FilID
 *
 * Obs: Själva efterberäkningen (PPK) läser alltid basstationens exakta koordinater direkt ur
 * den nedladdade RINEX-filens huvud – denna katalog påverkar aldrig beräknade koordinater.
 */
class SweposStationCatalog private constructor(
    val stations: List<SweposStation>,
    val isCustomImported: Boolean,
    val sourceLabel: String
) {
    private val byFileId: Map<String, SweposStation> =
        stations.associateBy { it.fileIdUpper }

    private val byMarkerBase4: Map<String, List<SweposStation>> =
        stations.groupBy { it.markerBase4 }

    fun findByFileId(fileIdOrStation9: String): SweposStation? {
        val cleaned = fileIdOrStation9.trim().uppercase(Locale.US)
        if (cleaned.length < 4) return null
        return byFileId[cleaned.take(4)]
    }

    /**
     * Översätter en stationsfråga (t.ex. EUREF-kod "MAR600SWE" / "ONSA00SWE" / "SPT000SWE"
     * eller Swepos-kod "0BOR00SWE") till matchande 4-teckens Swepos FilID.
     */
    fun resolveSweposFileIds(stationQuery: String): List<String> {
        val q = stationQuery.trim().uppercase(Locale.US)
        if (q.length < 4) return emptyList()
        val code4 = q.take(4)
        val out = LinkedHashSet<String>()

        // 1. Direkt träff på Swepos FilID (t.ex. "0BOR", "6MAR", "0ONS")
        byFileId[code4]?.let { out.add(it.fileIdUpper) }

        // 2. EUREF-mönster <3 bokstäver><siffra> -> Swepos FilID <siffra><3 bokstäver>
        //    t.ex. MAR6 -> 6MAR, NOR7 -> 7NOR, VIS0 -> 0VIS, KIR0 -> 0KIR, LOV6 -> 6LOV
        if (code4[3].isDigit() && code4[0].isLetter()) {
            val reversed = "${code4[3]}${code4.substring(0, 3)}"
            byFileId[reversed]?.let { out.add(it.fileIdUpper) }
            // Även primärpelaren med 0-prefix (t.ex. MAR6 -> 0MAR eller 0KIR)
            val zeroPrefixed = "0${code4.substring(0, 3)}"
            byFileId[zeroPrefixed]?.let { out.add(it.fileIdUpper) }
        }

        // 3. Känd EUREF-alias: SPT0 (SP Borås) -> BORA
        if (code4 == "SPT0") {
            byMarkerBase4["BORA"].orEmpty().forEach { out.add(it.fileIdUpper) }
        }

        // 4. Träff på Markering-bas (t.ex. "ONSA" -> ONSA.0 / ONSA.1 -> 0ONS, 1ONS)
        byMarkerBase4[code4].orEmpty().forEach { out.add(it.fileIdUpper) }

        return out.toList()
    }

    fun distanceKmTo(fileIdOrStation9: String, roverLatDeg: Double, roverLonDeg: Double): Double? {
        val st = findByFileId(fileIdOrStation9) ?: return null
        return distanceKm(roverLatDeg, roverLonDeg, st.latitudeDeg, st.longitudeDeg)
    }

    fun nearestStations(roverLatDeg: Double, roverLonDeg: Double, limit: Int = 10): List<Pair<SweposStation, Double>> {
        return stations
            .map { st -> st to distanceKm(roverLatDeg, roverLonDeg, st.latitudeDeg, st.longitudeDeg) }
            .sortedBy { it.second }
            .take(limit)
    }

    companion object {
        const val ASSET_FILE_NAME = "swepos_stations.csv"
        const val BUNDLED_DATE_LABEL = "2027-01-02"
        private const val CUSTOM_FILE_NAME = "swepos_stations_custom.csv"
        private const val EARTH_RADIUS_KM = 6371.0088

        fun distanceKm(lat1Deg: Double, lon1Deg: Double, lat2Deg: Double, lon2Deg: Double): Double {
            val dLat = Math.toRadians(lat2Deg - lat1Deg)
            val dLon = Math.toRadians(lon2Deg - lon1Deg)
            val lat1 = Math.toRadians(lat1Deg)
            val lat2 = Math.toRadians(lat2Deg)
            val sinDLat = sin(dLat * 0.5)
            val sinDLon = sin(dLon * 0.5)
            val a = sinDLat * sinDLat + cos(lat1) * cos(lat2) * sinDLon * sinDLon
            val c = 2.0 * asin(sqrt(a.coerceIn(0.0, 1.0)))
            return EARTH_RADIUS_KM * c
        }

        fun customCsvFile(context: Context): File = File(context.filesDir, CUSTOM_FILE_NAME)

        fun load(context: Context): SweposStationCatalog {
            val customFile = customCsvFile(context)
            if (customFile.exists() && customFile.length() > 64L) {
                val customParsed = runCatching {
                    customFile.inputStream().use {
                        parseCsv(it, isCustomImported = true, dateHint = null)
                    }
                }.getOrNull()
                if (customParsed != null && customParsed.stations.isNotEmpty()) {
                    return customParsed
                }
            }

            return runCatching {
                context.assets.open(ASSET_FILE_NAME).use {
                    parseCsv(it, isCustomImported = false, dateHint = BUNDLED_DATE_LABEL)
                }
            }.getOrElse {
                SweposStationCatalog(emptyList(), false, "Ingen stationslista laddad")
            }
        }

        /**
         * Validerar och sparar en användarimporterad CSV från Lantmäteriets "Hämta koordinatlista".
         */
        fun saveCustomCsv(context: Context, rawBytes: ByteArray): SweposStationCatalog {
            val parsed = ByteArrayInputStream(rawBytes).use {
                parseCsv(it, isCustomImported = true, dateHint = null)
            }
            require(parsed.stations.isNotEmpty()) {
                "Filen innehöll inga giltiga Swepos-stationer. Kontrollera att den kommer från Lantmäteriets 'Hämta koordinatlista' (CSV med Stationsnamn, FilID, SW99_X, SW99_Y, SW99_Z)."
            }
            val dest = customCsvFile(context)
            dest.writeBytes(rawBytes)
            return parsed
        }

        fun clearCustomCsv(context: Context): SweposStationCatalog {
            customCsvFile(context).delete()
            return load(context)
        }

        /**
         * Tolkar Lantmäteriets CSV-format (UTF-8 med ev. BOM, komma- eller semikolonseparerad):
         * Stationsnamn,Markering,FilID,Beräkningsklass,SW99_X,SW99_Y,SW99_Z
         */
        fun parseCsv(
            stream: InputStream,
            isCustomImported: Boolean = false,
            dateHint: String? = null
        ): SweposStationCatalog {
            val reader = BufferedReader(InputStreamReader(stream, Charsets.UTF_8))
            val rawLines = reader.readLines()
                .mapIndexed { idx, line ->
                    val cleaned = if (idx == 0) line.removePrefix("\uFEFF") else line
                    cleaned.trim()
                }
                .filter { it.isNotEmpty() }

            if (rawLines.isEmpty()) {
                return SweposStationCatalog(emptyList(), isCustomImported, "Tom stationslista")
            }

            // Detektera separator (, eller ;) utifrån första raden
            val firstLine = rawLines.first()
            val delimiter = if (firstLine.count { it == ';' } > firstLine.count { it == ',' }) ';' else ','

            var idxName = 0
            var idxMarker = 1
            var idxFileId = 2
            var idxClass = 3
            var idxX = 4
            var idxY = 5
            var idxZ = 6
            var startRow = 0

            val headerCols = splitCsvLine(firstLine, delimiter).map { it.trim().lowercase(Locale.US) }
            val hasHeader = headerCols.any {
                it.contains("filid") || it.contains("sw99_x") || it.contains("stationsnamn")
            }
            if (hasHeader) {
                startRow = 1
                headerCols.indexOfFirst { it.contains("stationsnamn") || it == "namn" || it == "station" }
                    .takeIf { it >= 0 }?.let { idxName = it }
                headerCols.indexOfFirst { it.contains("markering") }
                    .takeIf { it >= 0 }?.let { idxMarker = it }
                headerCols.indexOfFirst { it.contains("filid") || it.contains("filnamn") }
                    .takeIf { it >= 0 }?.let { idxFileId = it }
                headerCols.indexOfFirst { it.contains("klass") }
                    .takeIf { it >= 0 }?.let { idxClass = it }
                headerCols.indexOfFirst { it == "sw99_x" || it == "x" }
                    .takeIf { it >= 0 }?.let { idxX = it }
                headerCols.indexOfFirst { it == "sw99_y" || it == "y" }
                    .takeIf { it >= 0 }?.let { idxY = it }
                headerCols.indexOfFirst { it == "sw99_z" || it == "z" }
                    .takeIf { it >= 0 }?.let { idxZ = it }
            }

            val result = ArrayList<SweposStation>(rawLines.size)
            for (i in startRow until rawLines.size) {
                val cols = splitCsvLine(rawLines[i], delimiter)
                val maxIdx = maxOf(idxName, idxFileId, idxX, idxY, idxZ)
                if (cols.size <= maxIdx) continue

                val name = cols[idxName].trim()
                val marker = cols.getOrNull(idxMarker)?.trim().orEmpty()
                val fileId = cols[idxFileId].trim().uppercase(Locale.US)
                val calcClass = cols.getOrNull(idxClass)?.trim().orEmpty()
                val x = parseNumber(cols[idxX]) ?: continue
                val y = parseNumber(cols[idxY]) ?: continue
                val z = parseNumber(cols[idxZ]) ?: continue

                if (fileId.length < 4 || name.isEmpty()) continue
                // Rimlighetskontroll för ECEF-koordinater på jorden (~6370 km radie)
                val r = sqrt(x * x + y * y + z * z)
                if (r < 6_000_000.0 || r > 6_800_000.0) continue

                val geo = Sweref99TmConverter.ecefToGeodetic(EcefCoordinate(x, y, z))
                result.add(
                    SweposStation(
                        name = name,
                        marker = marker,
                        fileId = fileId,
                        calcClass = calcClass,
                        x = x,
                        y = y,
                        z = z,
                        latitudeDeg = geo.latitudeDeg,
                        longitudeDeg = geo.longitudeDeg
                    )
                )
            }

            val label = if (isCustomImported) {
                "Egen importerad lista (${result.size} stationer)"
            } else if (!dateHint.isNullOrBlank()) {
                "Inbyggd ($dateHint, ${result.size} stationer – klar att använda)"
            } else {
                "Inbyggd (${result.size} stationer – klar att använda)"
            }

            return SweposStationCatalog(
                stations = result,
                isCustomImported = isCustomImported,
                sourceLabel = label
            )
        }

        private fun parseNumber(raw: String): Double? {
            return raw.trim().replace(" ", "").replace(',', '.').toDoubleOrNull()
        }

        private fun splitCsvLine(line: String, delimiter: Char): List<String> {
            val out = ArrayList<String>(8)
            val sb = StringBuilder()
            var inQuotes = false
            var i = 0
            while (i < line.length) {
                val c = line[i]
                when {
                    c == '"' -> {
                        if (inQuotes && i + 1 < line.length && line[i + 1] == '"') {
                            sb.append('"')
                            i++
                        } else {
                            inQuotes = !inQuotes
                        }
                    }
                    c == delimiter && !inQuotes -> {
                        out.add(sb.toString())
                        sb.setLength(0)
                    }
                    else -> sb.append(c)
                }
                i++
            }
            out.add(sb.toString())
            return out
        }
    }
}
