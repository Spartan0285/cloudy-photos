package com.adam.photoframe

import android.graphics.*
import android.graphics.drawable.Drawable
import android.view.View
import androidx.annotation.RequiresApi

/** Small screen-aligned backdrops shared by the toolbar, tabs, controls and open card. */
internal class FrameGlass(private val root: View) {
    private val layers = mutableListOf<Panel>()
    private var old: Bitmap? = null
    private var current: Bitmap? = null
    private var fraction = 1f
    private var sliding = false
    companion object {
        // A material of its own, independent of the poster, video and blurred margins.
        val neutral by lazy {
            Bitmap.createBitmap(2, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(0xff202024.toInt()) }
        }
    }

    private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xff252528.toInt() }

    // Only an interrupted swipe needs a snapshot. Normal playback never clears,
    // repaints or uploads a shared mutable bitmap between animation frames.
    private fun snapshot(prior: Bitmap, next: Bitmap): Bitmap {
        val w = maxOf(prior.width, next.width)
        val h = maxOf(prior.height, next.height)
        val image = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(image)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        val dst = RectF(0f, 0f, w.toFloat(), h.toFloat())
        if (sliding) dst.offset(-(w * fraction).toInt().toFloat(), 0f)
        canvas.drawBitmap(prior, null, dst, paint)
        if (sliding) dst.offset(w.toFloat(), 0f) else paint.alpha = (fraction * 255 + .5f).toInt()
        canvas.drawBitmap(next, null, dst, paint)
        return image
    }

    fun attach(view: View, radius: Float = 0f) {
        layers.removeAll { it.view === view }
        val layer = Panel(view, radius)
        layers.add(layer)
        view.background = layer
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layer.invalidateSelf() }
    }

    fun detach(view: View) { layers.removeAll { it.view === view } }

    fun begin(next: Bitmap?, slide: Boolean = false) {
        val prior = old
        val active = current
        old = if (prior != null && active != null && fraction < 1f && next != null)
            snapshot(prior, active) else active
        if (old === next) old = null
        fraction = 0f
        current = next
        sliding = slide
    }

    fun progress(value: Float) {
        fraction = value
        if (value >= 1f) old = null
        layers.forEach { it.invalidateSelf() }
    }

    private inner class Panel(val view: View, val radius: Float) : Drawable() {
        private val location = IntArray(2)
        private val matrix = Matrix()
        private var incoming = Surface()
        private var outgoing = Surface()

        private inner class Surface {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            var source: Bitmap? = null
            var texture: BitmapShader? = null
            var effect: Shader? = null
            var disabled = false
        }

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0 || h <= 0) return
            val r = if (radius > 0) radius else minOf(w, h) / 2
            // Always draw the same pill/card, even if a sample is unavailable.
            canvas.drawRoundRect(0f, 0f, w, h, r, r, base)
            if (root.width == 0 || root.height == 0) return
            val next = this@FrameGlass.current ?: return
            val prior = old
            view.getLocationInWindow(location)
            if (prior != null && incoming.source === prior) {
                val swap = incoming
                incoming = outgoing
                outgoing = swap
            }
            // The outgoing surface remains fully painted until the incoming
            // surface covers it. No opacity dip, including on the last frame.
            if (prior != null) {
                val dx = if (sliding) -root.width * fraction else 0f
                outgoing.render(canvas, prior, w, h, r, dx, 255)
                if (sliding) {
                    val edge = root.width + dx
                    canvas.save()
                    canvas.clipRect(edge - location[0], 0f, w, h)
                    incoming.render(canvas, next, w, h, r, edge, 255)
                    canvas.restore()
                    return
                }
            }
            val alpha = if (prior == null) 255 else (fraction * 255 + .5f).toInt()
            if (alpha > 0) incoming.render(canvas, next, w, h, r, 0f, alpha)
        }

        private fun Surface.render(canvas: Canvas, image: Bitmap, w: Float, h: Float, r: Float, dx: Float, opacity: Int) {
            if (source !== image) {
                source = image
                texture = BitmapShader(image, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            }
            matrix.setScale(root.width.toFloat() / image.width, root.height.toFloat() / image.height)
            matrix.postTranslate(dx - location[0], -location[1].toFloat())
            texture!!.setLocalMatrix(matrix)
            paint.alpha = opacity
            if (Glass.supported && canvas.isHardwareAccelerated && !disabled) {
                try {
                    drawGlass(canvas, w, h, r)
                    return
                } catch (e: RuntimeException) {
                    disabled = true
                    android.util.Log.w("FrameGlass", "Using bitmap fallback", e)
                }
            }
            paint.shader = texture
            if (paint.colorFilter == null) paint.colorFilter =
                LightingColorFilter(0xffaaaaaa.toInt(), 0xff101012.toInt())
            canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)
        }

        @RequiresApi(33)
        private fun Surface.drawGlass(canvas: Canvas, w: Float, h: Float, r: Float) {
            val sh = (effect as? RuntimeShader) ?: RuntimeShader(Glass.SRC).also {
                effect = it
                it.setFloatUniform("iRefract", 18f)
                it.setFloatUniform("iTint", .30f)
                it.setFloatUniform("iLight", .13f)
                it.setFloatUniform("iOpacity", 1f)
            }
            sh.setFloatUniform("iSize", w, h)
            sh.setFloatUniform("iRadius", r)
            sh.setInputShader("content", texture!!)
            paint.shader = sh
            canvas.drawRect(0f, 0f, w, h, paint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
