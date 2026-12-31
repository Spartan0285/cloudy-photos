package com.adam.photoframe

import android.content.Context
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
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
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.LinearSnapHelper
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs

/**
 * iOS-style spinning time picker (replaces the stock Android [android.app.TimePickerDialog]): a glass
 * card with snapping hour / minute / AM-PM wheels and a centred selection band, plus Cancel / Done.
 * [showMinute] false gives an hour-only picker. [onPick] gets (hour 0-23, minute).
 */
object IosTimePicker {

    fun show(
        context: Context,
        title: String,
        hour24: Int,
        minute: Int,
        showMinute: Boolean,
        onPick: (Int, Int) -> Unit,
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
        val blue = if (light) 0xFF0088FF.toInt() else 0xFF0091FF.toInt()
        val separator = if (light) 0x26000000 else 0x33FFFFFF
        val bandFill = if (light) 0x0D000000 else 0x1FFFFFFF

        val dialog = android.app.Dialog(context)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = if (light)
                GradientDrawable().apply { setColor(0xF2F7F7FA.toInt()); cornerRadius = radius; setStroke(2, 0x14000000) }
            else Glass.glow(radius)
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) { outline.setRoundRect(0, 0, view.width, view.height, radius) }
            }
            clipToOutline = true
        }

        // ---- Title ----
        card.addView(TextView(context).apply {
            text = title; typeface = semi; setTextColor(labelColor)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f); gravity = Gravity.CENTER
            setPadding(dpi(18f), dpi(18f), dpi(18f), dpi(6f))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // ---- Wheels + centred selection band ----
        val itemH = dpi(40f)
        val rows = 5
        val wheelH = itemH * rows

        val h12 = when { hour24 % 12 == 0 -> 12; else -> hour24 % 12 }
        var selHourIdx = h12 - 1                 // 0..11  -> hour 1..12
        var selMinIdx = minute.coerceIn(0, 59)   // 0..59
        var selAmPmIdx = if (hour24 < 12) 0 else 1

        val hourWheel = IosWheel(context, light, itemH, rows).apply {
            setItems((1..12).map { it.toString() })
            onSelected = { selHourIdx = it }
        }
        val minWheel = IosWheel(context, light, itemH, rows).apply {
            setItems((0..59).map { String.format(java.util.Locale.getDefault(), "%02d", it) })
            onSelected = { selMinIdx = it }
        }
        val ampmWheel = IosWheel(context, light, itemH, rows).apply {
            setItems(listOf("AM", "PM"))
            onSelected = { selAmPmIdx = it }
        }

        val wheelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        wheelRow.addView(hourWheel, LinearLayout.LayoutParams(0, wheelH, 1f))
        if (showMinute) wheelRow.addView(minWheel, LinearLayout.LayoutParams(0, wheelH, 1f))
        wheelRow.addView(ampmWheel, LinearLayout.LayoutParams(0, wheelH, 1f))

        // Centred selection band (two hairlines + a faint fill), drawn over the wheels, not touchable.
        val band = View(context).apply {
            background = GradientDrawable().apply { cornerRadius = dp(8f); setColor(bandFill) }
            isClickable = false; isFocusable = false
        }
        val wheelStack = FrameLayout(context).apply {
            addView(band, FrameLayout.LayoutParams(MATCH_PARENT, itemH, Gravity.CENTER).apply {
                leftMargin = dpi(10f); rightMargin = dpi(10f)
            })
            addView(wheelRow, FrameLayout.LayoutParams(MATCH_PARENT, wheelH))
        }
        band.bringToFront()
        card.addView(wheelStack, LinearLayout.LayoutParams(MATCH_PARENT, wheelH).apply {
            topMargin = dpi(4f); leftMargin = dpi(12f); rightMargin = dpi(12f); bottomMargin = dpi(6f)
        })

        // ---- Hairline + Cancel | Done ----
        card.addView(View(context).apply { setBackgroundColor(separator) },
            LinearLayout.LayoutParams(MATCH_PARENT, hairPx))

        val animateOutThen: (() -> Unit) -> Unit = { after ->
            card.animate().alpha(0f).scaleX(0.95f).scaleY(0.95f).setDuration(140L)
                .withEndAction { try { dialog.dismiss() } catch (_: Exception) {}; after() }.start()
        }
        fun btn(label: String, emphasized: Boolean, onTap: () -> Unit) = TextView(context).apply {
            text = label; typeface = if (emphasized) semi else reg
            setTextColor(blue); setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f); gravity = Gravity.CENTER
            background = pressBg(radius, light)
            setOnClickListener { animateOutThen(onTap) }
        }
        val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(btn("Cancel", emphasized = false) {}, LinearLayout.LayoutParams(0, dpi(44f), 1f))
        row.addView(View(context).apply { setBackgroundColor(separator) }, LinearLayout.LayoutParams(hairPx, MATCH_PARENT))
        row.addView(btn("Done", emphasized = true) {
            val hr12 = selHourIdx + 1
            val h24 = (hr12 % 12) + if (selAmPmIdx == 1) 12 else 0
            onPick(h24, if (showMinute) selMinIdx else 0)
        }, LinearLayout.LayoutParams(0, dpi(44f), 1f))
        card.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        val container = FrameLayout(context)
        container.addView(card, FrameLayout.LayoutParams(dpi(300f), WRAP_CONTENT, Gravity.CENTER))
        container.silenceTapSounds()
        dialog.setContentView(container)
        dialog.setCanceledOnTouchOutside(true)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(MATCH_PARENT, MATCH_PARENT)
            setDimAmount(0.45f)
        }

        card.alpha = 0f; card.scaleX = 1.12f; card.scaleY = 1.12f
        dialog.setOnShowListener {
            card.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200L).start()
            hourWheel.setSelection(selHourIdx)
            if (showMinute) minWheel.setSelection(selMinIdx)
            ampmWheel.setSelection(selAmPmIdx)
        }
        dialog.show()
    }

    private fun pressBg(radius: Float, light: Boolean) = android.graphics.drawable.StateListDrawable().apply {
        val pressed = GradientDrawable().apply { setColor(if (light) 0x14000000 else 0x1FFFFFFF) }
        addState(intArrayOf(android.R.attr.state_pressed), pressed)
        addState(intArrayOf(), ColorDrawable(Color.TRANSPARENT))
    }
}

/** A single snapping wheel column for [IosTimePicker]: a padded RecyclerView that centre-snaps its
 *  rows, dims rows by distance from the centre, and reports the centred index. */
private class IosWheel(
    context: Context,
    private val light: Boolean,
    private val itemH: Int,
    private val rows: Int,
) : RecyclerView(context) {

    private var items: List<String> = emptyList()
    var onSelected: ((Int) -> Unit)? = null
    private val tfReg = ResourcesCompat.getFont(context, R.font.sf_pro_text_regular) ?: Typeface.DEFAULT
    private val tfSemi = ResourcesCompat.getFont(context, R.font.sf_pro_text_semibold) ?: Typeface.DEFAULT
    private val sidePad = itemH * (rows / 2)

    init {
        layoutManager = LinearLayoutManager(context, VERTICAL, false)
        adapter = WheelAdapter()
        setPadding(0, sidePad, 0, sidePad)
        clipToPadding = false
        overScrollMode = OVER_SCROLL_NEVER
        isVerticalScrollBarEnabled = false
        isSoundEffectsEnabled = false
        LinearSnapHelper().attachToRecyclerView(this)
        addOnScrollListener(object : OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = retint()
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state == SCROLL_STATE_IDLE) { retint(); onSelected?.invoke(centerIndex()) }
            }
        })
    }

    fun setItems(list: List<String>) { items = list; adapter?.notifyDataSetChanged() }

    fun setSelection(index: Int) {
        (layoutManager as LinearLayoutManager).scrollToPositionWithOffset(index, sidePad)
        post { retint() }
    }

    private fun centerIndex(): Int {
        val mid = (paddingTop + (height - paddingTop - paddingBottom) / 2).toFloat()
        var best = 0; var bestD = Float.MAX_VALUE
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            val cc = (c.top + c.bottom) / 2f
            val dist = abs(cc - mid)
            if (dist < bestD) { bestD = dist; best = getChildAdapterPosition(c) }
        }
        return best.coerceIn(0, (items.size - 1).coerceAtLeast(0))
    }

    private fun retint() {
        val mid = paddingTop + (height - paddingTop - paddingBottom) / 2f
        for (i in 0 until childCount) {
            val c = getChildAt(i) as? TextView ?: continue
            val cc = (c.top + c.bottom) / 2f
            val t = (abs(cc - mid) / (itemH * (rows / 2f))).coerceIn(0f, 1f)
            c.alpha = 1f - 0.72f * t
            c.typeface = if (t < 0.25f) tfSemi else tfReg
        }
    }

    private inner class WheelAdapter : Adapter<WheelAdapter.VH>() {
        inner class VH(val tv: TextView) : ViewHolder(tv)
        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val tv = TextView(parent.context).apply {
                layoutParams = LayoutParams(MATCH_PARENT, itemH)
                gravity = Gravity.CENTER
                setTextColor(Theme.label(light))
                typeface = tfReg
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 22f)
                includeFontPadding = false
            }
            return VH(tv)
        }
        override fun getItemCount() = items.size
        override fun onBindViewHolder(h: VH, position: Int) { h.tv.text = items[position]; h.tv.alpha = 1f }
    }
}
