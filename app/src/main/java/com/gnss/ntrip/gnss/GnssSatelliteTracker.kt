package com.gnss.ntrip.gnss

data class DopSnapshot(
    val hdop: Double?,
    val vdop: Double?,
    val pdop: Double?,
    val fixMode: Int?
) {
    fun fixModeLabel(): String = when (fixMode) {
        2 -> "2D"
        3 -> "3D"
        else -> ""
    }
}

/**
 * Samlar in löpande NMEA GSA- och GSV-meningar över flera konstellationer
 * (GPS, GLONASS, Galileo, BeiDou, QZSS) och producerar:
 * - senaste HDOP, VDOP, PDOP och 2D/3D-läge
 * - aktuell lista över synliga satelliter med markerade satelliter som används i fixen.
 */
class GnssSatelliteTracker(
    private val staleTimeoutMs: Long = 10_000L
) {
    private data class GsvCycleBuffer(
        val satellites: MutableList<SatelliteInfo> = mutableListOf(),
        var lastMessageNumber: Int = 0
    )

    private data class CompletedGsvGroup(
        val satellites: List<SatelliteInfo>,
        val updatedAtMs: Long
    )

    private data class UsedPrnGroup(
        val constellation: GnssConstellation?,
        val prns: Set<Int>,
        val updatedAtMs: Long
    )

    private val lock = Any()

    // Nyckel = "talker|signalId" så varje konstellation och frekvenssignal byggs komplett för sig
    private val pendingCycles = mutableMapOf<String, GsvCycleBuffer>()
    private val completedGroups = mutableMapOf<String, CompletedGsvGroup>()

    // Nyckel = "talker|systemId" för GSA använda satelliter
    private val usedPrnGroups = mutableMapOf<String, UsedPrnGroup>()

    private var latestPdop: Double? = null
    private var latestHdop: Double? = null
    private var latestVdop: Double? = null
    private var latestFixMode: Int? = null
    private var ggaHdopFallback: Double? = null

    fun onGgaHdop(hdop: Double?) {
        if (hdop == null) return
        synchronized(lock) {
            ggaHdopFallback = hdop
        }
    }

    fun onGsa(gsa: GsaData, nowMs: Long = System.currentTimeMillis()): DopSnapshot {
        synchronized(lock) {
            if (gsa.pdop != null) latestPdop = gsa.pdop
            if (gsa.hdop != null) latestHdop = gsa.hdop
            if (gsa.vdop != null) latestVdop = gsa.vdop
            latestFixMode = gsa.fixMode

            val constellation = GnssConstellation.fromNmea411SystemId(gsa.systemId)
                ?: GnssConstellation.fromTalker(gsa.talker).takeIf { it != GnssConstellation.OTHER }
            val key = "${gsa.talker}|${gsa.systemId ?: 0}"
            usedPrnGroups[key] = UsedPrnGroup(
                constellation = constellation,
                prns = gsa.usedPrns,
                updatedAtMs = nowMs
            )
            pruneExpiredLocked(nowMs)
            return currentDopLocked()
        }
    }

    /**
     * Matar in en GSV-mening. Returnerar true när en GSV-cykel slutförts
     * (messageNumber == totalMessages) och skyploten bör ritas om.
     */
    fun onGsv(gsv: GsvSentence, nowMs: Long = System.currentTimeMillis()): Boolean {
        synchronized(lock) {
            val key = "${gsv.talker}|${gsv.signalId ?: ""}"
            val buffer = if (gsv.messageNumber == 1) {
                GsvCycleBuffer().also { pendingCycles[key] = it }
            } else {
                pendingCycles.getOrPut(key) { GsvCycleBuffer() }
            }

            if (gsv.messageNumber <= buffer.lastMessageNumber && gsv.messageNumber > 1) {
                // Oväntad omstart mitt i sekvensen
                buffer.satellites.clear()
            }
            buffer.satellites.addAll(gsv.satellites)
            buffer.lastMessageNumber = gsv.messageNumber

            if (gsv.messageNumber >= gsv.totalMessages) {
                completedGroups[key] = CompletedGsvGroup(
                    satellites = buffer.satellites.toList(),
                    updatedAtMs = nowMs
                )
                pendingCycles.remove(key)
                pruneExpiredLocked(nowMs)
                return true
            }
            return false
        }
    }

    fun currentDop(): DopSnapshot = synchronized(lock) { currentDopLocked() }

    private fun currentDopLocked(): DopSnapshot = DopSnapshot(
        hdop = latestHdop ?: ggaHdopFallback,
        vdop = latestVdop,
        pdop = latestPdop,
        fixMode = latestFixMode
    )

    fun currentSatellites(nowMs: Long = System.currentTimeMillis()): List<SatelliteInfo> {
        synchronized(lock) {
            pruneExpiredLocked(nowMs)

            // Slå ihop alla synliga satelliter och deduplicera per (constellation, prn),
            // behåll högsta SNR om samma satellit rapporteras på flera frekvenser (t.ex. L1 + L2).
            val merged = LinkedHashMap<Pair<GnssConstellation, Int>, SatelliteInfo>()
            for (group in completedGroups.values) {
                for (sat in group.satellites) {
                    val satKey = sat.constellation to sat.prn
                    val existing = merged[satKey]
                    if (existing == null || (sat.snrDbHz ?: -1) > (existing.snrDbHz ?: -1)) {
                        merged[satKey] = sat
                    }
                }
            }

            // Matcha mot GSA använda PRN:er
            return merged.values.map { sat ->
                val isUsed = usedPrnGroups.values.any { g ->
                    if (g.constellation != null) {
                        g.constellation == sat.constellation && sat.prn in g.prns
                    } else {
                        sat.prn in g.prns
                    }
                }
                sat.copy(usedInFix = isUsed)
            }.sortedWith(
                compareBy<SatelliteInfo> { it.constellation.ordinal }.thenBy { it.prn }
            )
        }
    }

    fun clear() {
        synchronized(lock) {
            pendingCycles.clear()
            completedGroups.clear()
            usedPrnGroups.clear()
            latestPdop = null
            latestHdop = null
            latestVdop = null
            latestFixMode = null
            ggaHdopFallback = null
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        completedGroups.entries.removeAll { nowMs - it.value.updatedAtMs > staleTimeoutMs }
        usedPrnGroups.entries.removeAll { nowMs - it.value.updatedAtMs > staleTimeoutMs }
    }
}
