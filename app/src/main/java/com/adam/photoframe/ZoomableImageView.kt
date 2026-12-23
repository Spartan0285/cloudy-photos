package com.adam.photoframe

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen photo view with pinch-to-zoom, drag-to-pan and double-tap-to-zoom.
 *
 * Lives inside a ViewPager2 page: while zoomed out (scale == fit) it lets the pager swipe between
 * photos; once zoomed in it keeps the gesture for panning (requestDisallowInterceptTouchEvent), and
 * hands the swipe back to the pager only when a pan reaches the horizontal edge.
 */
class ZoomableImageView(context: Context) : AppCompatImageView(context) {

    private val m = Matrix()
    private val base = Matrix()          // fit-center matrix (our "zoomed out" state)
    private val vals = FloatArray(9)
    private var minScale = 1f            // relative to base (1 = fit)
    private val maxScale = 4f
    private var ready = false

    /** Insets (px) that keep the resting photo clear of the top toolbar and the bottom filmstrip:
     *  the fit-centre baseline fits into the band between them, while zoom/pan still use the whole
     *  view (so a zoomed photo fills the screen). */
    var insetTop = 0f
    var insetBottom = 0f

    /** Fired when the photo crosses between fit (zoomed out) and zoomed in, so the viewer can drop to
     *  a black background and fade its chrome away (and restore the theme on the way back). */
    var onZoomChanged: ((zoomed: Boolean) -> Unit)? = null
    private var wasZoomed = false
    private fun reportZoom() {
        val z = relativeScale() > 1.001f
        if (z != wasZoomed) { wasZoomed = z; onZoomChanged?.invoke(z) }
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            var factor = d.scaleFactor
            val cur = relativeScale()
            if (cur * factor < minScale) factor = minScale / cur
            if (cur * factor > maxScale) factor = maxScale / cur
            m.postScale(factor, factor, d.focusX, d.focusY)
            clamp(); imageMatrix = m
            reportZoom()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (relativeScale() <= 1.001f) return false
            m.postTranslate(-dx, -dy); clamp(); imageMatrix = m
            return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (relativeScale() > 1.001f) animateScaleTo(1f, e.x, e.y)
            else animateScaleTo(2.5f, e.x, e.y)
            return true
        }
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean { performClick(); return true }
    })

    init { scaleType = ScaleType.MATRIX }

    override fun setImageDrawable(drawable: android.graphics.drawable.Drawable?) {
        super.setImageDrawable(drawable)
        ready = false
        post { setupBase() }
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh); setupBase()
    }

    /** Fit the image centred in the view; this is the "zoomed out" baseline. */
    private fun setupBase() {
        val d = drawable ?: return
        val vw = width.toFloat(); val vh = height.toFloat()
        val dw = d.intrinsicWidth.toFloat(); val dh = d.intrinsicHeight.toFloat()
        if (vw <= 0 || vh <= 0 || dw <= 0 || dh <= 0) return
        val availH = (vh - insetTop - insetBottom).coerceAtLeast(1f)
        val scale = min(vw / dw, availH / dh)
        base.reset()
        base.postScale(scale, scale)
        base.postTranslate((vw - dw * scale) / 2f, insetTop + (availH - dh * scale) / 2f)
        m.set(base); imageMatrix = m
        ready = true
    }

    private fun matrixScale(): Float { m.getValues(vals); return vals[Matrix.MSCALE_X] }
    private fun baseScale(): Float { base.getValues(vals); return vals[Matrix.MSCALE_X] }
    private fun relativeScale(): Float { val b = baseScale(); return if (b == 0f) 1f else matrixScale() / b }

    /** Keep the image covering the view when zoomed, and centred when it's smaller than the view. */
    private fun clamp() {
        val d = drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        m.mapRect(r)
        var dx = 0f; var dy = 0f
        val vw = width.toFloat(); val vh = height.toFloat()
        if (r.width() <= vw) dx = (vw - r.width()) / 2f - r.left
        else { if (r.left > 0) dx = -r.left; if (r.right < vw) dx = vw - r.right }
        if (r.height() <= vh) dy = (vh - r.height()) / 2f - r.top
        else { if (r.top > 0) dy = -r.top; if (r.bottom < vh) dy = vh - r.bottom }
        m.postTranslate(dx, dy)
    }

    private var zoomAnim: android.animation.ValueAnimator? = null

    private fun animateScaleTo(relTarget: Float, px: Float, py: Float) {
        zoomAnim?.cancel()   // don't stack animators (which overshoot maxScale) or animate a rebound page
        val start = relativeScale()
        val anim = android.animation.ValueAnimator.ofFloat(start, relTarget)
        anim.duration = 240
        anim.interpolator = android.view.animation.DecelerateInterpolator()
        var prev = start
        anim.addUpdateListener {
            val v = it.animatedValue as Float
            val f = v / prev; prev = v
            m.postScale(f, f, px, py); clamp(); imageMatrix = m
            reportZoom()
        }
        zoomAnim = anim
        anim.start()
    }

    override fun onDetachedFromWindow() { zoomAnim?.cancel(); zoomAnim = null; super.onDetachedFromWindow() }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        // While zoomed (or pinching) keep the gesture so the pager doesn't swipe pages mid-pan.
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN ->
                parent?.requestDisallowInterceptTouchEvent(relativeScale() > 1.001f)
            MotionEvent.ACTION_MOVE ->
                if (relativeScale() > 1.001f || scaleDetector.isInProgress)
                    parent?.requestDisallowInterceptTouchEvent(true)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                if (relativeScale() <= 1.001f) parent?.requestDisallowInterceptTouchEvent(false)
        }
        return true
    }

    /** Reset to fit when the page is (re)bound to a new photo. */
    fun resetZoom() { zoomAnim?.cancel(); if (ready) { m.set(base); imageMatrix = m }; reportZoom() }
}
