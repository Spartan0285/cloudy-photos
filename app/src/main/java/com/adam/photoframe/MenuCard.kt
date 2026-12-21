package com.adam.photoframe

import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat

/**
 * The frame's own dark rounded dropdown (same look as the slideshow's duration/transition menus),
 * reusable from any screen so we never fall back to a stock Android dialog/menu. Drops from [anchor].
 */
object MenuCard {
    fun show(anchor: View, labels: List<String>, selected: Int = -1, widthDp: Int = 240, onPick: (Int) -> Unit) {
        val ctx = anchor.context
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val semi = try { ResourcesCompat.getFont(ctx, R.font.sf_pro_text_semibold) } catch (_: Exception) { null }

        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(context, R.drawable.menu_card)
            val p = dp(6); setPadding(p, p, p, p)
            elevation = dp(14).toFloat()
        }
        val pw = PopupWindow(card, dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            elevation = dp(14).toFloat()
            isOutsideTouchable = true
        }
        labels.forEachIndexed { i, label ->
            val row = TextView(ctx).apply {
                text = label
                setTextColor(Color.WHITE)
                semi?.let { typeface = it }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(13), dp(14), dp(13))
                background = ContextCompat.getDrawable(context, R.drawable.menu_row)
                isSoundEffectsEnabled = false
                if (i == selected) {
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_check, 0)
                    compoundDrawablePadding = dp(10)
                }
                setOnClickListener { onPick(i); pw.dismiss() }
            }
            card.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        // Guard against BadTokenException if the activity is mid-finish.
        try { pw.showAsDropDown(anchor, 0, dp(8), Gravity.END) } catch (_: Exception) {}
    }
}
