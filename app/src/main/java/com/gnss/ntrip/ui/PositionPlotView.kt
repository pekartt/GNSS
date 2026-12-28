package com.gnss.ntrip.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.gnss.ntrip.R
import java.util.Locale
import kotlin.math.hypot
import kotlin.math.min

data class PlottedPoint(
    val northing: Double,
    val easting: Double
)

/**
 * Grafisk måltavla som ritar en cirkel med valbar radie r (i meter),
 * centrerad på senaste medelvärdet (Easting, Northing).
 * Inkommande mätpunkter plottas relativt senaste medelvärdet inuti cirkeln.
 */
class PositionPlotView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val points = mutableListOf<PlottedPoint>()
    private var meanNorthing: Double? = null
    private var meanEasting: Double? = null

    var radiusMeters: Double = 1.0
        set(value) {
            if (value > 0.0) {
                field = value
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density
    private val clipPath = Path()

    private val circleFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFF8FBFD.toInt()
    }

    private val outerCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = ContextCompat.getColor(context, R.color.primary)
    }

    private val innerCirclePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0xFFB0C4D4.toInt()
        pathEffect = DashPathEffect(floatArrayOf(6f * density, 5f * density), 0f)
    }

    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * density
        color = 0xFFCBD8E2.toInt()
    }

    private val compassPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_secondary)
        textSize = 11f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_secondary)
        textSize = 11f * density
        textAlign = Paint.Align.LEFT
    }

    private val historyPointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCC1B6CA8.toInt()
    }

    private val latestPointFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.status_ok)
    }

    private val latestPointStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = 0xFFFFFFFF.toInt()
    }

    private val centerCrossPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.8f * density
        color = ContextCompat.getColor(context, R.color.danger)
    }

    fun addPoint(northing: Double, easting: Double, currentMeanN: Double, currentMeanE: Double) {
        if (points.size >= MAX_STORED_POINTS) {
            points.removeAt(0)
        }
        points.add(PlottedPoint(northing = northing, easting = easting))
        meanNorthing = currentMeanN
        meanEasting = currentMeanE
        invalidate()
    }

    fun clearPoints() {
        points.clear()
        meanNorthing = null
        meanEasting = null
        invalidate()
    }

    fun getPointCount(): Int = points.size

    fun getInsideCount(): Int {
        val mN = meanNorthing ?: return 0
        val mE = meanEasting ?: return 0
        return countPointsInside(points, mN, mE, radiusMeters)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredSize = (240f * density).toInt()
        val w = resolveSize(desiredSize, widthMeasureSpec)
        val h = resolveSize(min(w, (260f * density).toInt()), heightMeasureSpec)
        val side = min(w, h).coerceAtLeast((180f * density).toInt())
        setMeasuredDimension(w, side)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val padding = 24f * density
        val cx = width / 2f
        val cy = height / 2f
        val radiusPx = (min(width, height) / 2f - padding).coerceAtLeast(20f * density)

        // Bakgrundscirkel och inre stödlinjer
        canvas.drawCircle(cx, cy, radiusPx, circleFillPaint)
        canvas.drawCircle(cx, cy, radiusPx * 0.5f, innerCirclePaint)

        // Korshår N-S och V-Ö
        canvas.drawLine(cx - radiusPx, cy, cx + radiusPx, cy, axisPaint)
        canvas.drawLine(cx, cy - radiusPx, cx, cy + radiusPx, axisPaint)

        // Kompassmarkeringar
        val textOffset = 4f * density
        canvas.drawText("N", cx, cy - radiusPx - 6f * density, compassPaint)
        canvas.drawText("S", cx, cy + radiusPx + 14f * density, compassPaint)
        canvas.drawText("Ö", cx + radiusPx + 11f * density, cy + textOffset, compassPaint)
        canvas.drawText("V", cx - radiusPx - 11f * density, cy + textOffset, compassPaint)

        // Plotta alla punkter inuti cirkeln relativt senaste medelvärdet
        val mN = meanNorthing
        val mE = meanEasting
        var insideCount = 0

        if (mN != null && mE != null && points.isNotEmpty()) {
            val saveCount = canvas.save()
            clipPath.reset()
            clipPath.addCircle(cx, cy, radiusPx, Path.Direction.CW)
            canvas.clipPath(clipPath)

            val pointRadius = 3.2f * density
            val latestRadius = 4.8f * density
            val lastIdx = points.lastIndex

            for (i in points.indices) {
                val pt = points[i]
                val dE = pt.easting - mE
                val dN = pt.northing - mN
                val dist = hypot(dE, dN)
                if (dist <= radiusMeters) {
                    insideCount++
                    val px = cx + ((dE / radiusMeters) * radiusPx).toFloat()
                    val py = cy - ((dN / radiusMeters) * radiusPx).toFloat()
                    if (i == lastIdx) {
                        canvas.drawCircle(px, py, latestRadius, latestPointFillPaint)
                        canvas.drawCircle(px, py, latestRadius, latestPointStrokePaint)
                    } else {
                        canvas.drawCircle(px, py, pointRadius, historyPointPaint)
                    }
                }
            }

            canvas.restoreToCount(saveCount)
        }

        // Yttre cirkelram
        canvas.drawCircle(cx, cy, radiusPx, outerCirclePaint)

        // Centrumkryss (senaste medelvärdet)
        val crossHalf = 5f * density
        canvas.drawLine(cx - crossHalf, cy, cx + crossHalf, cy, centerCrossPaint)
        canvas.drawLine(cx, cy - crossHalf, cx, cy + crossHalf, centerCrossPaint)

        // Radietext uppe till vänster och punkträknare nere till vänster
        canvas.drawText("r = ${formatRadius(radiusMeters)}", 6f * density, 14f * density, labelPaint)
        if (points.isNotEmpty()) {
            canvas.drawText(
                "Inom r: $insideCount/${points.size}",
                6f * density,
                height - 6f * density,
                labelPaint
            )
        }
    }

    companion object {
        private const val MAX_STORED_POINTS = 5000

        fun formatRadius(meters: Double): String {
            return if (meters < 1.0) {
                String.format(Locale.US, "%.0f cm", meters * 100.0)
            } else {
                String.format(Locale.US, "%.0f m", meters)
            }
        }

        /**
         * Beräknar normaliserad position (xNorm, yNorm) i [-1, 1] relativt senaste medelvärdet
         * och cirkelradien r. Returnerar null om punkten ligger utanför cirkeln (avstånd > r).
         */
        fun normalizedOffsetInsideCircle(
            point: PlottedPoint,
            meanNorthing: Double,
            meanEasting: Double,
            radiusMeters: Double
        ): Pair<Double, Double>? {
            if (radiusMeters <= 0.0) return null
            val dE = point.easting - meanEasting
            val dN = point.northing - meanNorthing
            if (hypot(dE, dN) > radiusMeters) return null
            return Pair(dE / radiusMeters, dN / radiusMeters)
        }

        fun countPointsInside(
            points: List<PlottedPoint>,
            meanNorthing: Double,
            meanEasting: Double,
            radiusMeters: Double
        ): Int {
            return points.count { pt ->
                hypot(pt.easting - meanEasting, pt.northing - meanNorthing) <= radiusMeters
            }
        }
    }
}
