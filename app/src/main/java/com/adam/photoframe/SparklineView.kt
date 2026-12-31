package com.adam.photoframe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View

/** A lightweight intraday sparkline: a smooth line with a soft gradient fill underneath. */
class SparklineView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null)
    : View(context, attrs) {

    private var points: List<Float> = emptyList()
    private var lineColor = 0xFF0091FF.toInt()

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 4f; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val path = Path(); private val fillPath = Path()

    fun setData(values: List<Float>, color: Int) {
        points = values; lineColor = color; line.color = color
        updateGradient()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        updateGradient()
    }

    private fun updateGradient() {
        if (height <= 0) return
        fill.shader = LinearGradient(0f, 0f, 0f, height.toFloat(),
            (lineColor and 0x00FFFFFF) or 0x40000000, Color.TRANSPARENT, Shader.TileMode.CLAMP)
    }

    override fun onDraw(canvas: Canvas) {
        val pts = points
        if (pts.size < 2 || width == 0 || height == 0) return
        val min = pts.min(); val max = pts.max()
        val range = (max - min).takeIf { it > 0f } ?: 1f
        val pad = line.strokeWidth
        val w = width - pad * 2; val h = height - pad * 2
        fun x(i: Int) = pad + w * i / (pts.size - 1)
        fun y(v: Float) = pad + h * (1f - (v - min) / range)

        path.reset(); fillPath.reset()
        path.moveTo(x(0), y(pts[0])); fillPath.moveTo(x(0), height.toFloat())
        fillPath.lineTo(x(0), y(pts[0]))
        for (i in 1 until pts.size) {
            // Smooth with midpoint quadratics so the line reads like the iOS chart, not jagged.
            val px = x(i - 1); val py = y(pts[i - 1]); val cx = x(i); val cy = y(pts[i])
            val mx = (px + cx) / 2f; val my = (py + cy) / 2f
            path.quadTo(px, py, mx, my)
            fillPath.quadTo(px, py, mx, my)
        }
        path.lineTo(x(pts.size - 1), y(pts.last()))
        fillPath.lineTo(x(pts.size - 1), y(pts.last()))
        fillPath.lineTo(x(pts.size - 1), height.toFloat()); fillPath.close()

        canvas.drawPath(fillPath, fill)
        canvas.drawPath(path, line)
    }
}
