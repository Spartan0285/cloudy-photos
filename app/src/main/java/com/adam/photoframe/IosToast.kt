package com.adam.photoframe

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

/**
 * iOS-style transient banner that replaces the stock Android [android.widget.Toast]: a rounded,
 * frosted pill that fades up near the bottom, holds briefly, then fades away. Non-interactive and
 * silent, themed light/dark. Call with any context that wraps an Activity.
 */
object IosToast {

    fun show(context: Context, message: String) {
        val activity = generateSequence(context) { (it as? ContextWrapper)?.baseContext }
            .filterIsInstance<Activity>().firstOrNull() ?: return
        val root = activity.findViewById<FrameLayout>(android.R.id.content) ?: return

        val d = activity.resources.displayMetrics.density
        fun dp(v: Float) = v * d
        val light = Prefs(activity).lightMode
        val tf = ResourcesCompat.getFont(activity, R.font.sf_pro_text_medium)
            ?: ResourcesCompat.getFont(activity, R.font.sf_pro_text_regular) ?: Typeface.DEFAULT

        val pill = TextView(activity).apply {
            text = message
            typeface = tf
            setTextColor(if (light) 0xFF1C1C1E.toInt() else Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(20f).toInt(), dp(12f).toInt(), dp(20f).toInt(), dp(12f).toInt())
            background = GradientDrawable().apply {
                cornerRadius = dp(22f)
                setColor(if (light) 0xF2FFFFFF.toInt() else 0xF21C1C1E.toInt())
                if (light) setStroke(dp(1f).toInt(), 0x14000000)
            }
            elevation = dp(10f)
            isClickable = false
            isFocusable = false
            isSoundEffectsEnabled = false
            alpha = 0f
        }
        val lp = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            bottomMargin = dp(64f).toInt(); leftMargin = dp(24f).toInt(); rightMargin = dp(24f).toInt()
        }
        root.addView(pill, lp)
        pill.translationY = dp(12f)
        pill.animate().alpha(1f).translationY(0f).setDuration(200L).start()
        pill.postDelayed({
            pill.animate().alpha(0f).translationY(dp(8f)).setDuration(220L)
                .withEndAction { try { root.removeView(pill) } catch (_: Exception) {} }.start()
        }, 1900L)
    }
}
