package com.adam.photoframe

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

/** Shared touch keyboard. Edits the selection directly, including case-sensitive codes. */
internal class IosKeyboardView(
    context: Context, private val field: EditText, private val action: String,
    private val light: Boolean = false, private val numeric: Boolean = false,
    private val multiline: Boolean = false, private val submit: () -> Unit
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private fun dp(v: Int) = (v * density).toInt()
    private val normal = ResourcesCompat.getFont(context, R.font.sf_pro_display_regular)
    private val semi = ResourcesCompat.getFont(context, R.font.sf_pro_text_semibold)
    private val letter = if (light) Color.WHITE else 0xff646469.toInt()
    private val function = if (light) 0xffb3b7c0.toInt() else 0xff39393e.toInt()
    private val ink = Theme.label(light)
    private var shift = false
    private var page = 0

    init {
        orientation = VERTICAL
        setPadding(dp(4), dp(5), dp(4), dp(9))
        setBackgroundColor(if (light) 0xffd4d7df.toInt() else 0xff202024.toInt())
        field.showSoftInputOnFocus = false
        field.isLongClickable = false
        field.setOnEditorActionListener { _, _, _ -> if (!multiline) submit(); !multiline }
        rebuild()
    }

    private fun edit(value: String?) {
        val start = minOf(field.selectionStart, field.selectionEnd).coerceAtLeast(0)
        val end = maxOf(field.selectionStart, field.selectionEnd).coerceAtLeast(start)
        val from = if (value == null && start == end && start > 0)
            Character.offsetByCodePoints(field.text, start, -1) else start
        field.text.replace(from, end, value.orEmpty())
    }

    private fun row(content: LinearLayout.() -> Unit) {
        val r = LinearLayout(context).apply { orientation = HORIZONTAL; content() }
        addView(r, LayoutParams(-1, dp(if (numeric) 48 else 46)).apply { topMargin = dp(5) })
    }

    private fun LinearLayout.space(weight: Float) = addView(View(context), LayoutParams(0, -1, weight))

    private fun LinearLayout.key(label: String, weight: Float = 1f, color: Int = letter,
                                 textColor: Int = ink, special: Boolean = false, tap: () -> Unit) {
        addView(TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(textColor)
            textSize = if (special && label.length > 1) 16f else 21f
            typeface = if (special) semi else normal
            includeFontPadding = false
            isSoundEffectsEnabled = false
            background = RippleDrawable(ColorStateList.valueOf(if (light) 0x22000000 else 0x44ffffff),
                GradientDrawable().apply { cornerRadius = dp(9).toFloat(); setColor(color) }, null)
            elevation = dp(1).toFloat()
            contentDescription = when (label) { "⌫" -> "Delete"; "⇧" -> "Shift"; else -> label }
            setOnClickListener { tap() }
        }, LayoutParams(0, -1, weight).apply { marginStart = dp(3); marginEnd = dp(3) })
    }

    private fun LinearLayout.characters(chars: String) {
        for (c in chars) {
            val shown = if (shift) c.uppercaseChar().toString() else c.toString()
            key(shown) {
                edit(shown)
                if (shift && c.isLetter()) { shift = false; rebuild() }
            }
        }
    }

    private fun LinearLayout.accept(weight: Float) =
        key(action, weight, Theme.accent, Color.WHITE, true, submit)

    private fun rebuild() {
        removeAllViews()
        if (numeric) {
            for (digits in listOf("123", "456", "789")) row { characters(digits) }
            row {
                key("⌫", color = function) { edit(null) }
                characters("0")
                accept(1f)
            }
            return
        }
        row { characters("1234567890") }
        row { characters(when (page) { 0 -> "qwertyuiop"; 1 -> "-/:;()$&@\""; else -> "[]{}#%^*+=" }) }
        row {
            space(.5f)
            characters(when (page) { 0 -> "asdfghjkl"; 1 -> ".,?!'_#%+"; else -> "\\|~<>€£¥•" })
            space(.5f)
        }
        row {
            if (page == 0) key("⇧", 1.4f, if (shift) Color.WHITE else function, if (shift) Color.BLACK else ink) {
                shift = !shift; rebuild()
            } else key(if (page == 1) "#+=" else "123", 1.4f, function, ink, true) {
                page = if (page == 1) 2 else 1; rebuild()
            }
            characters(if (page == 0) "zxcvbnm" else ".,?!'_-")
            key("⌫", 1.4f, function) { edit(null) }
        }
        row {
            key(if (page == 0) "123" else "ABC", 1.6f, function, ink, true) {
                page = if (page == 0) 1 else 0; shift = false; rebuild()
            }
            key("space", 5f, letter, ink, true) { edit(" ") }
            if (multiline) key("return", 1.9f, function, ink, true) { edit("\n") }
            accept(2f)
        }
    }
}
