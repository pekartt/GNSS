package com.gnss.ntrip.geodesy

import java.util.Calendar
import kotlin.math.atan
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.cosh
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.sin
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

data class GeodeticCoordinate(
    val latitudeDeg: Double,
    val longitudeDeg: Double,
    val ellipsoidalHeightM: Double
)

data class EcefCoordinate(
    val x: Double,
    val y: Double,
    val z: Double
)

data class Sweref99TmPosition(
    val northing: Double,
    val easting: Double,
    val rh2000Height: Double,
    val ellipsoidalHeight: Double,
    val geoidUndulation: Double?
)

/**
 * Geodetiska beräkningar enligt Lantmäteriets specifikationer:
 * - Gauss-Krügers projektion för SWEREF 99 TM (EPSG:3006) på ellipsoiden GRS 80
 * - Konvertering mellan geodetiska (lat, lon, h) och geocentriska kartesiska (ECEF X, Y, Z)
 * - Tidsberoende Helmert-transformation ITRF2014/WGS 84 -> ETRS89/SWEREF 99 (EUREF TN1 / Altamimi 2018)
 */
object Sweref99TmConverter {

    // GRS 80-ellipsoiden (används av SWEREF 99 / ETRS89)
    private const val A = 6378137.0
    private const val F = 1.0 / 298.257222101
    private const val E2 = F * (2.0 - F)

    // Parametrar för SWEREF 99 TM (EPSG:3006)
    private const val CENTRAL_MERIDIAN_DEG = 15.0
    private const val SCALE = 0.9996
    private const val FALSE_NORTHING = 0.0
    private const val FALSE_EASTING = 500000.0

    // Förberäknade Krüger-koefficienter (4:e ordningen i n, noggrannhet < 0,1 mm)
    private val n = F / (2.0 - F)
    private val n2 = n * n
    private val n3 = n2 * n
    private val n4 = n3 * n

    private val aRoof = A / (1.0 + n) * (1.0 + n2 / 4.0 + n4 / 64.0)

    private val aCoeff = E2
    private val bCoeff = (5.0 * E2 * E2 - E2 * E2 * E2) / 6.0
    private val cCoeff = (104.0 * E2 * E2 * E2 - 45.0 * E2 * E2 * E2 * E2) / 120.0
    private val dCoeff = (1237.0 * E2 * E2 * E2 * E2) / 1260.0

    private val beta1 = 0.5 * n - (2.0 / 3.0) * n2 + (5.0 / 16.0) * n3 + (41.0 / 180.0) * n4
    private val beta2 = (13.0 / 48.0) * n2 - (3.0 / 5.0) * n3 + (557.0 / 1440.0) * n4
    private val beta3 = (61.0 / 240.0) * n3 - (103.0 / 140.0) * n4
    private val beta4 = (49561.0 / 161280.0) * n4

    private val delta1 = 0.5 * n - (2.0 / 3.0) * n2 + (37.0 / 96.0) * n3 - (1.0 / 360.0) * n4
    private val delta2 = (1.0 / 48.0) * n2 + (1.0 / 15.0) * n3 - (437.0 / 1440.0) * n4
    private val delta3 = (17.0 / 480.0) * n3 - (37.0 / 840.0) * n4
    private val delta4 = (4397.0 / 161280.0) * n4

    private val aStar = E2 + E2 * E2 + E2 * E2 * E2 + E2 * E2 * E2 * E2
    private val bStar = -(7.0 * E2 * E2 + 17.0 * E2 * E2 * E2 + 30.0 * E2 * E2 * E2 * E2) / 6.0
    private val cStar = (224.0 * E2 * E2 * E2 + 889.0 * E2 * E2 * E2 * E2) / 120.0
    private val dStar = -(4279.0 * E2 * E2 * E2 * E2) / 1260.0

    /**
     * Projicerar geodetiska koordinater i SWEREF 99 (latitud, longitud i grader)
     * till plana koordinater (Northing, Easting i meter) i SWEREF 99 TM (EPSG:3006).
     */
    fun geodeticToSweref99Tm(latitudeDeg: Double, longitudeDeg: Double): Pair<Double, Double> {
        val phi = Math.toRadians(latitudeDeg)
        val lambda = Math.toRadians(longitudeDeg)
        val lambdaZero = Math.toRadians(CENTRAL_MERIDIAN_DEG)

        val sinPhi = sin(phi)
        val cosPhi = cos(phi)
        val sin2Phi = sinPhi * sinPhi

        val phiStar = phi - sinPhi * cosPhi * (
            aCoeff +
                bCoeff * sin2Phi +
                cCoeff * sin2Phi * sin2Phi +
                dCoeff * sin2Phi * sin2Phi * sin2Phi
            )

        val deltaLambda = lambda - lambdaZero
        val xiPrim = atan(tan(phiStar) / cos(deltaLambda))
        val etaPrim = atanh(cos(phiStar) * sin(deltaLambda))

        val northing = SCALE * aRoof * (
            xiPrim +
                beta1 * sin(2.0 * xiPrim) * cosh(2.0 * etaPrim) +
                beta2 * sin(4.0 * xiPrim) * cosh(4.0 * etaPrim) +
                beta3 * sin(6.0 * xiPrim) * cosh(6.0 * etaPrim) +
                beta4 * sin(8.0 * xiPrim) * cosh(8.0 * etaPrim)
            ) + FALSE_NORTHING

        val easting = SCALE * aRoof * (
            etaPrim +
                beta1 * cos(2.0 * xiPrim) * sinh(2.0 * etaPrim) +
                beta2 * cos(4.0 * xiPrim) * sinh(4.0 * etaPrim) +
                beta3 * cos(6.0 * xiPrim) * sinh(6.0 * etaPrim) +
                beta4 * cos(8.0 * xiPrim) * sinh(8.0 * etaPrim)
            ) + FALSE_EASTING

        return Pair(northing, easting)
    }

    /**
     * Invers projektion från SWEREF 99 TM (Northing, Easting) till geodetiska (latitud, longitud i grader).
     */
    fun sweref99TmToGeodetic(northing: Double, easting: Double): Pair<Double, Double> {
        val xi = (northing - FALSE_NORTHING) / (SCALE * aRoof)
        val eta = (easting - FALSE_EASTING) / (SCALE * aRoof)

        val xiPrim = xi -
            delta1 * sin(2.0 * xi) * cosh(2.0 * eta) -
            delta2 * sin(4.0 * xi) * cosh(4.0 * eta) -
            delta3 * sin(6.0 * xi) * cosh(6.0 * eta) -
            delta4 * sin(8.0 * xi) * cosh(8.0 * eta)

        val etaPrim = eta -
            delta1 * cos(2.0 * xi) * sinh(2.0 * eta) -
            delta2 * cos(4.0 * xi) * sinh(4.0 * eta) -
            delta3 * cos(6.0 * xi) * sinh(6.0 * eta) -
            delta4 * cos(8.0 * xi) * sinh(8.0 * eta)

        val phiStar = kotlin.math.asin(sin(xiPrim) / cosh(etaPrim))
        val deltaLambda = atan(sinh(etaPrim) / cos(xiPrim))

        val sinPhiStar = sin(phiStar)
        val cosPhiStar = cos(phiStar)
        val sin2PhiStar = sinPhiStar * sinPhiStar

        val phi = phiStar + sinPhiStar * cosPhiStar * (
            aStar +
                bStar * sin2PhiStar +
                cStar * sin2PhiStar * sin2PhiStar +
                dStar * sin2PhiStar * sin2PhiStar * sin2PhiStar
            )
        val lambda = Math.toRadians(CENTRAL_MERIDIAN_DEG) + deltaLambda

        return Pair(Math.toDegrees(phi), Math.toDegrees(lambda))
    }

    /**
     * Konverterar geodetiska koordinater (lat, lon, ellipsoidhöjd) till geocentriska ECEF (X, Y, Z).
     */
    fun geodeticToEcef(coord: GeodeticCoordinate): EcefCoordinate {
        val lat = Math.toRadians(coord.latitudeDeg)
        val lon = Math.toRadians(coord.longitudeDeg)
        val sinLat = sin(lat)
        val cosLat = cos(lat)
        val primeVerticalRadius = A / sqrt(1.0 - E2 * sinLat * sinLat)

        val x = (primeVerticalRadius + coord.ellipsoidalHeightM) * cosLat * cos(lon)
        val y = (primeVerticalRadius + coord.ellipsoidalHeightM) * cosLat * sin(lon)
        val z = (primeVerticalRadius * (1.0 - E2) + coord.ellipsoidalHeightM) * sinLat
        return EcefCoordinate(x, y, z)
    }

    /**
     * Konverterar geocentriska ECEF-koordinater (X, Y, Z) till geodetiska (lat, lon, ellipsoidhöjd).
     */
    fun ecefToGeodetic(ecef: EcefCoordinate): GeodeticCoordinate {
        val lon = atan2(ecef.y, ecef.x)
        val p = hypot(ecef.x, ecef.y)
        var lat = atan2(ecef.z, p * (1.0 - E2))
        var primeVerticalRadius = A

        repeat(10) {
            val sinLat = sin(lat)
            primeVerticalRadius = A / sqrt(1.0 - E2 * sinLat * sinLat)
            lat = atan2(ecef.z + E2 * primeVerticalRadius * sinLat, p)
        }

        val cosLat = cos(lat)
        val height = if (kotlin.math.abs(cosLat) > 1e-10) {
            p / cosLat - primeVerticalRadius
        } else {
            kotlin.math.abs(ecef.z) / kotlin.math.abs(sin(lat)) - primeVerticalRadius * (1.0 - E2)
        }

        return GeodeticCoordinate(
            latitudeDeg = Math.toDegrees(lat),
            longitudeDeg = Math.toDegrees(lon),
            ellipsoidalHeightM = height
        )
    }

    /**
     * Transformerar okorrigerade WGS 84 / ITRF2014-koordinater vid angiven epok (decimalår)
     * till ETRS89 / SWEREF 99 med EUREF:s 14-parameters tidsberoende Helmert-transformation.
     * Används när Bluetooth-mottagaren skickar fristående WGS 84 (utan aktiv RTK/DGNSS-fix).
     */
    fun wgs84ToSweref99(
        wgs84: GeodeticCoordinate,
        epochYear: Double = currentDecimalYear()
    ): GeodeticCoordinate {
        val ecef = geodeticToEcef(wgs84)
        val dt = epochYear - 2010.0

        val masToRad = Math.PI / (180.0 * 3600.0 * 1000.0)
        val tx = 0.0547 + 0.0001 * dt
        val ty = 0.0522 + 0.0001 * dt
        val tz = -0.0741 - 0.0019 * dt
        val d = (1.89 + 0.11 * dt) * 1e-9
        val rx = (1.701 + 0.085 * dt) * masToRad
        val ry = (10.290 + 0.531 * dt) * masToRad
        val rz = (-16.632 - 0.770 * dt) * masToRad

        val xe = ecef.x + tx + d * ecef.x - rz * ecef.y + ry * ecef.z
        val ye = ecef.y + ty + rz * ecef.x + d * ecef.y - rx * ecef.z
        val ze = ecef.z + tz - ry * ecef.x + rx * ecef.y + d * ecef.z

        return ecefToGeodetic(EcefCoordinate(xe, ye, ze))
    }

    /**
     * Komplett beräkning från inkommande GNSS-position till SWEREF 99 TM (N, E) och RH 2000-höjd.
     *
     * @param input Koordinater från GNSS-mottagaren.
     * @param isAlreadySweref99 true om mottagaren har aktiv RTK/DGNSS-fix mot SWEREF 99 NTRIP-caster
     *        (då ligger NMEA-positionen redan i SWEREF 99); false om mottagaren skickar ren WGS 84.
     * @param geoidModel SWEN17_RH2000-geoidmodell för beräkning av höjd i RH 2000.
     * @param fallbackMslHeight Reservhöjd (från NMEA GGA) om koordinaten ligger utanför Sverige.
     */
    fun toSweref99TmAndRh2000(
        input: GeodeticCoordinate,
        isAlreadySweref99: Boolean,
        geoidModel: Swen17GeoidModel?,
        fallbackMslHeight: Double? = null,
        epochYear: Double = currentDecimalYear(),
        hasEllipsoidalHeight: Boolean = true,
        basePcoNorthM: Double = 0.0,
        basePcoEastM: Double = 0.0,
        basePcoUpM: Double = 0.0,
        roverAntennaHeightM: Double = 0.0
    ): Sweref99TmPosition {
        val sweref99 = if (isAlreadySweref99) {
            input
        } else {
            wgs84ToSweref99(input, epochYear)
        }

        val (rawNorthing, rawEasting) = geodeticToSweref99Tm(sweref99.latitudeDeg, sweref99.longitudeDeg)
        val northing = rawNorthing + basePcoNorthM
        val easting = rawEasting + basePcoEastM
        val netHeightAdjustment = basePcoUpM - roverAntennaHeightM
        val adjustedEllipsoidalHeight = sweref99.ellipsoidalHeightM + netHeightAdjustment

        val geoidN = if (hasEllipsoidalHeight) {
            geoidModel?.getGeoidUndulation(sweref99.latitudeDeg, sweref99.longitudeDeg)
        } else {
            null
        }

        val rh2000Height = when {
            geoidN != null -> adjustedEllipsoidalHeight - geoidN
            fallbackMslHeight != null -> fallbackMslHeight + netHeightAdjustment
            else -> adjustedEllipsoidalHeight
        }

        return Sweref99TmPosition(
            northing = northing,
            easting = easting,
            rh2000Height = rh2000Height,
            ellipsoidalHeight = adjustedEllipsoidalHeight,
            geoidUndulation = geoidN
        )
    }

    fun currentDecimalYear(): Double {
        val cal = Calendar.getInstance()
        val year = cal.get(Calendar.YEAR)
        val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)
        val daysInYear = cal.getActualMaximum(Calendar.DAY_OF_YEAR)
        return year + (dayOfYear - 1.0) / daysInYear.toDouble()
    }

    private fun atanh(x: Double): Double = 0.5 * ln((1.0 + x) / (1.0 - x))
}
