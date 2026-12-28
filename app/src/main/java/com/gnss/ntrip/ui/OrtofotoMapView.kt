package com.gnss.ntrip.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.gnss.ntrip.R
import com.gnss.ntrip.geotorget.OrtofotoTile
import java.util.Locale
import kotlin.math.min

/**
 * Visar ett ortofoto från Lantmäteriets Geotorget direkt i SWEREF 99 TM (EPSG:3006)
 * och plottar senaste medelvärdet (Easting, Northing) med exakt linjär projektion.
 */
class OrtofotoMapView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var tile: OrtofotoTile? = null
    private var markerNorthing: Double? = null
    private var markerEasting: Double? = null
    private var overlayMessage: String = "Ange inloggning till Geotorget under Inställningar"

    private val density = resources.displayMetrics.density
    private val srcRect = Rect()
    private val dstRect = RectF()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xFFE9EFF5.toInt()
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * density
        color = ContextCompat.getColor(context, R.color.divider)
    }

    private val bitmapPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    private val markerHaloPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        color = 0xFFFFFFFF.toInt()
    }

    private val markerRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = ContextCompat.getColor(context, R.color.danger)
    }

    private val markerDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.danger)
    }

    private val badgeBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xB8122230.toInt()
    }

    private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 11f * density
        textAlign = Paint.Align.LEFT
    }

    private val northTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        textSize = 12f * density
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val scaleBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f * density
        color = 0xFFFFFFFF.toInt()
    }

    private val messagePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = ContextCompat.getColor(context, R.color.text_secondary)
        textSize = 13f * density
        textAlign = Paint.Align.CENTER
    }

    fun setTile(newTile: OrtofotoTile?) {
        tile = newTile
        if (newTile != null) {
            overlayMessage = ""
        }
        invalidate()
    }

    fun setMeanPosition(northing: Double?, easting: Double?) {
        markerNorthing = northing
        markerEasting = easting
        invalidate()
    }

    fun setStatusMessage(message: String) {
        overlayMessage = message
        invalidate()
    }

    fun clearMarker() {
        markerNorthing = null
        markerEasting = null
        invalidate()
    }

    fun currentTile(): OrtofotoTile? = tile

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredSize = (260f * density).toInt()
        val w = resolveSize(desiredSize, widthMeasureSpec)
        val h = resolveSize(min(w, (280f * density).toInt()), heightMeasureSpec)
        setMeasuredDimension(w, h.coerceAtLeast((200f * density).toInt()))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, bgPaint)

        val current = tile
        if (current != null && !current.bitmap.isRecycled) {
            // Rita kvadratisk bild centrerad och beskuren utan förvrängning i SWEREF 99 TM
            val side = min(w, h)
            val left = (w - side) / 2f
            val top = (h - side) / 2f
            dstRect.set(left, top, left + side, top + side)
            srcRect.set(0, 0, current.bitmap.width, current.bitmap.height)
            canvas.drawBitmap(current.bitmap, srcRect, dstRect, bitmapPaint)

            // Plotta senaste medelvärdet på exakt pixelposition i SWEREF 99 TM
            val mN = markerNorthing
            val mE = markerEasting
            var liveOffsetText: String? = null
            if (mN != null && mE != null) {
                val centerE = (current.minEasting + current.maxEasting) * 0.5
                val centerN = (current.minNorthing + current.maxNorthing) * 0.5
                val distFromCenter = kotlin.math.hypot(mE - centerE, mN - centerN)

                val pt = sweref99TmToPixel(
                    northing = mN,
                    easting = mE,
                    minEasting = current.minEasting,
                    minNorthing = current.minNorthing,
                    maxEasting = current.maxEasting,
                    maxNorthing = current.maxNorthing,
                    rectLeft = left,
                    rectTop = top,
                    rectSize = side
                )
                if (pt != null) {
                    drawTargetMarker(canvas, pt.first, pt.second)
                    if (distFromCenter >= 0.05) {
                        liveOffsetText = String.format(Locale.US, "Δ %.2f m", distFromCenter)
                    }
                } else {
                    // Punkten ligger utanför aktuell bildruta – visa markering vid kanten i rätt riktning
                    val clamped = sweref99TmToClampedPixel(
                        northing = mN,
                        easting = mE,
                        minEasting = current.minEasting,
                        minNorthing = current.minNorthing,
                        maxEasting = current.maxEasting,
                        maxNorthing = current.maxNorthing,
                        rectLeft = left,
                        rectTop = top,
                        rectSize = side,
                        insetPx = 10f * density
                    )
                    if (clamped != null) {
                        drawTargetMarker(canvas, clamped.first, clamped.second)
                    }
                    liveOffsetText = String.format(Locale.US, "Utanför (%.0f m)", distFromCenter)
                }
            }

            // Nordpil uppe till höger
            val nBox = 26f * density
            canvas.drawRoundRect(
                w - nBox - 8f * density,
                8f * density,
                w - 8f * density,
                8f * density + nBox,
                6f * density,
                6f * density,
                badgeBgPaint
            )
            canvas.drawText(
                "N",
                w - 8f * density - nBox / 2f,
                8f * density + nBox * 0.68f,
                northTextPaint
            )

            // Skalstock nere till vänster
            val spanMeters = current.maxEasting - current.minEasting
            drawScaleBar(canvas, left + 10f * density, top + side - 12f * density, side, spanMeters)

            // Live-avvikelse från bildcentrum nere till höger när medelvärdet flyttat sig
            if (liveOffsetText != null && overlayMessage.isBlank()) {
                val twOff = badgeTextPaint.measureText(liveOffsetText)
                val boxRight = w - 8f * density
                val boxLeft = boxRight - twOff - 14f * density
                canvas.drawRoundRect(
                    boxLeft,
                    h - 28f * density,
                    boxRight,
                    h - 8f * density,
                    6f * density,
                    6f * density,
                    badgeBgPaint
                )
                canvas.drawText(liveOffsetText, boxLeft + 7f * density, h - 14f * density, badgeTextPaint)
            }

            // CRS-etikett uppe till vänster (inkl. flygår och upplösning från STAC)
            val metaPart = if (current.layer.isNotBlank()) " • ${current.layer}" else ""
            val crsLabel = "SWEREF 99 TM$metaPart • ${String.format(Locale.US, "%.0f×%.0f m", spanMeters, spanMeters)}"
            val tw = badgeTextPaint.measureText(crsLabel)
            canvas.drawRoundRect(
                8f * density,
                8f * density,
                8f * density + tw + 14f * density,
                28f * density,
                6f * density,
                6f * density,
                badgeBgPaint
            )
            canvas.drawText(crsLabel, 15f * density, 22f * density, badgeTextPaint)
        } else {
            drawCenteredMultilineMessage(canvas, overlayMessage.ifBlank { "Väntar på ortofoto…" }, w, h)
        }

        // Om ett statusmeddelande (t.ex. Laddar / fel) finns ovanpå befintlig bild
        if (current != null && overlayMessage.isNotBlank()) {
            val tw = badgeTextPaint.measureText(overlayMessage).coerceAtMost(w - 28f * density)
            canvas.drawRoundRect(
                8f * density,
                h - 32f * density,
                8f * density + tw + 14f * density,
                h - 8f * density,
                6f * density,
                6f * density,
                badgeBgPaint
            )
            canvas.drawText(overlayMessage, 15f * density, h - 16f * density, badgeTextPaint)
        }

        canvas.drawRect(0f, 0f, w, h, borderPaint)
    }

    private fun drawTargetMarker(canvas: Canvas, x: Float, y: Float) {
        val r = 9f * density
        val arm = 14f * density

        // Vit kontur för maximal synlighet mot mörk skog och ljus asfalt
        canvas.drawLine(x - arm, y, x - r * 0.45f, y, markerHaloPaint)
        canvas.drawLine(x + r * 0.45f, y, x + arm, y, markerHaloPaint)
        canvas.drawLine(x, y - arm, x, y - r * 0.45f, markerHaloPaint)
        canvas.drawLine(x, y + r * 0.45f, x, y + arm, markerHaloPaint)
        canvas.drawCircle(x, y, r, markerHaloPaint)

        // Rött riktkors och centrumprick
        canvas.drawLine(x - arm, y, x - r * 0.45f, y, markerRingPaint)
        canvas.drawLine(x + r * 0.45f, y, x + arm, y, markerRingPaint)
        canvas.drawLine(x, y - arm, x, y - r * 0.45f, markerRingPaint)
        canvas.drawLine(x, y + r * 0.45f, x, y + arm, markerRingPaint)
        canvas.drawCircle(x, y, r, markerRingPaint)
        canvas.drawCircle(x, y, 2.8f * density, markerDotPaint)
    }

    private fun drawScaleBar(canvas: Canvas, x: Float, y: Float, rectSizePx: Float, spanMeters: Double) {
        if (spanMeters <= 0.0 || rectSizePx <= 0f) return
        val barMeters = chooseNiceScaleMeters(spanMeters * 0.28)
        val barPx = ((barMeters / spanMeters) * rectSizePx).toFloat().coerceIn(24f * density, rectSizePx * 0.45f)
        val label = if (barMeters >= 1000.0) {
            String.format(Locale.US, "%.1f km", barMeters / 1000.0)
        } else {
            String.format(Locale.US, "%.0f m", barMeters)
        }
        val boxW = maxOf(barPx, badgeTextPaint.measureText(label)) + 14f * density
        canvas.drawRoundRect(
            x - 4f * density,
            y - 22f * density,
            x - 4f * density + boxW,
            y + 6f * density,
            6f * density,
            6f * density,
            badgeBgPaint
        )
        canvas.drawText(label, x + 2f * density, y - 9f * density, badgeTextPaint)
        canvas.drawLine(x + 2f * density, y, x + 2f * density + barPx, y, scaleBarPaint)
    }

    private fun drawCenteredMultilineMessage(canvas: Canvas, msg: String, w: Float, h: Float) {
        val maxCharsPerLine = 34
        val words = msg.split(' ')
        val lines = mutableListOf<String>()
        val sb = StringBuilder()
        for (word in words) {
            if (sb.length + word.length + 1 > maxCharsPerLine && sb.isNotEmpty()) {
                lines.add(sb.toString())
                sb.setLength(0)
            }
            if (sb.isNotEmpty()) sb.append(' ')
            sb.append(word)
        }
        if (sb.isNotEmpty()) lines.add(sb.toString())

        val lineHeight = 18f * density
        var y = h / 2f - ((lines.size - 1) * lineHeight) / 2f
        for (line in lines) {
            canvas.drawText(line, w / 2f, y, messagePaint)
            y += lineHeight
        }
    }

    companion object {
        /**
         * Mappar en SWEREF 99 TM-koordinat (northing, easting) linjärt till pixelkoordinat
         * inom den visade ortofotorutan. Returnerar null om punkten ligger utanför bildens BBOX.
         */
        fun sweref99TmToPixel(
            northing: Double,
            easting: Double,
            minEasting: Double,
            minNorthing: Double,
            maxEasting: Double,
            maxNorthing: Double,
            rectLeft: Float,
            rectTop: Float,
            rectSize: Float
        ): Pair<Float, Float>? {
            val spanE = maxEasting - minEasting
            val spanN = maxNorthing - minNorthing
            if (spanE <= 0.0 || spanN <= 0.0) return null
            if (easting < minEasting || easting > maxEasting || northing < minNorthing || northing > maxNorthing) {
                return null
            }
            val fx = (easting - minEasting) / spanE
            val fy = (maxNorthing - northing) / spanN
            val px = rectLeft + (fx * rectSize).toFloat()
            val py = rectTop + (fy * rectSize).toFloat()
            return Pair(px, py)
        }

        /**
         * Mappar en SWEREF 99 TM-koordinat utanför bildens BBOX till närmaste kantpunkt
         * i riktning från bildens centrum, så att markören alltid syns tills ny bild laddats.
         */
        fun sweref99TmToClampedPixel(
            northing: Double,
            easting: Double,
            minEasting: Double,
            minNorthing: Double,
            maxEasting: Double,
            maxNorthing: Double,
            rectLeft: Float,
            rectTop: Float,
            rectSize: Float,
            insetPx: Float
        ): Pair<Float, Float>? {
            val spanE = maxEasting - minEasting
            val spanN = maxNorthing - minNorthing
            if (spanE <= 0.0 || spanN <= 0.0) return null
            val fx = (easting - minEasting) / spanE
            val fy = (maxNorthing - northing) / spanN
            val rawX = rectLeft + (fx * rectSize).toFloat()
            val rawY = rectTop + (fy * rectSize).toFloat()
            val clampedX = rawX.coerceIn(rectLeft + insetPx, rectLeft + rectSize - insetPx)
            val clampedY = rawY.coerceIn(rectTop + insetPx, rectTop + rectSize - insetPx)
            return Pair(clampedX, clampedY)
        }

        private fun chooseNiceScaleMeters(target: Double): Double {
            val nice = doubleArrayOf(1.0, 2.0, 5.0, 10.0, 20.0, 25.0, 50.0, 100.0, 200.0, 500.0, 1000.0)
            return nice.minByOrNull { kotlin.math.abs(it - target) } ?: 50.0
        }
    }
}
