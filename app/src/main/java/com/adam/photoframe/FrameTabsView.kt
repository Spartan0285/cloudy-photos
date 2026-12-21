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
        bar.setPadding(dp(6), dp(6), dp(6), dp(6))
        bar.clipChildren = false
        bar.layoutTransition = LayoutTransition().apply { setDuration(230) }
        addView(bar, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))

        Tab.values().forEach { tab ->
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                minimumWidth = dp(84)
                setPadding(dp(16), dp(9), dp(16), dp(9))
                isSoundEffectsEnabled = false
                setOnClickListener { onTabTap(tab) }
            }
            // Icon with an overlapping red count badge (used for new photos).
            val iconWrap = FrameLayout(context)
            iconWrap.addView(ImageView(context).apply { setImageResource(tab.icon) },
                FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
            val badge = TextView(context).apply {
                setTextColor(Color.WHITE); typeface = tfSemi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = Gravity.CENTER
                background = ResourcesCompat.getDrawable(resources, R.drawable.badge_red, null)
                visibility = View.GONE
            }
            badges[tab] = badge
            iconWrap.addView(badge, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.TOP or Gravity.END).apply {
                leftMargin = dp(14); bottomMargin = dp(10)
            })
            col.addView(iconWrap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            col.addView(TextView(context).apply {
                text = tab.label
                setTextColor(Color.WHITE); typeface = tfSemi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                tag = "label"
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.topMargin = dp(3); layoutParams = lp
            })
            tabViews[tab] = col
            bar.addView(col)
        }
    }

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

    private fun onTabTap(tab: Tab) {
        if (!expanded) { expand(); return }
        if (tab != focused) onSelect(tab)
        collapse()
    }

    private fun render() {
        tabViews.forEach { (tab, col) ->
            val isFocus = tab == focused
            col.visibility = if (expanded || isFocus) View.VISIBLE else View.GONE
            col.background = if (isFocus) ResourcesCompat.getDrawable(resources, R.drawable.tab_focus_pill, null) else null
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
