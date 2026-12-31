package com.adam.photoframe

import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView

internal fun LinearLayout.segments(labels: List<String>, initial: Int, light: Boolean, select: (Int) -> Unit) {
    val d = resources.displayMetrics.density
    orientation = LinearLayout.HORIZONTAL
    background = GradientDrawable().apply {
        cornerRadius = 24 * d
        setColor(if (light) 0x10000000 else 0x20ffffff)
    }
    val inset = (3 * d).toInt()
    setPadding(inset, inset, inset, inset)
    fun choose(index: Int) {
        for (i in labels.indices) {
            val child = getChildAt(i)
            child.isSelected = index == i
            child.background = if (index == i) Glass.cardBg(22 * d, light, 1) else null
            child.elevation = if (index == i) 2 * d else 0f
        }
        select(index)
    }
    labels.forEachIndexed { i, label ->
        addView(TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 16f
            setTextColor(Theme.label(light))
            setOnClickListener { choose(i) }
        }, LinearLayout.LayoutParams(0, -1, 1f))
    }
    choose(initial)
}
