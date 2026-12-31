package com.adam.photoframe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.min

/**
 * iOS Control-Center-style vertical brightness slider: a frosted capsule whose lower portion fills
 * near-white to the current level, with a warm sun glyph near the bottom. Drag up to brighten, down
 * to dim. Reports changes via [onLevel] (done=false while dragging, true on release).
 */
class BrightnessSlider @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    /** 0..1. Clamped to a readable floor so the frame never goes fully black. */
    var level: Float = 1f
        set(v) { field = Brightness.clamp(v); invalidate() }

    /** Called as the user drags (done=false) and on release (done=true). */
    var onLevel: ((Float, Boolean) -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFBF3E6.toInt() } // warm white
    private val sunPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF2B01E.toInt() }  // amber
    private val rayPaint = Paint(sunPaint).apply { strokeCap = Paint.Cap.ROUND }  // sun rays (hoisted out of onDraw)
    private val clip = Path()
    private val rect = RectF()

    init {
        isFocusable = true
        contentDescription = "Brightness"
        foreground = GlassEdgeDrawable(d, -1f, 1f)
    }

    override fun onInitializeAccessibilityNodeInfo(info: android.view.accessibility.AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.className = android.widget.SeekBar::class.java.name
        info.rangeInfo = android.view.accessibility.AccessibilityNodeInfo.RangeInfo.obtain(1, Brightness.clamp(0f), 1f, level)
        info.addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
        info.addAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
    }

    override fun performAccessibilityAction(action: Int, args: android.os.Bundle?): Boolean {
        level += when (action) {
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_FORWARD -> .05f
            android.view.accessibility.AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD -> -.05f
            else -> return super.performAccessibilityAction(action, args)
        }
        onLevel?.invoke(level, true)
        return true
    }

    override fun onMeasure(widthSpec: Int, heightSpec: Int) {
        val w = resolveSize((60 * d).toInt(), widthSpec)
        val h = resolveSize((200 * d).toInt(), heightSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val r = w / 2f
        rect.set(0f, 0f, w, h)
        clip.reset(); clip.addRoundRect(rect, r, r, Path.Direction.CW)
        canvas.save(); canvas.clipPath(clip)

        // The empty track is left transparent so the liquid-glass layer behind shows through; only
        // the warm fill (bottom → level) and the sun are drawn here.
        val fillTop = h * (1f - level)
        canvas.drawRect(0f, fillTop, w, h, fillPaint)             // fill from bottom up to level

        // Sun glyph near the bottom (kept small — it's a label, not the control).
        val cx = w / 2f
        val cy = h - w * 0.72f
        val core = w * 0.12f
        val gap = w * 0.22f
        val rayLen = w * 0.10f
        canvas.drawCircle(cx, cy, core, sunPaint)
        rayPaint.strokeWidth = w * 0.045f
        for (i in 0 until 8) {
            val a = Math.toRadians((i * 45).toDouble())
            val sx = cx + (gap * Math.cos(a)).toFloat(); val sy = cy + (gap * Math.sin(a)).toFloat()
            val ex = cx + ((gap + rayLen) * Math.cos(a)).toFloat(); val ey = cy + ((gap + rayLen) * Math.sin(a)).toFloat()
            canvas.drawLine(sx, sy, ex, ey, rayPaint)
        }
        canvas.restore()
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.action) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                level = 1f - (e.y / height.toFloat()).coerceIn(0f, 1f)
                onLevel?.invoke(level, false)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                onLevel?.invoke(level, true)
                return true
            }
        }
        return super.onTouchEvent(e)
    }
}
