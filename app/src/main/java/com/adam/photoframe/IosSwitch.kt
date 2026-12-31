package com.adam.photoframe

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.ceil

/**
 * Pixel-exact iOS (Settings) toggle switch.
 *
 * Track: 68 x 30 fully-rounded pill (radius = half height). ON = solid green #34C759,
 * OFF = [offColor] (dark #39393D by default; set to #E9E9EA for light mode).
 * Knob: a white ROUNDED-RECTANGLE capsule 40 x 26 (wider than tall, ~1.5:1, radius = half
 * its height so the ends are round), 2 margin all round, with a soft drop shadow, animating
 * between the OFF (left) and ON (right) positions. NB: the knob is a horizontal capsule, NOT a
 * circle — matches Adam's mockup (a round knob is wrong).
 *
 * Drawn entirely by hand so nothing gets squished the way SwitchCompat scales its thumb to the
 * track height. Exposes [isChecked] (get/set) and [setOnCheckedChangeListener] so it is a drop-in
 * for the SwitchCompat it replaces.
 */
class IosSwitch(context: Context) : View(context) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val trackW = dp(68f)
    private val trackH = dp(30f)
    private val margin = dp(2f)
    private val thumbW = dp(40f)                           // capsule, wider than tall
    private val thumbH = dp(26f)
    private val thumbRadius = thumbH / 2f                  // round ends (half height)
    private val pad = dp(3f)                               // room for the knob's drop shadow

    private val onColor = 0xFF34C759.toInt()
    /** OFF-state track colour. #39393D (dark) by default; set #E9E9EA for light mode. */
    var offColor: Int = 0xFF39393D.toInt()
        set(value) { field = value; invalidate() }

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        setShadowLayer(dp(2.5f), 0f, dp(1.5f), 0x33000000)
    }

    /** 0f = fully OFF (knob left), 1f = fully ON (knob right). Drives the animation. */
    private var pos = 0f
    private var animator: ValueAnimator? = null
    private var listener: ((View, Boolean) -> Unit)? = null

    var isChecked: Boolean = false
        set(value) {
            if (field == value) return
            field = value
            if (isAttachedToWindow) animateTo(value) else { pos = if (value) 1f else 0f; invalidate() }
            listener?.invoke(this, value)
        }

    fun setOnCheckedChangeListener(l: (View, Boolean) -> Unit) { listener = l }

    init {
        // Software layer so the knob's shadow renders.
        setLayerType(LAYER_TYPE_SOFTWARE, null)
        isClickable = true
        isFocusable = true
        isSoundEffectsEnabled = false
        setOnClickListener { isChecked = !isChecked }
    }

    private fun animateTo(target: Boolean) {
        animator?.cancel()
        val end = if (target) 1f else 0f
        animator = ValueAnimator.ofFloat(pos, end).apply {
            duration = 200
            interpolator = DecelerateInterpolator()
            addUpdateListener { pos = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        animator?.cancel()   // don't let a running toggle animator retain this view after detach
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.Switch::class.java.name
        info.isCheckable = true
        info.isChecked = isChecked
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(ceil(trackW + 2f * pad).toInt(), ceil(trackH + 2f * pad).toInt())
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).toInt()
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        return Color.argb(a, r, g, b)
    }

    override fun onDraw(canvas: Canvas) {
        val left = pad
        val top = pad
        val radius = trackH / 2f
        trackPaint.color = blend(offColor, onColor, pos)
        canvas.drawRoundRect(left, top, left + trackW, top + trackH, radius, radius, trackPaint)

        // Horizontal capsule knob (wider than tall), sliding between the ends.
        val travel = trackW - 2f * margin - thumbW
        val tx = left + margin + pos * travel
        val ty = top + (trackH - thumbH) / 2f
        canvas.drawRoundRect(tx, ty, tx + thumbW, ty + thumbH, thumbRadius, thumbRadius, thumbPaint)
    }
}
