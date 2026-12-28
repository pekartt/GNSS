package com.gnss.ntrip.geodesy

import android.content.Context
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.InputStream

/**
 * Lantmäteriets officiella geoidmodell SWEN17_RH2000 (CC0) för omvandling
 * från ellipsoidhöjd i SWEREF 99 till höjd över havet i RH 2000:
 *     H_RH2000 = h_SWEREF99 - N_SWEN17(lat, lon)
 *
 * Läser den inbäddade binära gridfilen assets/swen17_rh2000.bin (0,01° x 0,02° upplösning,
 * 54°–70°N, 10°–25°E) och beräknar geoidhöjden med bilinjär interpolation.
 */
class Swen17GeoidModel private constructor(
    private val width: Int,
    private val height: Int,
    private val latMax: Double,
    private val lonMin: Double,
    private val dLat: Double,
    private val dLon: Double,
    private val valuesTenthMm: IntArray
) {
    val latMin: Double = latMax - (height - 1) * dLat
    val lonMax: Double = lonMin + (width - 1) * dLon

    /**
     * Returnerar geoidhöjden N (i meter) vid angiven SWEREF 99-latitud och -longitud,
     * eller null om punkten ligger utanför gridets täckningsområde (54°–70°N, 10°–25°E).
     */
    fun getGeoidUndulation(latDeg: Double, lonDeg: Double): Double? {
        if (latDeg < latMin || latDeg > latMax || lonDeg < lonMin || lonDeg > lonMax) {
            return null
        }

        val colF = (lonDeg - lonMin) / dLon
        val rowF = (latMax - latDeg) / dLat

        val c0 = colF.toInt().coerceIn(0, width - 2)
        val r0 = rowF.toInt().coerceIn(0, height - 2)
        val dc = (colF - c0).coerceIn(0.0, 1.0)
        val dr = (rowF - r0).coerceIn(0.0, 1.0)

        val v00 = valuesTenthMm[r0 * width + c0] * 1e-4
        val v10 = valuesTenthMm[r0 * width + (c0 + 1)] * 1e-4
        val v01 = valuesTenthMm[(r0 + 1) * width + c0] * 1e-4
        val v11 = valuesTenthMm[(r0 + 1) * width + (c0 + 1)] * 1e-4

        return v00 * (1.0 - dc) * (1.0 - dr) +
            v10 * dc * (1.0 - dr) +
            v01 * (1.0 - dc) * dr +
            v11 * dc * dr
    }

    /**
     * Beräknar höjd i RH 2000 (meter) från ellipsoidhöjd i SWEREF 99.
     */
    fun ellipsoidalToRh2000(latDeg: Double, lonDeg: Double, ellipsoidalHeightM: Double): Double? {
        val n = getGeoidUndulation(latDeg, lonDeg) ?: return null
        return ellipsoidalHeightM - n
    }

    companion object {
        const val ASSET_FILE_NAME = "swen17_rh2000.bin"

        fun loadFromAssets(context: Context): Swen17GeoidModel {
            context.assets.open(ASSET_FILE_NAME).use { raw ->
                return loadFromStream(raw)
            }
        }

        fun loadFromStream(stream: InputStream): Swen17GeoidModel {
            DataInputStream(BufferedInputStream(stream, 65536)).use { dis ->
                val magic = ByteArray(4)
                dis.readFully(magic)
                require(String(magic, Charsets.US_ASCII) == "SW17") {
                    "Ogiltig SWEN17_RH2000-gridfil"
                }
                val width = dis.readInt()
                val height = dis.readInt()
                val latMax = dis.readDouble()
                val lonMin = dis.readDouble()
                val dLat = dis.readDouble()
                val dLon = dis.readDouble()

                val data = IntArray(width * height)
                for (r in 0 until height) {
                    val rowOffset = r * width
                    var value = dis.readInt()
                    data[rowOffset] = value
                    for (c in 1 until width) {
                        value += dis.readShort().toInt()
                        data[rowOffset + c] = value
                    }
                }
                return Swen17GeoidModel(width, height, latMax, lonMin, dLat, dLon, data)
            }
        }
    }
}
