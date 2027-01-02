package com.gnss.ntrip.ppk

import java.io.File

data class PpkEpochSolution(
    val timestampText: String,
    val latitudeDeg: Double,
    val longitudeDeg: Double,
    val ellipsoidalHeightM: Double,
    val quality: Int,
    val numSatellites: Int,
    val sdnM: Double,
    val sdeM: Double,
    val sduM: Double,
    val ageSec: Double,
    val ratio: Double
) {
    fun qualityLabel(): String = when (quality) {
        1 -> "Fix (Q=1)"
        2 -> "Float (Q=2)"
        3 -> "SBAS (Q=3)"
        4 -> "DGNSS (Q=4)"
        5 -> "Single (Q=5)"
        6 -> "PPP (Q=6)"
        else -> "Okänd (Q=$quality)"
    }
}

data class PpkPosSummary(
    val bestEpoch: PpkEpochSolution,
    val totalEpochs: Int,
    val fixEpochs: Int,
    val floatEpochs: Int,
    val singleEpochs: Int
) {
    val fixPercent: Double
        get() = if (totalEpochs > 0) (fixEpochs * 100.0) / totalEpochs else 0.0

    val floatPercent: Double
        get() = if (totalEpochs > 0) (floatEpochs * 100.0) / totalEpochs else 0.0
}

/**
 * Tolkar RTKLIB .pos-resultatfiler (LLH-format) och väljer slutlig statisk lösning
 * med samma kvalitetsordning som RTKLIB (Fix > Float > DGNSS > Single, sista epoken i bästa klass).
 */
object PpkPosParser {

    private fun qualityPriority(q: Int): Int = when (q) {
        1 -> 1 // Fix
        6 -> 1 // PPP
        2 -> 2 // Float
        3 -> 3 // SBAS
        4 -> 4 // DGPS
        5 -> 5 // Single
        else -> 7
    }

    fun parseFile(file: File): PpkPosSummary? {
        if (!file.exists()) return null
        return parseLines(file.readLines(Charsets.UTF_8))
    }

    fun parseLines(lines: List<String>): PpkPosSummary? {
        var total = 0
        var fixCount = 0
        var floatCount = 0
        var singleCount = 0
        var best: PpkEpochSolution? = null

        for (rawLine in lines) {
            val line = rawLine.trim()
            if (line.isEmpty() || line.startsWith("%")) continue
            val parts = line.split(Regex("\\s+"))
            // Standard HMS-format: YYYY/MM/DD HH:MM:SS.SSS lat lon height Q ns sdn sde sdu sdne sdeu sdun age ratio (15 kolumner)
            // TOW-format:          WWWW SSSSSS.SSS lat lon height Q ns sdn sde sdu sdne sdeu sdun age ratio (15 kolumner)
            if (parts.size < 15) continue

            val lat = parts[2].toDoubleOrNull() ?: continue
            val lon = parts[3].toDoubleOrNull() ?: continue
            val height = parts[4].toDoubleOrNull() ?: continue
            val q = parts[5].toIntOrNull() ?: continue
            val ns = parts[6].toIntOrNull() ?: 0
            val sdn = parts[7].toDoubleOrNull() ?: 0.0
            val sde = parts[8].toDoubleOrNull() ?: 0.0
            val sdu = parts[9].toDoubleOrNull() ?: 0.0
            val age = parts[13].toDoubleOrNull() ?: 0.0
            val ratio = parts[14].toDoubleOrNull() ?: 0.0

            val epoch = PpkEpochSolution(
                timestampText = "${parts[0]} ${parts[1]}",
                latitudeDeg = lat,
                longitudeDeg = lon,
                ellipsoidalHeightM = height,
                quality = q,
                numSatellites = ns,
                sdnM = sdn,
                sdeM = sde,
                sduM = sdu,
                ageSec = age,
                ratio = ratio
            )

            total++
            when (q) {
                1 -> fixCount++
                2 -> floatCount++
                5 -> singleCount++
            }

            val currentBest = best
            if (currentBest == null || qualityPriority(epoch.quality) <= qualityPriority(currentBest.quality)) {
                best = epoch
            }
        }

        val chosen = best ?: return null
        return PpkPosSummary(
            bestEpoch = chosen,
            totalEpochs = total,
            fixEpochs = fixCount,
            floatEpochs = floatCount,
            singleEpochs = singleCount
        )
    }
}
