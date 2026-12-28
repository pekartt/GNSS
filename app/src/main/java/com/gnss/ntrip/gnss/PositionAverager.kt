package com.gnss.ntrip.gnss

import com.gnss.ntrip.geodesy.Sweref99TmPosition

data class AveragedPosition(
    val meanNorthing: Double,
    val meanEasting: Double,
    val meanHeightRh2000: Double,
    val sampleCount: Int
)

/**
 * Beräknar löpande medelvärden för Northing, Easting och RH 2000-höjd
 * med Welfords numeriskt stabila metod (för att undvika avrundningsfel vid stora koordinatvärden).
 */
class PositionAverager {

    private var count: Int = 0
    private var meanN: Double = 0.0
    private var meanE: Double = 0.0
    private var meanH: Double = 0.0

    @Synchronized
    fun addSample(position: Sweref99TmPosition): AveragedPosition {
        count++
        val inv = 1.0 / count
        meanN += (position.northing - meanN) * inv
        meanE += (position.easting - meanE) * inv
        meanH += (position.rh2000Height - meanH) * inv
        return AveragedPosition(
            meanNorthing = meanN,
            meanEasting = meanE,
            meanHeightRh2000 = meanH,
            sampleCount = count
        )
    }

    @Synchronized
    fun current(): AveragedPosition? {
        if (count == 0) return null
        return AveragedPosition(meanN, meanE, meanH, count)
    }

    @Synchronized
    fun reset() {
        count = 0
        meanN = 0.0
        meanE = 0.0
        meanH = 0.0
    }
}
