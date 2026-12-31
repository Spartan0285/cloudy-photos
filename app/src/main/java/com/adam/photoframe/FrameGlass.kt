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
    private var mixed: Bitmap? = null
    private var buffer: Canvas? = null
    private var dirty = true
    private val blend = Paint(Paint.FILTER_BITMAP_FLAG)
    private val dst = RectF()
    private val base = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99202024.toInt() }

    // Composite once per visible animation tick, shared by all panels. Keep a single
    // texture input throughout so the GPU never switches programs mid-transition.
    private fun backdrop(): Bitmap? {
        val next = current ?: return null
        // Keep the same bitmap and shader bound across both endpoints as well
        // as intermediate frames. Never swap textures on the final tick.
        val prior = old
        if (!dirty) return mixed
        val w = root.width.coerceAtLeast(1)
        val h = root.height.coerceAtLeast(1)
        val scale = 144f / maxOf(w, h)
        val bw = (w * scale).toInt().coerceAtLeast(2)
        val bh = (h * scale).toInt().coerceAtLeast(2)
        if (mixed?.width != bw || mixed?.height != bh) {
            mixed = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
            buffer = Canvas(mixed!!)
        }
        val canvas = buffer!!
        canvas.drawColor(Color.BLACK)
        dst.set(0f, 0f, bw.toFloat(), bh.toFloat())
        blend.alpha = 255
        if (prior != null) {
            if (sliding) dst.offset(-(bw * fraction).toInt().toFloat(), 0f)
            canvas.drawBitmap(prior, null, dst, blend)
            if (sliding) dst.offset(bw.toFloat(), 0f) else blend.alpha = (fraction * 255 + .5f).toInt()
        }
        canvas.drawBitmap(next, null, dst, blend)
        dirty = false
        return mixed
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
        // A second swipe can interrupt an unfinished blend.
        old = if (old != null && fraction < 1f && next != null) {
            backdrop()?.let { if (it === mixed) it.copy(Bitmap.Config.ARGB_8888, false) else it }
        } else current
        dirty = true
        current = next
        sliding = slide
    }

    fun progress(value: Float) {
        fraction = value
        dirty = true
        if (value >= 1f) old = null
        layers.forEach { it.invalidateSelf() }
    }

    private inner class Panel(val view: View, val radius: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val location = IntArray(2)
        private val matrix = Matrix()
        private var source: Bitmap? = null
        private var front: BitmapShader? = null
        private var effect: Shader? = null
        private var disabled = false

        private fun texture(bitmap: Bitmap) = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0 || h <= 0) return
            val r = if (radius > 0) radius else minOf(w, h) / 2
            // Always draw the same pill/card, even if a sample is unavailable.
            canvas.drawRoundRect(0f, 0f, w, h, r, r, base)
            if (root.width == 0 || root.height == 0) return
            val image = backdrop() ?: return
            if (source !== image) { source = image; front = texture(image) }
            view.getLocationInWindow(location)
            matrix.setScale(root.width.toFloat() / image.width, root.height.toFloat() / image.height)
            matrix.postTranslate(-location[0].toFloat(), -location[1].toFloat())
            front!!.setLocalMatrix(matrix)
            paint.color = Color.WHITE
            if (Glass.supported && canvas.isHardwareAccelerated && !disabled) {
                try {
                    drawGlass(canvas, w, h, r)
                    return
                } catch (e: RuntimeException) {
                    disabled = true
                    android.util.Log.w("FrameGlass", "Using bitmap fallback", e)
                }
            }
            // Earlier Android versions still sample the same photo region.
            paint.shader = front
            canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)
            paint.shader = null
            paint.color = 0x660b0c12
            canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)
        }

        @RequiresApi(33)
        private fun drawGlass(canvas: Canvas, w: Float, h: Float, r: Float) {
            val sh = (effect as? RuntimeShader) ?: RuntimeShader(Glass.SRC).also {
                effect = it
                it.setFloatUniform("iRefract", 18f)
                it.setFloatUniform("iTint", .30f)
                it.setFloatUniform("iLight", .13f)
                it.setFloatUniform("iOpacity", .9f)
            }
            sh.setFloatUniform("iSize", w, h)
            sh.setFloatUniform("iRadius", r)
            sh.setInputShader("content", front!!)
            paint.shader = sh
            canvas.drawRect(0f, 0f, w, h, paint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }
}
