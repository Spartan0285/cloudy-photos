package com.adam.photoframe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import androidx.core.content.res.ResourcesCompat
import java.util.Calendar
import java.util.TimeZone
import kotlin.math.min

/**
 * iOS-style analog clock face for the World Clock widget. White face by day, dark by night (based on
 * the city's own local hour), slim hour/minute hands, an orange sweeping second hand, and tick marks.
 * Re-renders every second while visible.
 */
class AnalogClockView(context: Context) : View(context) {

    private var tz: TimeZone = TimeZone.getDefault()
    private val cal = Calendar.getInstance()
    private var label = ""     // city abbreviation, below the 12
    private var offset = ""    // e.g. "-1" / "+5", above the 6

    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val handPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val secPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFF8D28.toInt(); strokeCap = Paint.Cap.ROUND   // iOS orange
    }
    private val hubPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = ResourcesCompat.getFont(context, R.font.sf_pro_display_medium)
    }

    private val ticker = object : Runnable {
        override fun run() { invalidate(); postDelayed(this, 1000) }
    }

    fun setZone(id: String) {
        tz = try { TimeZone.getTimeZone(id) } catch (_: Exception) { TimeZone.getDefault() }
        invalidate()
    }

    /** City abbreviation drawn below the 12; timezone offset (e.g. "-1") drawn above the 6. */
    fun setFace(abbrev: String, offsetLabel: String) { label = abbrev; offset = offsetLabel; invalidate() }

    private val fm = Paint.FontMetrics()
    private val sine = FloatArray(60) { Math.sin(Math.toRadians(it * 6.0)).toFloat() }
    private val cosine = FloatArray(60) { Math.cos(Math.toRadians(it * 6.0)).toFloat() }
    private val numbers = Array(12) { (it + 1).toString() }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        removeCallbacks(ticker)
        if (isVisible) post(ticker)
    }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); removeCallbacks(ticker) }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f - 2f

        cal.timeZone = tz
        cal.timeInMillis = System.currentTimeMillis()
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val day = hour in 7..18

        val faceCol = if (day) Color.WHITE else 0xFF1C1C1E.toInt()
        val handCol = if (day) 0xFF0A0A0A.toInt() else Color.WHITE
        // Hour dashes at full strength (white / black-in-light-mode); minute ticks at 50% of that.
        val hourTickCol = handCol
        val minuteTickCol = (handCol and 0x00FFFFFF) or 0x80000000.toInt()

        facePaint.color = faceCol
        canvas.drawCircle(cx, cy, r, facePaint)

        // Tick marks: 60 ticks, all the same short length + width, drawn as rounded pills.
        // Hour ticks are full color, minute ticks 50% — the only difference between them.
        tickPaint.strokeCap = Paint.Cap.ROUND
        for (i in 0 until 60) {
            val isHour = i % 5 == 0
            tickPaint.color = if (isHour) hourTickCol else minuteTickCol
            val len = r * 0.062f                               // every tick the same length
            val wdt = r * 0.020f                               // thinner, same width
            val sin = sine[i]; val cos = cosine[i]
            val outer = r * 0.94f
            val x0 = cx + sin * (outer - len); val y0 = cy - cos * (outer - len)
            val x1 = cx + sin * outer; val y1 = cy - cos * outer
            tickPaint.strokeWidth = wdt
            canvas.drawLine(x0, y0, x1, y1, tickPaint)
        }

        // Hour numerals 1–12, inside the ticks.
        numPaint.color = handCol
        numPaint.textSize = r * 0.175f
        numPaint.getFontMetrics(fm)
        val numR = r * 0.70f
        for (n in 1..12) {
            val tick = n * 5 % 60
            val nx = cx + sine[tick] * numR
            val ny = cy - cosine[tick] * numR - (fm.ascent + fm.descent) / 2f
            canvas.drawText(numbers[n - 1], nx, ny, numPaint)
        }

        // City abbreviation below the 12, timezone offset above the 6 — same size as the hour numerals.
        numPaint.color = 0xFF8E8E93.toInt()
        val mid = -(fm.ascent + fm.descent) / 2f
        if (label.isNotEmpty()) canvas.drawText(label, cx, cy - r * 0.40f + mid, numPaint)
        if (offset.isNotEmpty()) canvas.drawText(offset, cx, cy + r * 0.40f + mid, numPaint)

        val h = cal.get(Calendar.HOUR)
        val m = cal.get(Calendar.MINUTE)
        val s = cal.get(Calendar.SECOND)

        handPaint.color = handCol
        // Hands have no tails — they start at the center.
        // Hour hand — pill body, thin neck at the hub
        drawPillHand(canvas, cx, cy, (h + m / 60f) / 12f * 360f, r * 0.50f, r * 0.058f, r * 0.026f, handPaint, back = 0f)
        // Minute hand — longer, almost to the marker ring (~10% short of the outer edge)
        drawPillHand(canvas, cx, cy, (m + s / 60f) / 60f * 360f, r * 0.84f, r * 0.048f, r * 0.022f, handPaint, back = 0f)
        // Second hand — thin, out to the outer edge of the minute markers
        secPaint.strokeWidth = r * 0.016f
        drawHand(canvas, cx, cy, s / 60f * 360f, r * 0.93f, r * 0.016f, secPaint, back = 0f)

        // Center hub: thicker hand-colored disc, smaller seconds-colored disc on top
        hubPaint.color = handCol
        canvas.drawCircle(cx, cy, r * 0.052f, hubPaint)
        hubPaint.color = secPaint.color
        canvas.drawCircle(cx, cy, r * 0.026f, hubPaint)
    }

    /** A hand drawn as a rounded pill body that tapers to a thinner neck near the hub. */
    private fun drawPillHand(c: Canvas, cx: Float, cy: Float, deg: Float, len: Float,
                             pillW: Float, neckW: Float, p: Paint, back: Float) {
        val ang = Math.toRadians(deg.toDouble())
        val sin = Math.sin(ang).toFloat(); val cos = Math.cos(ang).toFloat()
        val pillStart = len * 0.30f                 // pill body begins out from the hub
        val tailX = cx - sin * back; val tailY = cy + cos * back
        val neckX = cx + sin * pillStart; val neckY = cy - cos * pillStart
        val tipX = cx + sin * len; val tipY = cy - cos * len
        p.strokeCap = Paint.Cap.ROUND
        // thin neck through the center
        p.strokeWidth = neckW; c.drawLine(tailX, tailY, neckX, neckY, p)
        // pill body out to the tip
        p.strokeWidth = pillW; c.drawLine(neckX, neckY, tipX, tipY, p)
    }

    private fun drawHand(c: Canvas, cx: Float, cy: Float, deg: Float, len: Float, w: Float, p: Paint, back: Float) {
        val ang = Math.toRadians(deg.toDouble())
        val sin = Math.sin(ang).toFloat(); val cos = Math.cos(ang).toFloat()
        p.strokeWidth = w
        val tipX = cx + sin * len; val tipY = cy - cos * len
        val tailX = cx - sin * back; val tailY = cy + cos * back
        c.drawLine(tailX, tailY, tipX, tipY, p)
    }
}
