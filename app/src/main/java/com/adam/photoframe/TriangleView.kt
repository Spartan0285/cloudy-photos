package com.adam.photoframe

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.CornerPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/**
 * A small solid triangle with slightly rounded corners, for the inning indicator (▲ top / ▼ bottom).
 * Sized slightly taller than wide and set to the digit height, matching the iPhone MLB widget.
 */
class TriangleView(context: Context, private val up: Boolean) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        pathEffect = CornerPathEffect(resources.displayMetrics.density * 1.6f)   // rounded corners
    }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val p = resources.displayMetrics.density * 1.0f   // inset so rounded corners aren't clipped
        path.reset()
        if (up) {
            path.moveTo(w / 2f, p); path.lineTo(w - p, h - p); path.lineTo(p, h - p)
        } else {
            path.moveTo(w / 2f, h - p); path.lineTo(w - p, p); path.lineTo(p, p)
        }
        path.close()
        canvas.drawPath(path, paint)
    }
}
