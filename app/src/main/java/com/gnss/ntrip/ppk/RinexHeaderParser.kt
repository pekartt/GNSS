package com.gnss.ntrip.ppk

import com.gnss.ntrip.geodesy.EcefCoordinate
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.util.Locale
import java.util.zip.GZIPInputStream

enum class RinexCoordFrameHint(val label: String) {
    SWEREF99_ETRS89("SWEREF 99 / ETRS 89"),
    ITRF_IGS("ITRF / IGS (ej SWEREF 99)"),
    UNKNOWN("Okänt (antar SWEREF 99)")
}

data class RinexHeaderInfo(
    val rinexVersion: String? = null,
    val fileTypeChar: Char? = null,
    val isCompactRinex: Boolean = false,
    val markerName: String? = null,
    val approxPositionXyz: EcefCoordinate? = null,
    val antennaType: String? = null,
    val antennaDeltaH: Double = 0.0,
    val antennaDeltaE: Double = 0.0,
    val antennaDeltaN: Double = 0.0,
    val coordFrameHint: RinexCoordFrameHint = RinexCoordFrameHint.UNKNOWN,
    val coordFrameComment: String? = null
) {
    val isObservationFile: Boolean
        get() = isCompactRinex || fileTypeChar == 'O'

    val isNavigationFile: Boolean
        get() = fileTypeChar == 'N' || fileTypeChar == 'G'
}

/**
 * Läser metadata ur huvudet på en RINEX 2/3/4- eller Compact RINEX (.crx/.gz)-fil:
 * - APPROX POSITION XYZ
 * - ANT # / TYPE
 * - ANTENNA: DELTA H/E/N
 * - Kommentarer om referenssystem (t.ex. "THE COORDINATES ARE GIVEN IN SWEREF 99 (ETRS 89)")
 */
object RinexHeaderParser {

    fun parseFile(file: File): RinexHeaderInfo {
        FileInputStream(file).use { raw ->
            val buffered = BufferedInputStream(raw)
            buffered.mark(4)
            val b0 = buffered.read()
            val b1 = buffered.read()
            buffered.reset()
            val stream: InputStream = if (b0 == 0x1F && b1 == 0x8B) {
                GZIPInputStream(buffered)
            } else {
                buffered
            }
            return parseStream(stream)
        }
    }

    fun parseStream(stream: InputStream): RinexHeaderInfo {
        var rinexVersion: String? = null
        var fileTypeChar: Char? = null
        var isCompactRinex = false
        var markerName: String? = null
        var approxPos: EcefCoordinate? = null
        var antennaType: String? = null
        var deltaH = 0.0
        var deltaE = 0.0
        var deltaN = 0.0
        var frameHint = RinexCoordFrameHint.UNKNOWN
        var frameComment: String? = null

        BufferedReader(InputStreamReader(stream, Charsets.ISO_8859_1)).use { reader ->
            var lineCount = 0
            while (lineCount < 2000) {
                val line = reader.readLine() ?: break
                lineCount++
                if (line.length < 60) continue
                val label = line.substring(60).trim().uppercase(Locale.US)
                val body = line.substring(0, 60)

                when {
                    label.startsWith("CRINEX VERS") -> {
                        isCompactRinex = true
                    }
                    label.startsWith("RINEX VERSION") -> {
                        rinexVersion = body.substring(0, 9).trim().ifEmpty { null }
                        val typeStr = body.substring(20, 21).trim().uppercase(Locale.US)
                        if (typeStr.isNotEmpty()) {
                            fileTypeChar = typeStr[0]
                        }
                    }
                    label == "MARKER NAME" -> {
                        markerName = body.trim().ifEmpty { null }
                    }
                    label == "APPROX POSITION XYZ" -> {
                        var x = body.substring(0, 14).trim().toDoubleOrNull()
                        var y = body.substring(14, 28).trim().toDoubleOrNull()
                        var z = body.substring(28, 42).trim().toDoubleOrNull()
                        if (x == null || y == null || z == null) {
                            val tokens = body.trim().split(Regex("\\s+"))
                            if (tokens.size >= 3) {
                                x = tokens[0].toDoubleOrNull()
                                y = tokens[1].toDoubleOrNull()
                                z = tokens[2].toDoubleOrNull()
                            }
                        }
                        if (x != null && y != null && z != null && (x != 0.0 || y != 0.0 || z != 0.0)) {
                            approxPos = EcefCoordinate(x, y, z)
                        }
                    }
                    label == "ANT # / TYPE" -> {
                        // Kolumn 20..40 innehåller IGS-antennmodell + radom (t.ex. "AOAD/M_T        OSOD")
                        val rawType = body.substring(20, 40).trim()
                        if (rawType.isNotEmpty()) {
                            antennaType = rawType.replace(Regex("\\s+"), " ")
                        }
                    }
                    label == "ANTENNA: DELTA H/E/N" -> {
                        var dh = body.substring(0, 14).trim().toDoubleOrNull()
                        var de = body.substring(14, 28).trim().toDoubleOrNull()
                        var dn = body.substring(28, 42).trim().toDoubleOrNull()
                        if (dh == null || de == null || dn == null) {
                            val tokens = body.trim().split(Regex("\\s+"))
                            if (tokens.size >= 3) {
                                dh = tokens[0].toDoubleOrNull()
                                de = tokens[1].toDoubleOrNull()
                                dn = tokens[2].toDoubleOrNull()
                            }
                        }
                        deltaH = dh ?: 0.0
                        deltaE = de ?: 0.0
                        deltaN = dn ?: 0.0
                    }
                    label == "COMMENT" -> {
                        val c = body.trim()
                        val upper = c.uppercase(Locale.US)
                        if (upper.contains("SWEREF") || upper.contains("ETRS") || upper.contains("ETRF")) {
                            frameHint = RinexCoordFrameHint.SWEREF99_ETRS89
                            frameComment = c
                        } else if (
                            frameHint == RinexCoordFrameHint.UNKNOWN &&
                            (upper.contains("ITRF") || upper.contains("IGS20") || upper.contains("IGB14") || upper.contains("IGS14"))
                        ) {
                            frameHint = RinexCoordFrameHint.ITRF_IGS
                            frameComment = c
                        }
                    }
                    label == "END OF HEADER" -> {
                        break
                    }
                }
            }
        }

        return RinexHeaderInfo(
            rinexVersion = rinexVersion,
            fileTypeChar = fileTypeChar,
            isCompactRinex = isCompactRinex,
            markerName = markerName,
            approxPositionXyz = approxPos,
            antennaType = antennaType,
            antennaDeltaH = deltaH,
            antennaDeltaE = deltaE,
            antennaDeltaN = deltaN,
            coordFrameHint = frameHint,
            coordFrameComment = frameComment
        )
    }
}
