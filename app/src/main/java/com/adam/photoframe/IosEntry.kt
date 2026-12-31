package com.adam.photoframe

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.*
import androidx.core.content.res.ResourcesCompat
import androidx.core.widget.doAfterTextChanged

/** A compact editor with an attached keyboard. Android never needs to resize the window. */
internal object IosEntry {
    fun dialog(ctx: Context) = object : Dialog(ctx, android.R.style.Theme_Translucent_NoTitleBar) {
        override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
            if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN) (ctx as? Activity)?.onUserInteraction()
            return super.dispatchTouchEvent(ev)
        }
    }.apply {
        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM or WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
            setDimAmount(.45f)
            setGravity(Gravity.BOTTOM)
            addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
            @Suppress("DEPRECATION")
            decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        }
    }

    fun show(ctx: Context, title: String, value: String, hint: String, action: String,
             light: Boolean = false, multiline: Boolean = false, password: Boolean = false,
             digits: Int = 0, message: String = "", cancel: () -> Unit = {},
             save: (String) -> Unit): Dialog {
        val dialog = dialog(ctx)
        fun dp(n: Int) = (n * ctx.resources.displayMetrics.density).toInt()
        val semi = ResourcesCompat.getFont(ctx, R.font.sf_pro_text_semibold)
        val field = EditText(ctx).apply {
            inputType = when {
                digits > 0 -> InputType.TYPE_CLASS_NUMBER
                password -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                multiline -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                else -> InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
            if (digits > 0) {
                filters = arrayOf(InputFilter.LengthFilter(digits))
                gravity = Gravity.CENTER
                letterSpacing = .25f
            }
            includeFontPadding = false
            maxLines = if (multiline) 3 else 1
            setHorizontallyScrolling(!multiline)
            setText(value)
            setSelection(value.length)
            this.hint = hint
            setTextColor(Theme.label(light))
            setHintTextColor(Theme.subtle(light))
            textSize = if (digits > 0) 22f else 18f
            typeface = ResourcesCompat.getFont(ctx, R.font.sf_pro_text_regular)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(if (light) 0x0f000000 else 0x24ffffff)
            }
        }
        fun submit() {
            if (!dialog.isShowing || (digits > 0 && field.length() != digits)) return
            dialog.dismiss()
            save(field.text.toString())
        }
        val nav = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        nav.addView(TextView(ctx).apply {
            includeFontPadding = false
            text = "×"; textSize = 28f; gravity = Gravity.CENTER
            contentDescription = "Cancel"; background = Glass.circle(light)
            setTextColor(Theme.label(light))
            setOnClickListener { dialog.cancel() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        nav.addView(TextView(ctx).apply {
            text = title; textSize = 18f; typeface = semi; gravity = Gravity.CENTER
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(Theme.label(light))
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val check = ImageView(ctx).apply {
            setImageResource(R.drawable.ic_check)
            setColorFilter(Color.WHITE)
            contentDescription = action
            setPadding(dp(13), dp(13), dp(13), dp(13))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Theme.accent) }
            setOnClickListener { submit() }
        }
        if (digits > 0) {
            check.alpha = .4f
            field.doAfterTextChanged { check.alpha = if (field.length() == digits) 1f else .4f }
        }
        nav.addView(check, LinearLayout.LayoutParams(dp(48), dp(48)))
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = Glass.cardBg(dp(24).toFloat(), light)
            setPadding(dp(14), dp(12), dp(14), dp(16))
            addView(nav, LinearLayout.LayoutParams(-1, -2))
            if (message.isNotEmpty()) addView(TextView(ctx).apply {
                text = message; textSize = 15f; gravity = Gravity.CENTER
                setTextColor(Theme.subtle(light))
            })
            addView(field, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        val keyboard = IosKeyboardView(ctx, field, action, light, digits > 0, multiline) { submit() }
        val stack = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(card, LinearLayout.LayoutParams(if (digits > 0) dp(392) else -1, -2).apply {
                setMargins(dp(12), dp(10), dp(12), dp(10))
            })
            addView(keyboard, LinearLayout.LayoutParams(if (digits > 0) dp(400) else -1, -2))
            silenceTapSounds()
        }
        dialog.setContentView(stack)
        dialog.window?.setLayout(-1, -2)
        dialog.setOnCancelListener { cancel() }
        dialog.setOnShowListener { field.requestFocus() }
        dialog.show()
        return dialog
    }
}
