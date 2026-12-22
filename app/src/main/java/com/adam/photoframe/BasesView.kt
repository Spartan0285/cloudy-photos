package com.adam.photoframe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * The baseball base-occupancy indicator from the iPhone MLB widget: three small FLATTENED (isometric)
 * diamonds — 2nd at the top, 3rd at the left, 1st at the right — filled solid white when a runner is
 * on that base, dim white when empty.
 */
class BasesView(context: Context) : View(context) {

    private var first = false
    private var second = false
    private var third = false
    private val on = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val off = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF }
    private val path = Path()

    fun setState(first: Boolean, second: Boolean, third: Boolean) {
        this.first = first; this.second = second; this.third = third; invalidate()
    }

    private fun diamond(c: Canvas, cx: Float, cy: Float, hw: Float, hh: Float, lit: Boolean) {
        path.reset()
        path.moveTo(cx, cy - hh)
        path.lineTo(cx + hw, cy)
        path.lineTo(cx, cy + hh)
        path.lineTo(cx - hw, cy)
        path.close()
        c.drawPath(path, if (lit) on else off)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val cx = w / 2f
        // Flattened base diamonds (wider than tall), spaced tightly so the three read as one larger
        // diamond with the bottom (home) corner missing.
        val hw = w * 0.16f
        val hh = h * 0.22f
        val spreadX = hw * 1.35f
        val spreadY = hh * 1.55f
        val cy = h * 0.5f + spreadY * 0.4f
        diamond(canvas, cx, cy - spreadY, hw, hh, second)          // 2nd (top)
        diamond(canvas, cx + spreadX, cy, hw, hh, first)           // 1st (right)
        diamond(canvas, cx - spreadX, cy, hw, hh, third)           // 3rd (left)
    }
}
