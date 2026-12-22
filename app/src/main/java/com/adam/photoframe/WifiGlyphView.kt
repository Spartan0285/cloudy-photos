package com.adam.photoframe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.view.View

/**
 * A network's Wi-Fi glyph for a picker row, matched to the iOS Control-Center icon: a rounded base
 * wedge plus two arcs (three tiers, drawn full-strength like iOS's list), and — for a secured
 * network — a small solid padlock at the lower-right. Honours padding; set state with [setState].
 */
class WifiGlyphView(context: Context) : View(context) {

    private var secured = false

    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val clear = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR); strokeCap = Paint.Cap.ROUND
    }

    fun setState(secured: Boolean) {
        if (secured != this.secured) { this.secured = secured; invalidate() }
    }

    override fun onDraw(canvas: Canvas) {
        val h = (height - paddingTop - paddingBottom).toFloat()
        if (h <= 0f) return
        val fanCx = paddingLeft + h * 0.52f
        val baseY = paddingTop + h * 0.80f
        // Isolate in a layer so the lock's moat can CLEAR through the fan to transparency.
        val sc = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)
        drawFan(canvas, fanCx, baseY, h, 2)
        if (secured) {
            val lockCx = fanCx + h * 0.42f
            drawLock(canvas, lockCx, baseY, h, clear, h * 0.055f)   // transparent moat
            drawLock(canvas, lockCx, baseY, h, white, 0f)           // solid white padlock
        }
        canvas.restoreToCount(sc)
    }

    /** The iOS fan: a rounded base wedge, then [bars] arcs above it (full = 2). */
    private fun drawFan(canvas: Canvas, cx: Float, baseY: Float, h: Float, bars: Int) {
        white.style = Paint.Style.STROKE
        white.strokeWidth = h * 0.11f
        val radii = floatArrayOf(h * 0.33f, h * 0.57f)
        for (i in 0 until 2) {
            if (i >= bars) continue
            val r = radii[i]
            canvas.drawArc(RectF(cx - r, baseY - r, cx + r, baseY + r), 230f, 80f, false, white)
        }
        // Base: a small filled fan-segment sharing the arcs' focal point (the real SF-symbol shape),
        // round-joined so its tip and shoulders are soft rather than a sharp triangle.
        white.style = Paint.Style.FILL_AND_STROKE
        white.strokeWidth = h * 0.05f
        val rb = h * 0.13f
        val rect = RectF(cx - rb, baseY - rb, cx + rb, baseY + rb)
        val path = Path().apply { moveTo(cx, baseY); arcTo(rect, 230f, 80f); close() }
        canvas.drawPath(path, white)
    }

    /** Padlock overlapping the fan's lower-right. Drawn twice: once with the CLEAR paint and a small
     *  [grow] to punch a thin transparent moat through the bars, then solid white at grow=0. */
    private fun drawLock(canvas: Canvas, x: Float, baseY: Float, h: Float, paint: Paint, grow: Float) {
        val bodyW = h * 0.42f; val bodyH = h * 0.34f
        val bodyBottom = baseY + h * 0.12f; val bodyTop = bodyBottom - bodyH
        val sr = bodyW * 0.28f
        // body
        paint.style = Paint.Style.FILL
        canvas.drawRoundRect(
            RectF(x - bodyW / 2f - grow, bodyTop - grow, x + bodyW / 2f + grow, bodyBottom + grow),
            h * 0.09f + grow, h * 0.09f + grow, paint)
        // shackle arch resting on the body
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = bodyW * 0.22f + grow * 2f
        canvas.drawArc(RectF(x - sr - grow, bodyTop - sr - grow, x + sr + grow, bodyTop + sr + grow),
            180f, 180f, false, paint)
    }
}
