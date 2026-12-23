package com.adam.photoframe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * iOS-style activity spinner: 8 rounded spokes around a center. Nothing physically rotates — each
 * spoke's OPACITY cycles, so the bright head appears to sweep around the ring (bright spoke fading to
 * dim behind it). Self-animates via postInvalidateOnAnimation while attached.
 */
class SpinnerView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null)
    : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        strokeCap = Paint.Cap.ROUND
    }
    private val count = 8
    private val periodMs = 850L          // time for the bright head to make one full lap
    private var startNanos = 0L

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        startNanos = System.nanoTime()
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val r = min(width, height) / 2f
        if (r <= 0f) return
        val outer = r * 0.95f
        val inner = r * 0.48f
        paint.strokeWidth = r * 0.17f

        val t = ((System.nanoTime() - startNanos) / 1_000_000f % periodMs) / periodMs  // 0..1
        for (i in 0 until count) {
            // frac = 0 at the bright head, growing toward the dim tail as we go back around the ring.
            val frac = (((i.toFloat() / count) - t) % 1f + 1f) % 1f
            paint.alpha = (255 * (0.18f + 0.82f * (1f - frac))).toInt()
            val ang = Math.toRadians((i * 360.0 / count) - 90.0)  // spoke 0 at the top (12 o'clock)
            val ca = cos(ang).toFloat(); val sa = sin(ang).toFloat()
            canvas.drawLine(cx + ca * inner, cy + sa * inner, cx + ca * outer, cy + sa * outer, paint)
        }
        // Only keep the frame loop alive while actually shown, so a backgrounded window (another
        // screen on top) doesn't spin at 60fps forever on this low-power frame.
        if (isShown) postInvalidateOnAnimation()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        if (isShown) postInvalidateOnAnimation()   // resume when the window comes back
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        if (isShown) postInvalidateOnAnimation()
    }
}
