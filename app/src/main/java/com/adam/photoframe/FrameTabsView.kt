package com.adam.photoframe

import android.animation.LayoutTransition
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

/**
 * The iOS 27 Photos tab bar, shared by the Frame, Library and Shared Albums screens.
 *
 * Condensed by default: shows ONLY the focused tab's (blue) icon inside a ~30%-black pill.
 * Tap it and the bar fans out to all three tabs — the focused one keeping its blue icon + label
 * in the pill, the others white icon + label. Pick a tab and it collapses again (and the host
 * navigates). Matches the reference: blue focus, 30% black pill, label hidden when condensed.
 */
class FrameTabsView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : FrameLayout(context, attrs, defStyle) {

    enum class Tab(val label: String, val icon: Int) {
        FRAME("Frame", R.drawable.ic_frame),
        LIBRARY("Library", R.drawable.ic_library),
        ALBUMS("Shared Albums", R.drawable.ic_albums)
    }

    private val blue = 0xFF0A84FF.toInt()
    private val bar = LinearLayout(context)
    private val tabViews = LinkedHashMap<Tab, LinearLayout>()
    private val badges = LinkedHashMap<Tab, TextView>()
    private val tfSemi = ResourcesCompat.getFont(context, R.font.sf_pro_text_semibold)

    private var focused = Tab.FRAME
    private var expanded = false
    private var onSelect: (Tab) -> Unit = {}
    private val handler = Handler(Looper.getMainLooper())
    private val autoCollapse = Runnable { collapse() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    init {
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.background = ResourcesCompat.getDrawable(resources, R.drawable.tabbar_capsule, null)
        bar.setPadding(dp(5), dp(5), dp(5), dp(5))
        bar.clipChildren = false
        // Expand/collapse: the capsule grows/shrinks and the sibling tabs SLIDE left/right from the
        // focused tab (CHANGING), appearing/disappearing with a clean fade (no scale pop).
        bar.layoutTransition = LayoutTransition().apply {
            setDuration(260)
            setInterpolator(LayoutTransition.CHANGING, android.view.animation.DecelerateInterpolator())
            setAnimator(LayoutTransition.APPEARING,
                android.animation.ObjectAnimator.ofFloat(null, "alpha", 0f, 1f).setDuration(220))
            setAnimator(LayoutTransition.DISAPPEARING,
                android.animation.ObjectAnimator.ofFloat(null, "alpha", 1f, 0f).setDuration(160))
            enableTransitionType(LayoutTransition.CHANGING)
        }
        // Fixed bar height so condensed and expanded states (and the settings circle that matches
        // this) are the same height; the focus pill then sits inset within the taller capsule.
        addView(bar, LayoutParams(LayoutParams.WRAP_CONTENT, barHeight()))

        Tab.values().forEach { tab ->
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                // width/padding are set per-state in render(); height fills the bar so the focus
                // pill is the SAME height whether collapsed or expanded.
                minimumWidth = dp(92)
                setPadding(dp(16), dp(3), dp(16), dp(3))
                isSoundEffectsEnabled = false
                setOnClickListener { onTabTap(tab) }
            }
            // Icon (fills a 36x36 space) with an overlapping red count badge (used for new photos).
            val iconWrap = FrameLayout(context)
            iconWrap.addView(ImageView(context).apply { setImageResource(tab.icon) },
                FrameLayout.LayoutParams(dp(36), dp(36), Gravity.CENTER))
            val badge = TextView(context).apply {
                setTextColor(Color.WHITE); typeface = tfSemi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = Gravity.CENTER
                background = ResourcesCompat.getDrawable(resources, R.drawable.badge_red, null)
                visibility = View.GONE
            }
            badges[tab] = badge
            iconWrap.addView(badge, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply {
                leftMargin = dp(24); bottomMargin = dp(24)
            })
            col.addView(iconWrap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            col.addView(TextView(context).apply {
                text = tab.label
                setTextColor(Color.WHITE); typeface = tfSemi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                includeFontPadding = false   // tighten the gap to the icon
                tag = "label"
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.topMargin = dp(2); layoutParams = lp
            })
            tabViews[tab] = col
            // Fill the bar's inner height so the focus pill height is state-independent.
            bar.addView(col, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))
        }
    }

    /** The bar's fixed outer height (icon 36 + 13sp label + capsule insets). Match other chrome to this. */
    fun barHeight() = dp(70)

    /** Set which screen we're on and what happens when the user picks a different tab. */
    fun bind(current: Tab, onSelect: (Tab) -> Unit) {
        this.focused = current
        this.onSelect = onSelect
        collapse()
    }

    /** Change which tab is shown as focused (e.g. after switching grids in the gallery). */
    fun setFocus(tab: Tab) { focused = tab; render() }

    /** Red count badge on a tab (e.g. new photos); 0 hides it. */
    fun setBadge(tab: Tab, count: Int) {
        badges[tab]?.apply {
            if (count > 0) { text = if (count > 99) "99+" else count.toString(); visibility = View.VISIBLE }
            else visibility = View.GONE
        }
    }

    fun expand() {
        expanded = true
        render()
        handler.removeCallbacks(autoCollapse)
        handler.postDelayed(autoCollapse, 6000)
    }

    fun collapse() {
        expanded = false
        handler.removeCallbacks(autoCollapse)
        render()
    }

    /** Arrive already fanned-out (so a screen that just popped up continues the open bar), then
     *  collapse the whole bar to the focused tab after a beat. */
    fun openExpandedThenCollapse(delayMs: Long = 600) {
        expanded = true
        render()
        handler.removeCallbacks(autoCollapse)
        handler.postDelayed(autoCollapse, delayMs)
    }

    private fun onTabTap(tab: Tab) {
        if (!expanded) { expand(); return }
        if (tab == focused) { collapse(); return }
        // The host decides what happens next: an in-place switch collapses the bar itself; a
        // navigation leaves this bar as-is and lets the destination screen continue the open bar.
        onSelect(tab)
    }

    private fun render() {
        val inner = barHeight() - dp(10)   // bar height minus its 5dp top/bottom insets
        tabViews.forEach { (tab, col) ->
            val isFocus = tab == focused
            col.visibility = if (expanded || isFocus) View.VISIBLE else View.GONE
            col.background = if (isFocus) ResourcesCompat.getDrawable(resources, R.drawable.tab_focus_pill, null) else null
            // Collapsed focused tab = a square (so the capsule + focus pill render as a CIRCLE);
            // expanded tabs keep their normal pill width.
            val lp = col.layoutParams as LinearLayout.LayoutParams
            if (!expanded && isFocus) {
                lp.width = inner
                col.minimumWidth = 0
                col.setPadding(0, 0, 0, 0)
            } else {
                lp.width = LinearLayout.LayoutParams.WRAP_CONTENT
                col.minimumWidth = dp(92)
                col.setPadding(dp(16), dp(3), dp(16), dp(3))
            }
            col.layoutParams = lp
            val iconWrap = col.getChildAt(0) as FrameLayout
            (iconWrap.getChildAt(0) as ImageView).colorFilter = if (isFocus)
                android.graphics.PorterDuffColorFilter(blue, android.graphics.PorterDuff.Mode.SRC_IN) else null
            val label = col.getChildAt(1) as TextView
            label.setTextColor(if (isFocus) blue else Color.WHITE)
            // Condensed: focused tab shows icon only (no label).
            label.visibility = if (!expanded && isFocus) View.GONE else View.VISIBLE
        }
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(autoCollapse)
        super.onDetachedFromWindow()
    }
}
