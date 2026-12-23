package com.adam.photoframe

import android.content.Context
import android.graphics.Color
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

/**
 * The centered Years / Months / All view switcher on the Library screen, mirroring iOS Photos. It
 * uses the same capsule + focus-pill as [FrameTabsView] and sits aligned to it, but the focused
 * segment's TEXT stays white (only the pill marks the selection). Shows when the main tab group is
 * condensed; the fanned-out main bar hides it.
 */
class ViewSwitcherBar @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : FrameLayout(context, attrs, defStyle) {

    enum class Mode(val label: String) { YEARS("Years"), MONTHS("Months"), ALL("All") }

    private val bar = LinearLayout(context)
    private val segs = LinkedHashMap<Mode, TextView>()
    private val tfSemi = ResourcesCompat.getFont(context, R.font.sf_pro_text_semibold)

    private var selected = Mode.ALL
    private var onSelect: (Mode) -> Unit = {}
    /** Modes not yet implemented render dimmed and don't respond (Phase 1: only All is wired). */
    private var enabledModes = setOf(Mode.ALL)
    private var light = false

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Match FrameTabsView's condensed height so the two bars line up along the bottom. */
    fun barHeight() = dp(48)

    init {
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.background = ResourcesCompat.getDrawable(resources, R.drawable.tabbar_capsule, null)
        bar.foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f)  // pill edge glow @ 50%
        bar.setPadding(dp(5), dp(5), dp(5), dp(5))
        addView(bar, LayoutParams(LayoutParams.WRAP_CONTENT, barHeight(), Gravity.CENTER))

        Mode.values().forEach { m ->
            val t = TextView(context).apply {
                text = m.label
                setTextColor(Color.WHITE); typeface = tfSemi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                includeFontPadding = false
                minWidth = dp(74)
                setPadding(dp(18), 0, dp(18), 0)
                isSoundEffectsEnabled = false
                setOnClickListener { if (m in enabledModes) select(m, true) }
            }
            segs[m] = t
            bar.addView(t, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))
        }
        render()
    }

    fun bind(initial: Mode, enabled: Set<Mode>, onSelect: (Mode) -> Unit) {
        this.enabledModes = enabled
        this.onSelect = onSelect
        select(initial, false)
    }

    /** Light/dark: in light mode use an iOS segmented-control look (gray track, white selected pill). */
    fun setLight(on: Boolean) {
        if (light == on) return
        light = on
        if (light) {
            bar.background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFFE3E3E8.toInt()); cornerRadius = dp(44).toFloat()
            }
            bar.foreground = null
        } else {
            bar.background = ResourcesCompat.getDrawable(resources, R.drawable.tabbar_capsule, null)
            bar.foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f)
        }
        render()
    }

    private fun selectedPill(): android.graphics.drawable.Drawable =
        if (light) android.graphics.drawable.GradientDrawable().apply {
            setColor(0xFFFFFFFF.toInt()); cornerRadius = dp(40).toFloat()
        } else ResourcesCompat.getDrawable(resources, R.drawable.tab_focus_pill, null)
            ?: android.graphics.drawable.GradientDrawable().apply {
                setColor(0x4D000000); cornerRadius = dp(40).toFloat()
            }

    fun select(mode: Mode, notify: Boolean) {
        selected = mode
        render()
        if (notify) onSelect(mode)
    }

    private fun render() {
        val textColor = if (light) 0xFF1C1C1E.toInt() else Color.WHITE
        segs.forEach { (m, t) ->
            t.setTextColor(textColor)
            // Only the pill marks selection; the label colour is constant within a theme (iOS reference).
            t.background = if (m == selected) selectedPill() else null
            t.alpha = if (m in enabledModes) 1f else 0.35f
        }
    }
}
