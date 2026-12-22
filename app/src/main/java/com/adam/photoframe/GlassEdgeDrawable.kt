package com.adam.photoframe

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * The same iOS-style glass edge glow used on the widget cards (intense top & bottom, faint sides,
 * wrapping the corners), packaged as a Drawable so it can be set as the `foreground` of any chrome
 * view — toolbars, buttons, tab bars, tab groups.
 *
 * @param radiusPx corner radius; pass a negative value for a pill (radius = height / 2).
 * @param alphaMul multiplies every stop's opacity (e.g. 0.5f for the chrome, 1f for the cards).
 */
class GlassEdgeDrawable(density: Float, private val radiusPx: Float, private val alphaMul: Float) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = density * 1.4f
    }

    private fun scaled(base: Int): Int {
        val a = (((base ushr 24) and 0xFF) * alphaMul).toInt().coerceIn(0, 255)
        return (a shl 24) or (base and 0xFFFFFF)
    }

    override fun onBoundsChange(b: Rect) {
        if (b.height() <= 0) return
        paint.shader = LinearGradient(
            0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
            intArrayOf(scaled(0x8CFFFFFF.toInt()), scaled(0x0FFFFFFF), scaled(0x0AFFFFFF), scaled(0x59FFFFFF)),
            floatArrayOf(0f, 0.22f, 0.78f, 1f),
            Shader.TileMode.CLAMP
        )
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val inset = paint.strokeWidth / 2f
        val r = if (radiusPx < 0f) b.height() / 2f - inset else radiusPx
        canvas.drawRoundRect(b.left + inset, b.top + inset, b.right - inset, b.bottom - inset, r, r, paint)
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(colorFilter: ColorFilter?) {}
    @Deprecated("deprecated in API 29") override fun getOpacity() = PixelFormat.TRANSLUCENT
}
