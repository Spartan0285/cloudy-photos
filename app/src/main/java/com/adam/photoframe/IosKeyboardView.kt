package com.adam.photoframe

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

/**
 * An in-app iOS-style QWERTY keyboard. It drives a text field itself (via callbacks) so the
 * generic Android system keyboard never has to appear on the frame. Dark-mode styling: dark
 * backdrop, light letter keys, darker function keys, rounded corners, a press highlight.
 */
@SuppressLint("ClickableViewAccessibility")
class IosKeyboardView(context: Context) : LinearLayout(context) {

    var onChar: (String) -> Unit = {}
    var onDelete: () -> Unit = {}
    var onDone: () -> Unit = {}
    var returnLabel: String = "return"

    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = (v * d).toInt()
    private val letterFont = ResourcesCompat.getFont(context, R.font.sf_pro_display_regular)
    private val fnFont = ResourcesCompat.getFont(context, R.font.sf_pro_text_semibold)

    private var shifted = false         // start lowercase (passwords & links are case-sensitive)
    private var numbers = false

    private val KB_BG = 0xFF1B1B1D.toInt()
    private val KEY = 0xFF6A6A6D.toInt()         // letter keys
    private val KEY_FN = 0xFF3A3A3D.toInt()      // shift / delete / 123 / return
    private val KEY_HI = 0xFFEDEDF0.toInt()      // pressed / active pops lighter

    private val rowBox = ArrayList<LinearLayout>()

    // NOTE: declared before init{} — init calls rebuild(), which reads these; a property
    // declared after init would still be null at that point (NPE in String.forEach).
    private val lettersTop = "qwertyuiop"
    private val lettersMid = "asdfghjkl"
    private val lettersBot = "zxcvbnm"
    private val numsTop = "1234567890"
    private val numsMid = "-/:;()$&@\""
    private val numsBot = ".,?!'"

    init {
        orientation = VERTICAL
        setBackgroundColor(KB_BG)
        setPadding(dp(3f), dp(8f), dp(3f), dp(10f))
        // Five rows: a persistent number row on top (the frame is large enough), then QWERTY.
        repeat(5) { rowBox.add(LinearLayout(context).apply { orientation = HORIZONTAL }) }
        rowBox.forEachIndexed { i, r ->
            addView(r, LayoutParams(LayoutParams.MATCH_PARENT, dp(46f)).apply { topMargin = if (i == 0) 0 else dp(5f) })
        }
        rebuild()
    }

    private fun rebuild() {
        rowBox.forEach { it.removeAllViews(); it.visibility = VISIBLE }

        if (numbers) {
            rowBox[0].visibility = GONE                 // the persistent digit row folds away in symbols mode
            numsTop.forEach { rowBox[1].addView(charKey(it.toString()), keyLp(1f)) }
            numsMid.forEach { rowBox[2].addView(charKey(it.toString()), keyLp(1f)) }
            rowBox[3].addView(fnKey("#+=", 1.4f) { /* no third symbol page */ })
            rowBox[3].addView(spacer(0.15f))
            numsBot.forEach { rowBox[3].addView(charKey(it.toString()), keyLp(1f)) }
            rowBox[3].addView(spacer(0.15f))
            rowBox[3].addView(fnKey("\u232B", 1.4f) { onDelete() })
        } else {
            // Persistent number row (digits don't disturb the shift state, like iPad).
            numsTop.forEach { rowBox[0].addView(digitKey(it.toString()), keyLp(1f)) }
            lettersTop.forEach { rowBox[1].addView(charKey(it.toString()), keyLp(1f)) }
            rowBox[2].addView(spacer(0.5f))            // iOS insets the middle row half a key each side
            lettersMid.forEach { rowBox[2].addView(charKey(it.toString()), keyLp(1f)) }
            rowBox[2].addView(spacer(0.5f))
            rowBox[3].addView(fnKey("\u21E7", 1.4f,
                if (shifted) KEY_HI else KEY_FN, if (shifted) 0xFF101014.toInt() else 0xFFFFFFFF.toInt()) {
                shifted = !shifted; rebuild()
            })
            rowBox[3].addView(spacer(0.15f))
            lettersBot.forEach { rowBox[3].addView(charKey(it.toString()), keyLp(1f)) }
            rowBox[3].addView(spacer(0.15f))
            rowBox[3].addView(fnKey("\u232B", 1.4f) { onDelete() })
        }

        // Space row: 123/ABC toggle, space bar, return.
        rowBox[4].addView(fnKey(if (numbers) "ABC" else "123", 1.6f) { numbers = !numbers; shifted = false; rebuild() })
        rowBox[4].addView(fnKey("space", 5f, KEY) {
            if (shifted && !numbers) { shifted = false; rebuild() }
            onChar(" ")
        })
        rowBox[4].addView(fnKey(returnLabel, 2.2f) { onDone() })
    }

    /** A digit key from the persistent top row: types the digit without touching shift state. */
    private fun digitKey(c: String): TextView =
        baseKey(c, KEY, 0xFFFFFFFF.toInt(), letterFont, 20f).apply {
            setOnTouchListener { v, e ->
                val tv = v as TextView
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { tv.background = keyBg(KEY_HI); tv.setTextColor(0xFF101014.toInt()) }
                    MotionEvent.ACTION_UP -> { tv.background = keyBg(KEY); tv.setTextColor(0xFFFFFFFF.toInt()); onChar(c) }
                    MotionEvent.ACTION_CANCEL -> { tv.background = keyBg(KEY); tv.setTextColor(0xFFFFFFFF.toInt()) }
                }
                true
            }
        }

    private fun keyLp(weight: Float) = LayoutParams(0, LayoutParams.MATCH_PARENT, weight).apply {
        marginStart = dp(3f); marginEnd = dp(3f)
    }

    private fun spacer(weight: Float): View = View(context).apply {
        layoutParams = LayoutParams(0, LayoutParams.MATCH_PARENT, weight)
    }

    private fun keyBg(color: Int) = GradientDrawable().apply { cornerRadius = dp(6f).toFloat(); setColor(color) }

    private fun baseKey(label: String, color: Int, textColor: Int, font: Typeface?, size: Float): TextView =
        TextView(context).apply {
            text = label; setTextColor(textColor); typeface = font
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            gravity = Gravity.CENTER; includeFontPadding = false
            background = keyBg(color)
            isSoundEffectsEnabled = false   // no key-click tones (the frame is silent-tap throughout)
        }

    private fun charKey(c: String): TextView {
        val shown = if (shifted && !numbers) c.uppercase() else c
        return baseKey(shown, KEY, 0xFFFFFFFF.toInt(), letterFont, 21f).apply {
            setOnTouchListener { v, e ->
                val tv = v as TextView
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { tv.background = keyBg(KEY_HI); tv.setTextColor(0xFF101014.toInt()) }
                    MotionEvent.ACTION_UP -> {
                        tv.background = keyBg(KEY); tv.setTextColor(0xFFFFFFFF.toInt())
                        onChar(shown)
                        if (shifted && !numbers) { shifted = false; rebuild() }
                    }
                    MotionEvent.ACTION_CANCEL -> { tv.background = keyBg(KEY); tv.setTextColor(0xFFFFFFFF.toInt()) }
                }
                true
            }
        }
    }

    private fun fnKey(label: String, weight: Float, color: Int = KEY_FN, textColor: Int = 0xFFFFFFFF.toInt(), onTap: () -> Unit): TextView =
        baseKey(label, color, textColor, fnFont, if (label.length <= 2) 20f else 16f).apply {
            layoutParams = keyLp(weight)
            setOnClickListener { onTap() }
        }
}
