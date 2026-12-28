package com.gnss.ntrip.ntrip

/**
 * Representerar en tillgänglig station / mountpoint från en NTRIP-casters Sourcetable.
 */
data class NtripMountpoint(
    val mountpoint: String,
    val identifier: String,
    val format: String,
    val formatDetails: String,
    val navSystem: String,
    val network: String,
    val country: String,
    val latitude: Double?,
    val longitude: Double?,
    val nmeaRequired: Boolean
) {
    fun displayLabel(): String {
        val parts = mutableListOf<String>()
        if (format.isNotBlank()) parts.add(format)
        if (navSystem.isNotBlank()) parts.add(navSystem)
        if (nmeaRequired) parts.add("NMEA")
        return if (parts.isEmpty()) {
            mountpoint
        } else {
            "$mountpoint (${parts.joinToString(", ")})"
        }
    }
}

object SourcetableParser {

    /**
     * Tolkar STR-rader i en NTRIP Sourcetable enligt RTCM 10410.1.
     */
    fun parse(rawSourcetable: String): List<NtripMountpoint> {
        val list = mutableListOf<NtripMountpoint>()
        for (line in rawSourcetable.lineSequence()) {
            val trimmed = line.trim()
            if (!trimmed.startsWith("STR;")) continue
            val fields = trimmed.split(';')
            if (fields.size < 12) continue

            val mountpoint = fields[1].trim()
            if (mountpoint.isEmpty()) continue

            list.add(
                NtripMountpoint(
                    mountpoint = mountpoint,
                    identifier = fields.getOrElse(2) { "" }.trim(),
                    format = fields.getOrElse(3) { "" }.trim(),
                    formatDetails = fields.getOrElse(4) { "" }.trim(),
                    navSystem = fields.getOrElse(6) { "" }.trim(),
                    network = fields.getOrElse(7) { "" }.trim(),
                    country = fields.getOrElse(8) { "" }.trim(),
                    latitude = fields.getOrNull(9)?.toDoubleOrNull(),
                    longitude = fields.getOrNull(10)?.toDoubleOrNull(),
                    nmeaRequired = fields.getOrNull(11)?.trim() == "1"
                )
            )
        }
        return list
    }
}
