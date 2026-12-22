package com.adam.photoframe

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.view.View

/**
 * iOS-style glass edge highlight: a thin rounded-rect stroke that glows brightest along the top and
 * bottom edges (and wraps the corners) and fades to almost nothing on the sides. Overlaid on a card
 * and clipped to its rounded outline.
 */
class GlassEdgeView(context: Context, private val radius: Float) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = resources.displayMetrics.density * 1.6f
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (h <= 0) return
        paint.shader = LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(0x8CFFFFFF.toInt(), 0x0FFFFFFF, 0x0AFFFFFF, 0x59FFFFFF),
            floatArrayOf(0f, 0.22f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun onDraw(canvas: Canvas) {
        val inset = paint.strokeWidth / 2f
        canvas.drawRoundRect(inset, inset, width - inset, height - inset, radius, radius, paint)
    }
}
