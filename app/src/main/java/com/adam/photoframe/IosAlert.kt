package com.adam.photoframe

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.Window
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

/**
 * A single reusable iOS 26/27-style "liquid glass" confirmation alert: a centred, very-rounded,
 * frosted modal card over a dimmed backdrop, with two side-by-side actions divided by hairlines.
 *
 * Dark mode uses the app's synthesized glass ([Glass.glow]); light mode renders a light frosted
 * card locally (Glass.glow is dark-only). Themed via [Theme] + the caller's [light] flag.
 */
object IosAlert {

    /**
     * Convenience confirm: loads SF Pro + the light/dark flag itself, so a caller can replace a stock
     * AlertDialog with a single line. Cancel dismisses; [onConfirm] runs on the action button. The
     * action is iOS red when [destructive], otherwise the standard blue.
     */
    fun confirm(
        context: Context,
        title: String,
        message: String,
        confirmLabel: String,
        destructive: Boolean = true,
        onConfirm: () -> Unit,
    ) {
        val semi = ResourcesCompat.getFont(context, R.font.sf_pro_text_semibold) ?: Typeface.DEFAULT
        val reg = ResourcesCompat.getFont(context, R.font.sf_pro_text_regular) ?: Typeface.DEFAULT
        val light = Prefs(context).lightMode
        val red = if (light) 0xFFFF3B30.toInt() else 0xFFFF453A.toInt()
        val blue = if (light) 0xFF0088FF.toInt() else 0xFF0091FF.toInt()
        show(context, light, semi, reg, semi, title, message, confirmLabel,
            destructiveColor = if (destructive) red else blue, onConfirm = onConfirm)
    }

    /**
     * Shows the alert. [onConfirm] runs when the destructive action is tapped (after the dismiss
     * animation); Cancel simply dismisses. Both typefaces come from the caller (SF Pro).
     */
    fun show(
        context: Context,
        light: Boolean,
        tfTitle: Typeface,
        tfBody: Typeface,
        tfButton: Typeface,
        title: String,
        message: String,
        destructiveLabel: String,
        destructiveColor: Int,
        onConfirm: () -> Unit
    ) {
        val d = context.resources.displayMetrics.density
        fun dp(v: Float) = (v * d)
        fun dpi(v: Float) = dp(v).toInt()
        val hairPx = dp(0.5f).coerceAtLeast(1f).toInt()
        val radius = dp(28f)

        val labelColor = Theme.label(light)
        val subtleColor = Theme.subtle(light)
        val blue = if (light) 0xFF0088FF.toInt() else 0xFF0091FF.toInt()
        val separator = if (light) 0x26000000 else 0x33FFFFFF

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        // ---- Card ----
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = if (light) lightCard(radius) else Glass.glow(radius)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, radius)
                }
            }
            clipToOutline = true
        }

        // ---- Title + message block ----
        val textBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(18f), dpi(20f), dpi(18f), dpi(17f))
        }
        textBlock.addView(TextView(context).apply {
            text = title
            typeface = tfTitle
            setTextColor(labelColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            gravity = Gravity.CENTER
        })
        if (message.isNotEmpty()) {
            textBlock.addView(TextView(context).apply {
                text = message
                typeface = tfBody
                setTextColor(subtleColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                gravity = Gravity.CENTER
                setLineSpacing(dp(1.5f), 1f)
                val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                lp.topMargin = dpi(3f)
                layoutParams = lp
            })
        }
        card.addView(textBlock, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // ---- Horizontal hairline above the button row ----
        card.addView(View(context).apply {
            setBackgroundColor(separator)
        }, LinearLayout.LayoutParams(MATCH_PARENT, hairPx))

        // ---- Button row: [ Cancel ] | [ Destructive ] ----
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }

        val animateOutThen: (() -> Unit) -> Unit = { after ->
            card.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f)
                .setDuration(140L)
                .withEndAction { try { dialog.dismiss() } catch (_: Exception) {} ; after() }
                .start()
        }

        fun actionButton(label: String, color: Int, emphasized: Boolean, bottomLeft: Boolean, onTap: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                typeface = if (emphasized) tfButton else tfBody
                setTextColor(color)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                gravity = Gravity.CENTER
                background = pressedBg(radius, bottomLeft, light)
                setOnClickListener { animateOutThen(onTap) }
            }

        val cancelBtn = actionButton("Cancel", blue, emphasized = true, bottomLeft = true) {}
        val destructiveBtn = actionButton(destructiveLabel, destructiveColor, emphasized = false, bottomLeft = false, onConfirm)

        val btnLp = LinearLayout.LayoutParams(0, dpi(44f), 1f)
        row.addView(cancelBtn, btnLp)
        row.addView(View(context).apply { setBackgroundColor(separator) },
            LinearLayout.LayoutParams(hairPx, MATCH_PARENT))
        row.addView(destructiveBtn, LinearLayout.LayoutParams(0, dpi(44f), 1f))
        card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // ---- Centre the card ----
        val container = FrameLayout(context)
        val cardLp = FrameLayout.LayoutParams(dpi(270f), WRAP_CONTENT, Gravity.CENTER)
        container.addView(card, cardLp)
        container.silenceTapSounds()   // no system click tone on the card's buttons

        dialog.setContentView(container)
        dialog.setCanceledOnTouchOutside(false)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(MATCH_PARENT, MATCH_PARENT)
            setDimAmount(0.45f)
        }

        // ---- Present animation (scale + fade) ----
        card.alpha = 0f
        card.scaleX = 1.12f
        card.scaleY = 1.12f
        dialog.setOnShowListener {
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).start()
        }
        dialog.show()
    }

    /**
     * Single-button informational card (e.g. a comments list). The body scrolls if it's long and the
     * one full-width action ([closeLabel]) just dismisses. Loads SF Pro + the light flag itself.
     */
    fun showMessage(
        context: Context,
        title: String,
        message: String,
        closeLabel: String = "Close",
    ) {
        val semi = ResourcesCompat.getFont(context, R.font.sf_pro_text_semibold) ?: Typeface.DEFAULT
        val reg = ResourcesCompat.getFont(context, R.font.sf_pro_text_regular) ?: Typeface.DEFAULT
        val light = Prefs(context).lightMode
        val d = context.resources.displayMetrics.density
        fun dp(v: Float) = v * d
        fun dpi(v: Float) = dp(v).toInt()
        val hairPx = dp(0.5f).coerceAtLeast(1f).toInt()
        val radius = dp(28f)
        val labelColor = Theme.label(light)
        val subtleColor = Theme.subtle(light)
        val blue = if (light) 0xFF0088FF.toInt() else 0xFF0091FF.toInt()
        val separator = if (light) 0x26000000 else 0x33FFFFFF

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = if (light) lightCard(radius) else Glass.glow(radius)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) { outline.setRoundRect(0, 0, view.width, view.height, radius) }
            }
            clipToOutline = true
        }

        val textBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(18f), dpi(20f), dpi(18f), dpi(16f))
        }
        textBlock.addView(TextView(context).apply {
            text = title; typeface = semi; setTextColor(labelColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); gravity = Gravity.CENTER
        })
        val body = TextView(context).apply {
            text = message; typeface = reg; setTextColor(subtleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f); gravity = Gravity.START
            setLineSpacing(dp(2f), 1f)
        }
        val scroll = android.widget.ScrollView(context).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body)
        }
        textBlock.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(10f) })
        card.addView(textBlock, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        card.addView(View(context).apply { setBackgroundColor(separator) },
            LinearLayout.LayoutParams(MATCH_PARENT, hairPx))

        val closeBtn = TextView(context).apply {
            text = closeLabel; typeface = semi; setTextColor(blue)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); gravity = Gravity.CENTER
            background = pressedBg(radius, true, light)
        }
        card.addView(closeBtn, LinearLayout.LayoutParams(MATCH_PARENT, dpi(44f)))

        closeBtn.setOnClickListener {
            card.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(140L)
                .withEndAction { try { dialog.dismiss() } catch (_: Exception) {} }.start()
        }

        val container = FrameLayout(context)
        container.addView(card, FrameLayout.LayoutParams(dpi(280f), WRAP_CONTENT, Gravity.CENTER))
        container.silenceTapSounds()
        dialog.setContentView(container)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(MATCH_PARENT, MATCH_PARENT)
            setDimAmount(0.45f)
        }

        val maxH = (context.resources.displayMetrics.heightPixels * 0.55f).toInt()
        card.alpha = 0f; card.scaleX = 1.12f; card.scaleY = 1.12f
        dialog.setOnShowListener {
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).start()
            // Cap the scroll area so a long comment list doesn't push the card off-screen.
            if (maxH > 0 && scroll.height > maxH) {
                scroll.layoutParams = scroll.layoutParams.apply { height = maxH }
                scroll.requestLayout()
            }
        }
        dialog.show()
    }

    /**
     * Same iOS-style card, but with a single-line text field (e.g. a pairing PIN). [onConfirm] gets
     * the trimmed field text; Cancel runs [onCancel]. Numeric keypad, optional [maxLen].
     */
    fun showInput(
        context: Context,
        light: Boolean,
        tfTitle: Typeface,
        tfBody: Typeface,
        tfButton: Typeface,
        title: String,
        message: String,
        hint: String,
        maxLen: Int,
        confirmLabel: String,
        onConfirm: (String) -> Unit,
        onCancel: () -> Unit = {},
    ) {
        val d = context.resources.displayMetrics.density
        fun dp(v: Float) = (v * d)
        fun dpi(v: Float) = dp(v).toInt()
        val hairPx = dp(0.5f).coerceAtLeast(1f).toInt()
        val radius = dp(28f)

        val labelColor = Theme.label(light)
        val subtleColor = Theme.subtle(light)
        val blue = if (light) 0xFF0088FF.toInt() else 0xFF0091FF.toInt()
        val separator = if (light) 0x26000000 else 0x33FFFFFF

        val dialog = Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = if (light) lightCard(radius) else Glass.glow(radius)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) { outline.setRoundRect(0, 0, view.width, view.height, radius) }
            }
            clipToOutline = true
        }

        val textBlock = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dpi(18f), dpi(20f), dpi(18f), dpi(16f))
        }
        textBlock.addView(TextView(context).apply {
            text = title; typeface = tfTitle; setTextColor(labelColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); gravity = Gravity.CENTER
        })
        if (message.isNotEmpty()) textBlock.addView(TextView(context).apply {
            text = message; typeface = tfBody; setTextColor(subtleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); gravity = Gravity.CENTER
            setLineSpacing(dp(1.5f), 1f)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(3f) }
        })
        val field = android.widget.EditText(context).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            if (maxLen > 0) filters = arrayOf(android.text.InputFilter.LengthFilter(maxLen))
            this.hint = hint; typeface = tfBody; gravity = Gravity.CENTER
            setTextColor(labelColor); setHintTextColor(subtleColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f); letterSpacing = 0.25f
            setPadding(dpi(14f), dpi(10f), dpi(14f), dpi(10f))
            background = inputBg(dp(12f), light)
        }
        textBlock.addView(field, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dpi(16f) })
        card.addView(textBlock, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        card.addView(View(context).apply { setBackgroundColor(separator) },
            LinearLayout.LayoutParams(MATCH_PARENT, hairPx))

        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val animateOutThen: (() -> Unit) -> Unit = { after ->
            card.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(140L)
                .withEndAction { try { dialog.dismiss() } catch (_: Exception) {}; after() }.start()
        }
        fun actionButton(label: String, emphasized: Boolean, bottomLeft: Boolean, onTap: () -> Unit): TextView =
            TextView(context).apply {
                text = label; typeface = if (emphasized) tfButton else tfBody
                setTextColor(blue); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); gravity = Gravity.CENTER
                background = pressedBg(radius, bottomLeft, light)
                setOnClickListener { animateOutThen(onTap) }
            }
        val cancelBtn = actionButton("Cancel", emphasized = false, bottomLeft = true) { onCancel() }
        val confirmBtn = actionButton(confirmLabel, emphasized = true, bottomLeft = false) {
            onConfirm(field.text?.toString()?.trim().orEmpty())
        }
        val btnLp = LinearLayout.LayoutParams(0, dpi(44f), 1f)
        row.addView(cancelBtn, btnLp)
        row.addView(View(context).apply { setBackgroundColor(separator) }, LinearLayout.LayoutParams(hairPx, MATCH_PARENT))
        row.addView(confirmBtn, LinearLayout.LayoutParams(0, dpi(44f), 1f))
        card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val container = FrameLayout(context)
        container.addView(card, FrameLayout.LayoutParams(dpi(270f), WRAP_CONTENT, Gravity.CENTER))
        container.silenceTapSounds()   // no system click tone on the card's buttons / field
        dialog.setContentView(container)
        dialog.setCanceledOnTouchOutside(false)
        dialog.setOnCancelListener { onCancel() }
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(MATCH_PARENT, MATCH_PARENT)
            setDimAmount(0.45f)
            setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
        }
        card.alpha = 0f; card.scaleX = 1.12f; card.scaleY = 1.12f
        dialog.setOnShowListener {
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).start()
            field.requestFocus()
        }
        dialog.show()
    }

    /** Rounded iOS text-field fill. */
    private fun inputBg(radius: Float, light: Boolean): Drawable = GradientDrawable().apply {
        setColor(if (light) 0x0D000000 else 0x24FFFFFF)
        cornerRadius = radius
        if (light) setStroke(1, 0x14000000)
    }

    /** Light-mode frosted card: translucent near-white fill with a soft hairline rim. */
    private fun lightCard(radius: Float): Drawable = GradientDrawable().apply {
        setColor(0xF2F7F7FA.toInt())
        cornerRadius = radius
        setStroke(2, 0x14000000)
    }

    /** Subtle press highlight, clipped to the card via clipToOutline; corners don't matter visually
     *  once clipped, but kept rounded on the outer bottom corner for safety. */
    private fun pressedBg(radius: Float, bottomLeft: Boolean, light: Boolean): Drawable {
        val pressColor = if (light) 0x14000000 else 0x1FFFFFFF
        val pressed = GradientDrawable().apply { setColor(pressColor) }
        return StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), pressed)
            addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
        }
    }
}
