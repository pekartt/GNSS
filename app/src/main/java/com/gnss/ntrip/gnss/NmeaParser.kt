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
    val ellipsoidalHeight: Double
) {
    /**
     * true om GNSS-mottagaren har en differentiell / RTK-korrigerad position (DGNSS, RTK Float eller RTK Fixed).
     */
    val isDifferentiallyCorrected: Boolean
        get() = fixQuality == 2 || fixQuality == 4 || fixQuality == 5

    fun fixQualityLabel(): String = when (fixQuality) {
        0 -> "Ingen fix"
        1 -> "GNSS (WGS 84)"
        2 -> "DGNSS"
        4 -> "RTK Fixed"
        5 -> "RTK Float"
        6 -> "Estimering"
        else -> "Fix ($fixQuality)"
    }
}

/**
 * Tolkare för NMEA-0183 GGA-meningar ($GPGGA, $GNGGA, $GLGGA, $GAGGA, $GBGGA)
 * med kontrollsummevalidering och stöd för strömmande BLE-paket.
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

    fun parseGga(sentence: String): GgaData? {
        val trimmed = sentence.trim()
        if (!trimmed.startsWith("$")) return null

        val starIdx = trimmed.lastIndexOf('*')
        if (starIdx >= 0 && !verifyChecksum(trimmed)) return null

        val body = if (starIdx >= 0) trimmed.substring(1, starIdx) else trimmed.substring(1)
        val fields = body.split(',')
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
            ellipsoidalHeight = ellipsoidalHeight
        )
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
