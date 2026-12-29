package com.gnss.ntrip.gnss

import com.gnss.ntrip.geodesy.Sweref99TmPosition
import kotlin.math.hypot
import kotlin.math.sqrt

data class AveragedPosition(
    val meanNorthing: Double,
    val meanEasting: Double,
    val meanHeightRh2000: Double,
    val sampleCount: Int,
    val stdDevNorthing: Double? = null,
    val stdDevEasting: Double? = null,
    val stdDevHeight: Double? = null
) {
    /** Faktisk horisontell spridning (1σ HRMS = sqrt(σN² + σE²)) i meter, eller null om n < 2. */
    val hrmsMeters: Double?
        get() = if (stdDevNorthing != null && stdDevEasting != null) {
            hypot(stdDevNorthing, stdDevEasting)
        } else {
            null
        }

    /** Faktisk vertikal spridning (1σ VRMS = σH) i meter, eller null om n < 2. */
    val vrmsMeters: Double?
        get() = stdDevHeight
}

/**
 * Beräknar löpande medelvärden och empirisk standardavvikelse (1σ) för Northing, Easting och RH 2000-höjd
 * med Welfords numeriskt stabila metod (undviker avrundningsfel vid stora koordinatvärden).
 */
class PositionAverager {

    private var count: Int = 0
    private var meanN: Double = 0.0
    private var meanE: Double = 0.0
    private var meanH: Double = 0.0
    private var m2N: Double = 0.0
    private var m2E: Double = 0.0
    private var m2H: Double = 0.0
    private var usesSwen17Height: Boolean? = null

    @Synchronized
    fun addSample(position: Sweref99TmPosition): AveragedPosition {
        if (count == 0) {
            usesSwen17Height = position.geoidUndulation != null
        }
        count++
        val inv = 1.0 / count

        val dN = position.northing - meanN
        meanN += dN * inv
        val dN2 = position.northing - meanN
        m2N += dN * dN2

        val dE = position.easting - meanE
        meanE += dE * inv
        val dE2 = position.easting - meanE
        m2E += dE * dE2

        val dH = position.rh2000Height - meanH
        meanH += dH * inv
        val dH2 = position.rh2000Height - meanH
        m2H += dH * dH2

        return buildSnapshotLocked()
    }

    @Synchronized
    fun current(): AveragedPosition? {
        if (count == 0) return null
        return buildSnapshotLocked()
    }

    /**
     * true om pågående medelvärde består av RH 2000 (SWEN17), false om det består av NMEA MSL,
     * eller null om inga mätningar ännu lagts in.
     */
    @Synchronized
    fun currentHeightUsesSwen17(): Boolean? = usesSwen17Height

    @Synchronized
    fun reset() {
        count = 0
        meanN = 0.0
        meanE = 0.0
        meanH = 0.0
        m2N = 0.0
        m2E = 0.0
        m2H = 0.0
        usesSwen17Height = null
    }

    private fun buildSnapshotLocked(): AveragedPosition {
        val sdN = if (count >= 2) sqrt((m2N / (count - 1)).coerceAtLeast(0.0)) else null
        val sdE = if (count >= 2) sqrt((m2E / (count - 1)).coerceAtLeast(0.0)) else null
        val sdH = if (count >= 2) sqrt((m2H / (count - 1)).coerceAtLeast(0.0)) else null
        return AveragedPosition(
            meanNorthing = meanN,
            meanEasting = meanE,
            meanHeightRh2000 = meanH,
            sampleCount = count,
            stdDevNorthing = sdN,
            stdDevEasting = sdE,
            stdDevHeight = sdH
        )
    }

    companion object {
        /**
         * Avgör om en mätning får ingå i medelvärdesbildningen utan att blanda höjdsystem
         * (RH 2000 via SWEN17 vs. NMEA MSL-reservhöjd).
         */
        fun shouldIncludeInAverage(
            geoidModelLoaded: Boolean,
            geoidLoadFailed: Boolean,
            isInsideSwen17: Boolean,
            hasSwen17Height: Boolean,
            averagerHasSwen17Samples: Boolean?
        ): Boolean {
            // Vänta tills SWEN17_RH2000 laddat klart vid appstart
            if (!geoidModelLoaded && !geoidLoadFailed) return false
            // Inom Sverige (SWEN17-området) krävs alltid riktig SWEN17-höjd i medelvärdet
            if (isInsideSwen17 && !hasSwen17Height) return false
            // Blanda aldrig RH 2000 (SWEN17) och NMEA MSL i samma pågående medelvärde
            if (averagerHasSwen17Samples != null && averagerHasSwen17Samples != hasSwen17Height) {
                return false
            }
            return true
        }
    }
}
