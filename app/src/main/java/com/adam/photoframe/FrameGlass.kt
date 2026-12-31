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

    fun attach(view: View, radius: Float = 0f) {
        layers.removeAll { it.view === view }
        val layer = Panel(view, radius)
        layers.add(layer)
        view.background = layer
        view.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> layer.invalidateSelf() }
    }

    fun detach(view: View) { layers.removeAll { it.view === view } }

    fun begin(next: Bitmap?, slide: Boolean = false) {
        old = current
        current = next
        sliding = slide
    }

    fun progress(value: Float) {
        fraction = value
        if (value >= 1f) old = null
        layers.forEach { it.invalidateSelf() }
    }

    private inner class Panel(val view: View, val radius: Float) : Drawable() {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val location = IntArray(2)
        private val matrix = Matrix()
        private var source: Bitmap? = null
        private var previous: Bitmap? = null
        private var front: BitmapShader? = null
        private var back: BitmapShader? = null
        private var effect: Shader? = null
        private var disabled = false

        private fun texture(bitmap: Bitmap) = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)

        override fun draw(canvas: Canvas) {
            val w = bounds.width().toFloat()
            val h = bounds.height().toFloat()
            if (w <= 0 || h <= 0) return
            val r = if (radius > 0) radius else minOf(w, h) / 2
            val image = this@FrameGlass.current
            if (image == null || root.width == 0 || root.height == 0) {
                paint.shader = null
                paint.color = 0x99202024.toInt()
                canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)
                return
            }
            if (source !== image) { source = image; front = texture(image) }
            if (previous !== old) { previous = old; back = old?.let { texture(it) } }
            view.getLocationInWindow(location)
            fun position(shader: BitmapShader, bitmap: Bitmap) {
                matrix.setScale(root.width.toFloat() / bitmap.width, root.height.toFloat() / bitmap.height)
                matrix.postTranslate(-location[0].toFloat(), -location[1].toFloat())
                shader.setLocalMatrix(matrix)
            }
            position(front!!, image)
            previous?.let { position(back!!, it) }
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
            back?.let {
                paint.shader = it
                canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)
            }
            paint.shader = front
            paint.alpha = if (back == null) 255 else (fraction * 255).toInt()
            canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)
            paint.shader = null
            paint.color = 0x660b0c12
            canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)
        }

        @RequiresApi(33)
        private fun drawGlass(canvas: Canvas, w: Float, h: Float, r: Float) {
            val sh = (effect as? RuntimeShader) ?: RuntimeShader(program).also {
                effect = it
                it.setFloatUniform("iRefract", 18f)
                it.setFloatUniform("iTint", .30f)
                it.setFloatUniform("iLight", .13f)
                it.setFloatUniform("iOpacity", .9f)
            }
            sh.setFloatUniform("iSize", w, h)
            sh.setFloatUniform("iRadius", r)
            sh.setFloatUniform("blendFraction", if (back == null) 1f else fraction)
            sh.setFloatUniform("slideWidth", if (sliding && back != null) root.width.toFloat() else 0f)
            sh.setFloatUniform("leftEdge", location[0].toFloat())
            sh.setInputShader("content", front!!)
            sh.setInputShader("prior", back ?: front!!)
            paint.shader = sh
            canvas.drawRect(0f, 0f, w, h, paint)
        }

        override fun setAlpha(alpha: Int) {}
        override fun setColorFilter(colorFilter: ColorFilter?) {}
        @Deprecated("Deprecated in Android") override fun getOpacity() = PixelFormat.TRANSLUCENT
    }

    private companion object {
        val program = """
            uniform shader prior;
            uniform float blendFraction;
            uniform float slideWidth;
            uniform float leftEdge;
            uniform shader content;
            half4 backdrop(float2 p) {
                if (slideWidth > 0.0) {
                    float edge = slideWidth * (1.0 - blendFraction);
                    if (leftEdge + p.x < edge) return prior.eval(p + float2(slideWidth - edge, 0.0));
                    return content.eval(p - float2(edge, 0.0));
                }
                return mix(prior.eval(p), content.eval(p), blendFraction);
            }
        """ + Glass.SRC.replace("uniform shader content;", "").replace("content.eval(", "backdrop(")
    }
}
