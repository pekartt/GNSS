package com.gnss.ntrip.gnss

/**
 * Representerar en tolkad NMEA-0183 GGA-mening från GNSS-mottagaren.
 */
data class GgaData(
    val rawSentence: String,
    val utcTime: String,
    val latitudeDeg: Double,
    val longitudeDeg: Double,
    val fixQuality: Int,
    val satellites: Int,
    val hdop: Double?,
    val altitudeMsl: Double,
    val geoidSeparation: Double?,
    val ellipsoidalHeight: Double,
    val diffAgeSeconds: Double? = null,
    val diffStationId: String? = null
) {
    /**
     * true om GNSS-mottagaren har en differentiell / RTK-korrigerad position (DGNSS, RTK Float eller RTK Fixed).
     */
    val isDifferentiallyCorrected: Boolean
        get() = fixQuality == 2 || fixQuality == 4 || fixQuality == 5

    /**
     * true endast om GGA innehöll geoidseparation (fält 11) så att verklig ellipsoidhöjd kunde beräknas.
     */
    val hasEllipsoidalHeight: Boolean
        get() = geoidSeparation != null

    fun fixQualityLabel(): String = fixQualityLabel(fixQuality)

    companion object {
        fun fixQualityLabel(fixQuality: Int): String = when (fixQuality) {
            0 -> "Ingen fix"
            1 -> "GNSS (Single)"
            2 -> "DGNSS"
            3 -> "PPS"
            4 -> "RTK Fix"
            5 -> "RTK Float"
            6 -> "Estimering (DR)"
            7 -> "Manuell position"
            8 -> "Simulering"
            else -> "Fix ($fixQuality)"
        }
    }
}

/**
 * Representerar en tolkad NMEA-0183 GSA-mening (DOP och använda satelliter).
 */
data class GsaData(
    val talker: String,
    val fixMode: Int, // 1 = Ingen fix, 2 = 2D, 3 = 3D
    val usedPrns: Set<Int>,
    val pdop: Double?,
    val hdop: Double?,
    val vdop: Double?,
    val systemId: Int? // NMEA 4.11: 1=GPS, 2=GLONASS, 3=Galileo, 4=BeiDou, 5=QZSS
) {
    fun fixModeLabel(): String = when (fixMode) {
        2 -> "2D"
        3 -> "3D"
        else -> ""
    }
}

enum class GnssConstellation(val prefix: String, val displayName: String) {
    GPS("G", "GPS"),
    GLONASS("R", "GLO"),
    GALILEO("E", "GAL"),
    BEIDOU("C", "BDS"),
    QZSS("J", "QZSS"),
    OTHER("S", "Övrig");

    companion object {
        fun fromTalker(talker: String): GnssConstellation = when (talker.uppercase()) {
            "GP" -> GPS
            "GL" -> GLONASS
            "GA" -> GALILEO
            "GB", "BD" -> BEIDOU
            "GQ" -> QZSS
            else -> OTHER
        }

        fun fromNmea411SystemId(systemId: Int?): GnssConstellation? = when (systemId) {
            1 -> GPS
            2 -> GLONASS
            3 -> GALILEO
            4 -> BEIDOU
            5 -> QZSS
            else -> null
        }

        fun inferFromPrn(prn: Int): GnssConstellation = when (prn) {
            in 1..32 -> GPS
            in 65..96 -> GLONASS
            in 193..200 -> QZSS
            in 201..263 -> BEIDOU
            in 301..336 -> GALILEO
            else -> OTHER
        }
    }
}

/**
 * Satellitposition på himlen (elevation 0..90°, azimut 0..359°).
 */
data class SatelliteInfo(
    val constellation: GnssConstellation,
    val prn: Int,
    val elevationDeg: Int,
    val azimuthDeg: Int,
    val snrDbHz: Int?,
    val usedInFix: Boolean = false
) {
    fun shortLabel(): String = "${constellation.prefix}$prn"
}

/**
 * Representerar en tolkad NMEA-0183 GSV-mening (satelliter i synfältet).
 */
data class GsvSentence(
    val talker: String,
    val constellation: GnssConstellation,
    val totalMessages: Int,
    val messageNumber: Int,
    val totalSatellites: Int,
    val satellites: List<SatelliteInfo>,
    val signalId: String?
)

/**
 * Tolkare för NMEA-0183-meningar (GGA, GSA, GSV) med kontrollsummevalidering
 * och stöd för strömmande BLE-paket.
 */
object NmeaParser {

    fun verifyChecksum(sentence: String): Boolean {
        val trimmed = sentence.trim()
        if (!trimmed.startsWith("$")) return false
        val starIdx = trimmed.lastIndexOf('*')
        if (starIdx < 0 || starIdx + 3 > trimmed.length) return false

        val expectedHex = trimmed.substring(starIdx + 1, starIdx + 3)
        val expected = expectedHex.toIntOrNull(16) ?: return false

        var xor = 0
        for (i in 1 until starIdx) {
            xor = xor xor trimmed[i].code
        }
        return xor == expected
    }

    private fun extractFields(sentence: String): List<String>? {
        val trimmed = sentence.trim()
        if (!trimmed.startsWith("$")) return null
        val starIdx = trimmed.lastIndexOf('*')
        if (starIdx < 0 || !verifyChecksum(trimmed)) return null
        val body = trimmed.substring(1, starIdx)
        return body.split(',')
    }

    /**
     * Läser ut fix-kvalitet från en GGA-mening även när fixQuality == 0 (Ingen fix).
     */
    fun parseGgaFixQuality(sentence: String): Int? {
        val fields = extractFields(sentence) ?: return null
        if (fields.size < 7 || !fields[0].endsWith("GGA")) return null
        return fields[6].toIntOrNull()
    }

    fun parseGga(sentence: String): GgaData? {
        val trimmed = sentence.trim()
        val fields = extractFields(trimmed) ?: return null
        if (fields.size < 12) return null

        val header = fields[0]
        if (!header.endsWith("GGA")) return null

        val fixQuality = fields[6].toIntOrNull() ?: 0
        if (fixQuality == 0) return null

        val lat = parseNmeaCoordinate(fields[2], fields[3]) ?: return null
        val lon = parseNmeaCoordinate(fields[4], fields[5]) ?: return null
        val satellites = fields[7].toIntOrNull() ?: 0
        val hdop = fields[8].toDoubleOrNull()
        val altitudeMsl = fields[9].toDoubleOrNull() ?: return null
        val geoidSeparation = fields.getOrNull(11)?.toDoubleOrNull()
        val diffAgeSeconds = fields.getOrNull(13)?.trim()?.toDoubleOrNull()
        val diffStationId = fields.getOrNull(14)?.trim()?.ifEmpty { null }

        // I NMEA GGA gäller: h_ellipsoid = H_MSL + N_geoid
        val ellipsoidalHeight = if (geoidSeparation != null) {
            altitudeMsl + geoidSeparation
        } else {
            altitudeMsl
        }

        return GgaData(
            rawSentence = trimmed,
            utcTime = fields[1],
            latitudeDeg = lat,
            longitudeDeg = lon,
            fixQuality = fixQuality,
            satellites = satellites,
            hdop = hdop,
            altitudeMsl = altitudeMsl,
            geoidSeparation = geoidSeparation,
            ellipsoidalHeight = ellipsoidalHeight,
            diffAgeSeconds = diffAgeSeconds,
            diffStationId = diffStationId
        )
    }

    /**
     * Tolkar NMEA-0183 GSA-meningar ($GPGSA, $GNGSA, $GLGSA, $GAGSA, $GBGSA m.fl.).
     * Stöder både NMEA 2.3/4.0 (18 fält) och NMEA 4.11 (19 fält med avslutande systemId).
     */
    fun parseGsa(sentence: String): GsaData? {
        val fields = extractFields(sentence) ?: return null
        if (fields.size < 18) return null

        val header = fields[0]
        if (!header.endsWith("GSA") || header.length < 5) return null
        val talker = header.substring(0, 2).uppercase()

        val fixMode = fields[2].toIntOrNull() ?: 1
        val usedPrns = mutableSetOf<Int>()
        for (i in 3..14) {
            val prn = fields[i].trim().toIntOrNull()
            if (prn != null && prn > 0) {
                usedPrns.add(prn)
            }
        }

        val pdop = fields[15].trim().toDoubleOrNull()
        val hdop = fields[16].trim().toDoubleOrNull()
        val vdop = fields[17].trim().toDoubleOrNull()
        val systemId = fields.getOrNull(18)?.trim()?.toIntOrNull()

        return GsaData(
            talker = talker,
            fixMode = fixMode,
            usedPrns = usedPrns,
            pdop = pdop,
            hdop = hdop,
            vdop = vdop,
            systemId = systemId
        )
    }

    /**
     * Tolkar NMEA-0183 GSV-meningar ($GPGSV, $GLGSV, $GAGSV, $GBGSV, $BDGSV, $GQGSV m.fl.).
     * Stöder valfritt NMEA 4.11 signal-ID i sista fältet.
     */
    fun parseGsv(sentence: String): GsvSentence? {
        val fields = extractFields(sentence) ?: return null
        if (fields.size < 4) return null

        val header = fields[0]
        if (!header.endsWith("GSV") || header.length < 5) return null
        val talker = header.substring(0, 2).uppercase()
        val talkerConstellation = GnssConstellation.fromTalker(talker)

        val totalMessages = fields[1].trim().toIntOrNull() ?: return null
        val messageNumber = fields[2].trim().toIntOrNull() ?: return null
        val totalSatellites = fields[3].trim().toIntOrNull() ?: 0
        if (totalMessages <= 0 || messageNumber <= 0 || messageNumber > totalMessages) return null

        val remaining = fields.size - 4
        val hasSignalId = remaining > 0 && (remaining % 4 == 1)
        val signalId = if (hasSignalId) fields.last().trim().ifEmpty { null } else null
        val satFieldEnd = if (hasSignalId) fields.size - 1 else fields.size

        val satellites = mutableListOf<SatelliteInfo>()
        var idx = 4
        while (idx + 3 < satFieldEnd) {
            val prn = fields[idx].trim().toIntOrNull()
            val elev = fields[idx + 1].trim().toIntOrNull()
            val azim = fields[idx + 2].trim().toIntOrNull()
            val snr = fields[idx + 3].trim().toIntOrNull()
            if (prn != null && prn > 0 && elev != null && elev in 0..90 && azim != null && azim in 0..360) {
                val constellation = if (talkerConstellation == GnssConstellation.OTHER) {
                    GnssConstellation.inferFromPrn(prn)
                } else {
                    talkerConstellation
                }
                satellites.add(
                    SatelliteInfo(
                        constellation = constellation,
                        prn = prn,
                        elevationDeg = elev,
                        azimuthDeg = azim % 360,
                        snrDbHz = snr
                    )
                )
            }
            idx += 4
        }

        return GsvSentence(
            talker = talker,
            constellation = talkerConstellation,
            totalMessages = totalMessages,
            messageNumber = messageNumber,
            totalSatellites = totalSatellites,
            satellites = satellites,
            signalId = signalId
        )
    }

    /**
     * Tolkar NMEA-0183 GST-meningar ($GNGST, $GPGST, $GLGST, $GAGST, $GBGST)
     * med mottagarens beräknade 1σ-standardavvikelse i latitud, longitud och höjd.
     */
    fun parseGst(sentence: String): GstData? {
        val fields = extractFields(sentence) ?: return null
        if (fields.size < 9) return null

        val header = fields[0]
        if (!header.endsWith("GST") || header.length < 5) return null
        val talker = header.substring(0, 2).uppercase()

        val rmsRange = fields[2].trim().toDoubleOrNull()
        val semiMajorM = fields[3].trim().toDoubleOrNull()
        val semiMinorM = fields[4].trim().toDoubleOrNull()
        val orientationDeg = fields[5].trim().toDoubleOrNull()
        val latStdM = fields[6].trim().toDoubleOrNull()?.takeIf { it >= 0.0 && it.isFinite() }
        val lonStdM = fields[7].trim().toDoubleOrNull()?.takeIf { it >= 0.0 && it.isFinite() }
        val altStdM = fields[8].trim().toDoubleOrNull()?.takeIf { it >= 0.0 && it.isFinite() }

        if (latStdM == null && lonStdM == null && altStdM == null) return null

        return GstData(
            talker = talker,
            utcTime = fields[1],
            rmsRangeM = rmsRange,
            semiMajorM = semiMajorM,
            semiMinorM = semiMinorM,
            orientationDeg = orientationDeg,
            latStdM = latStdM,
            lonStdM = lonStdM,
            altStdM = altStdM
        )
    }

    /**
     * Formaterar ett noggrannhets-/spridningsmått i meter som cm (< 1 m) eller m (>= 1 m).
     */
    fun formatAccuracyMeters(meters: Double): String {
        return if (meters < 1.0) {
            String.format(java.util.Locale.US, "%.1f cm", meters * 100.0)
        } else {
            String.format(java.util.Locale.US, "%.2f m", meters)
        }
    }

    private fun parseNmeaCoordinate(raw: String, hemisphere: String): Double? {
        if (raw.isEmpty() || hemisphere.isEmpty()) return null
        val dotIdx = raw.indexOf('.')
        if (dotIdx < 3) return null

        val degLen = dotIdx - 2
        val degrees = raw.substring(0, degLen).toDoubleOrNull() ?: return null
        val minutes = raw.substring(degLen).toDoubleOrNull() ?: return null
        var decimal = degrees + minutes / 60.0

        if (hemisphere.equals("S", ignoreCase = true) || hemisphere.equals("W", ignoreCase = true)) {
            decimal = -decimal
        }
        return decimal
    }
}

/**
 * Representerar en tolkad NMEA-0183 GST-mening (GNSS Pseudorange Error Statistics).
 */
data class GstData(
    val talker: String,
    val utcTime: String,
    val rmsRangeM: Double?,
    val semiMajorM: Double?,
    val semiMinorM: Double?,
    val orientationDeg: Double?,
    val latStdM: Double?,
    val lonStdM: Double?,
    val altStdM: Double?
) {
    /** Horisontell 1σ-precision (HRMS = sqrt(σ_lat² + σ_lon²)) i meter. */
    val hrmsMeters: Double?
        get() = if (latStdM != null && lonStdM != null) kotlin.math.hypot(latStdM, lonStdM) else null

    /** Vertikal 1σ-precision (VRMS = σ_h) i meter. */
    val vrmsMeters: Double?
        get() = altStdM
}

/**
 * Buffrar inkommande BLE-byteblock och extraherar fullständiga NMEA-rader.
 */
class NmeaLineAssembler {
    private val buffer = StringBuilder()

    fun append(bytes: ByteArray): List<String> {
        val result = mutableListOf<String>()
        for (b in bytes) {
            val c = (b.toInt() and 0xFF).toChar()
            when (c) {
                '\n' -> {
                    val line = buffer.toString().trim()
                    buffer.setLength(0)
                    if (line.startsWith("$")) {
                        result.add(line)
                    }
                }
                '\r' -> Unit
                else -> {
                    if (c == '$' && buffer.isNotEmpty()) {
                        // Ny mening påbörjad innan föregående avslutades
                        buffer.setLength(0)
                    }
                    if (buffer.length < 256) {
                        buffer.append(c)
                    } else {
                        buffer.setLength(0)
                    }
                }
            }
        }
        return result
    }

    fun clear() {
        buffer.setLength(0)
    }
}
