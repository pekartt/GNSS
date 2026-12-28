package com.gnss.ntrip.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.gnss.ntrip.R
import com.gnss.ntrip.gnss.GnssConstellation
import com.gnss.ntrip.gnss.SatelliteInfo
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Polärt satellitdiagram (Skyplot) med Zenith (90°) i mitten och horisonten (0°) på yttre cirkeln.
 * Visar synliga satelliter färgkodade per konstellation och skiljer på satelliter som används i fixen
 * (fylld cirkel) kontra enbart synliga satelliter (ihålig ring).
 */
class SkyplotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var satellites: List<SatelliteInfo> = emptyList()

    private val density = resources.displayMetrics.density

    private val bgCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFF8FBFD.toInt()
    }

    private val horizonCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = ContextCompat.getColor(context, R.color.primary)
    }

    private val elevationRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0xFFB0C4D4.toInt()
        pathEffect = DashPathEffect(floatArrayOf(5f * density, 5f * density), 0f)
    }

    private val radialLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0xFFD4DFE8.toInt()
    }

    private val zenithCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = ContextCompat.getColor(context, R.color.primary)
    }

    private val compassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_primary)
        textSize = 11.5f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val ringLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_secondary)
        textSize = 9.5f * density
        textAlign = Paint.Align.LEFT
    }

    private val infoTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_secondary)
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
    }

    private val satFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val satStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
    }

    private val satTextUsedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 8.5f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val satTextUnusedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_primary)
        textSize = 8.5f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val legendTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_secondary)
        textSize = 10.5f * density
        textAlign = Paint.Align.LEFT
    }

    fun setSatellites(list: List<SatelliteInfo>) {
        satellites = list
        invalidate()
    }

    fun clear() {
        satellites = emptyList()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredW = (280f * density).toInt()
        val w = resolveSize(desiredW, widthMeasureSpec)
        val desiredH = (min(w, (270f * density).toInt()) + (38f * density).toInt())
        val h = resolveSize(desiredH, heightMeasureSpec)
        setMeasuredDimension(w, h.coerceAtLeast((220f * density).toInt()))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val legendHeight = 36f * density
        val topPadding = 22f * density
        val sidePadding = 24f * density
        val availW = (width - sidePadding * 2f).coerceAtLeast(60f * density)
        val availH = (height - topPadding - legendHeight - 16f * density).coerceAtLeast(60f * density)

        val radiusPx = min(availW, availH) / 2f
        val cx = width / 2f
        val cy = topPadding + radiusPx

        // Bakgrund och koncentriska elevationscirklar (0° horisont, 30°, 60°)
        canvas.drawCircle(cx, cy, radiusPx, bgCirclePaint)
        canvas.drawCircle(cx, cy, radiusPx * (60f / 90f), elevationRingPaint) // 30° elevation
        canvas.drawCircle(cx, cy, radiusPx * (30f / 90f), elevationRingPaint) // 60° elevation

        // Azimutlinjer var 45°
        for (deg in 0 until 180 step 45) {
            val rad = Math.toRadians(deg.toDouble())
            val dx = (radiusPx * sin(rad)).toFloat()
            val dy = (radiusPx * cos(rad)).toFloat()
            canvas.drawLine(cx - dx, cy + dy, cx + dx, cy - dy, radialLinePaint)
        }

        // Yttre horisontcirkel (0°)
        canvas.drawCircle(cx, cy, radiusPx, horizonCirclePaint)

        // Zenith-markering (90°) i mitten
        val zHalf = 4f * density
        canvas.drawLine(cx - zHalf, cy, cx + zHalf, cy, zenithCrossPaint)
        canvas.drawLine(cx, cy - zHalf, cx, cy + zHalf, zenithCrossPaint)

        // Elevationsetiketter längs nord-axeln (60°, 30°, 0°) + Zenith
        canvas.drawText("Z", cx + 4f * density, cy - 3f * density, ringLabelPaint)
        canvas.drawText("60°", cx + 3f * density, cy - radiusPx * (30f / 90f) + 10f * density, ringLabelPaint)
        canvas.drawText("30°", cx + 3f * density, cy - radiusPx * (60f / 90f) + 10f * density, ringLabelPaint)

        // Kompassetiketter (N, Ö, S, V)
        val textHalf = 4f * density
        canvas.drawText("N", cx, cy - radiusPx - 6f * density, compassPaint)
        canvas.drawText("S", cx, cy + radiusPx + 14f * density, compassPaint)
        canvas.drawText("Ö", cx + radiusPx + 11f * density, cy + textHalf, compassPaint)
        canvas.drawText("V", cx - radiusPx - 11f * density, cy + textHalf, compassPaint)

        // Plotta satelliter (rita oanvända först, använda ovanpå så de syns tydligast)
        val ordered = satellites.sortedBy { it.usedInFix }
        val dotRadius = 9.5f * density

        for (sat in ordered) {
            val (xNorm, yNorm) = polarToNormalized(sat.elevationDeg.toDouble(), sat.azimuthDeg.toDouble())
            val px = cx + (xNorm * radiusPx).toFloat()
            val py = cy - (yNorm * radiusPx).toFloat()
            val color = constellationColor(sat.constellation)

            if (sat.usedInFix) {
                satFillPaint.color = color
                satStrokePaint.color = 0xFFFFFFFF.toInt()
                canvas.drawCircle(px, py, dotRadius, satFillPaint)
                canvas.drawCircle(px, py, dotRadius, satStrokePaint)
                canvas.drawText(sat.shortLabel(), px, py + 3f * density, satTextUsedPaint)
            } else {
                satFillPaint.color = 0xE6FFFFFF.toInt()
                satStrokePaint.color = color
                canvas.drawCircle(px, py, dotRadius, satFillPaint)
                canvas.drawCircle(px, py, dotRadius, satStrokePaint)
                canvas.drawText(sat.shortLabel(), px, py + 3f * density, satTextUnusedPaint)
            }
        }

        // Sammanfattning & konstellationslegend längst ned
        val legendTop = cy + radiusPx + 22f * density
        val usedCount = satellites.count { it.usedInFix }
        if (satellites.isEmpty()) {
            canvas.drawText(
                "Zenith (90°) i mitten • Horisont (0°) på cirkeln • Väntar på satellitdata (GSV)",
                cx,
                legendTop + 6f * density,
                infoTextPaint
            )
        } else {
            canvas.drawText(
                "Synliga: ${satellites.size}  •  I lösning: $usedCount  (fylld = använd, ring = synlig)",
                cx,
                legendTop + 2f * density,
                infoTextPaint
            )
            drawLegendRow(canvas, cx, legendTop + 17f * density)
        }
    }

    private fun drawLegendRow(canvas: Canvas, cx: Float, baselineY: Float) {
        val entries = listOf(
            GnssConstellation.GPS,
            GnssConstellation.GLONASS,
            GnssConstellation.GALILEO,
            GnssConstellation.BEIDOU
        )
        val itemWidth = 54f * density
        val totalWidth = itemWidth * entries.size
        var x = cx - totalWidth / 2f
        val dotR = 4f * density

        for (c in entries) {
            satFillPaint.color = constellationColor(c)
            canvas.drawCircle(x + dotR, baselineY - 3.5f * density, dotR, satFillPaint)
            canvas.drawText(c.displayName, x + dotR * 2f + 4f * density, baselineY, legendTextPaint)
            x += itemWidth
        }
    }

    private fun constellationColor(constellation: GnssConstellation): Int = when (constellation) {
        GnssConstellation.GPS -> 0xFF1565C0.toInt()     // Blå
        GnssConstellation.GLONASS -> 0xFFD84315.toInt() // Orange-röd
        GnssConstellation.GALILEO -> 0xFF6A1B9A.toInt() // Lila
        GnssConstellation.BEIDOU -> 0xFF00796B.toInt()  // Grön/teal
        GnssConstellation.QZSS -> 0xFFF9A825.toInt()    // Amber
        GnssConstellation.OTHER -> 0xFF546E7A.toInt()   // Gråblå
    }

    companion object {
        /**
         * Konverterar elevation (0° = horisont, 90° = zenith) och azimut (0° = N, 90° = Ö, 180° = S, 270° = V)
         * till normaliserade koordinater (xNorm, yNorm) i [-1, 1] där:
         * - Zenith (90°) ligger i (0, 0)
         * - Horisont (0°) ligger på enhetscirkeln r = 1
         * - xNorm > 0 är österut (höger), yNorm > 0 är norrut (uppåt).
         */
        fun polarToNormalized(elevationDeg: Double, azimuthDeg: Double): Pair<Double, Double> {
            val clampedElev = elevationDeg.coerceIn(0.0, 90.0)
            val rNorm = (90.0 - clampedElev) / 90.0
            val azRad = Math.toRadians(azimuthDeg)
            val xNorm = rNorm * sin(azRad)
            val yNorm = rNorm * cos(azRad)
            return Pair(xNorm, yNorm)
        }
    }
}
