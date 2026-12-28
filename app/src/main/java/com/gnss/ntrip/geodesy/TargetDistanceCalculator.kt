package com.gnss.ntrip.geodesy

import java.util.Locale
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

data class TargetOffset2D(
    val distanceMeters: Double,
    val deltaNorthing: Double,
    val deltaEasting: Double,
    val bearingDeg: Double
) {
    fun compassDirection(): String {
        val dirs = arrayOf("N", "NÖ", "Ö", "SÖ", "S", "SV", "V", "NV")
        val idx = ((bearingDeg + 22.5) / 45.0).toInt() and 7
        return dirs[idx]
    }

    fun formatDistanceSummary(): String {
        val distLine = if (distanceMeters < 1.0) {
            String.format(Locale.US, "Avstånd: %.3f m (%.1f cm)", distanceMeters, distanceMeters * 100.0)
        } else {
            String.format(Locale.US, "Avstånd: %.3f m", distanceMeters)
        }
        val dirPart = if (distanceMeters >= 0.001) {
            String.format(Locale.US, "  •  %d° (%s)", bearingDeg.roundToInt() % 360, compassDirection())
        } else {
            ""
        }
        val deltaLine = String.format(
            Locale.US,
            "ΔN: %+.3f m  •  ΔE: %+.3f m%s",
            deltaNorthing,
            deltaEasting,
            dirPart
        )
        return "$distLine\n$deltaLine"
    }
}

/**
 * Beräknar plant 2D-avstånd (ignorerar höjd) i SWEREF 99 TM mellan senaste medelvärde och angivet mål.
 */
object TargetDistanceCalculator {

    /**
     * Tolkar en inmatad koordinat i SWEREF 99 TM (stöder både punkt och kommatecken samt ev. avslutande "m").
     */
    fun parseCoordinate(raw: String?): Double? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.trim()
            .removeSuffix("m")
            .removeSuffix("M")
            .trim()
            .replace(" ", "")
            .replace(',', '.')
        val value = cleaned.toDoubleOrNull() ?: return null
        return if (value.isFinite()) value else null
    }

    /**
     * Beräknar 2D-avstånd, ΔN, ΔE och bäring (0° = N, 90° = Ö) från medelvärdet till målpositionen.
     * Höjdkoordinaten ignoreras.
     */
    fun compute2d(
        meanNorthing: Double,
        meanEasting: Double,
        targetNorthing: Double,
        targetEasting: Double
    ): TargetOffset2D {
        val dN = targetNorthing - meanNorthing
        val dE = targetEasting - meanEasting
        val dist = hypot(dN, dE)
        val bearing = (Math.toDegrees(atan2(dE, dN)) + 360.0) % 360.0
        return TargetOffset2D(
            distanceMeters = dist,
            deltaNorthing = dN,
            deltaEasting = dE,
            bearingDeg = bearing
        )
    }

    /**
     * Beräknar höjdskillnaden (målhöjd − medelvärdeshöjd i RH 2000).
     * Positivt värde innebär att målet ligger högre än medelvärdet.
     */
    fun computeHeightDiff(meanHeightRh2000: Double, targetHeightRh2000: Double): Double {
        return targetHeightRh2000 - meanHeightRh2000
    }

    fun formatHeightDiff(deltaHeightMeters: Double): String {
        val absDiff = kotlin.math.abs(deltaHeightMeters)
        val relation = when {
            absDiff < 0.0005 -> "samma höjd"
            deltaHeightMeters > 0.0 -> "mål högre"
            else -> "mål lägre"
        }
        return if (absDiff < 1.0 && absDiff >= 0.0005) {
            String.format(
                Locale.US,
                "ΔH: %+.3f m (%+.1f cm, %s)",
                deltaHeightMeters,
                deltaHeightMeters * 100.0,
                relation
            )
        } else {
            String.format(Locale.US, "ΔH: %+.3f m (%s)", deltaHeightMeters, relation)
        }
    }
}
