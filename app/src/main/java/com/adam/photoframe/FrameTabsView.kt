package com.adam.photoframe

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.res.ResourcesCompat

/**
 * The iOS 27 Photos tab bar, shared by the Frame, Library and Shared Albums screens.
 *
 * Condensed by default: shows ONLY the focused tab's (blue) icon inside a short pill (a circle).
 * Tap it and the bar fans out to all three tabs — the focused one keeping its blue icon + label in
 * the pill, the others white icon + label. Pick a tab and it collapses again (and the host navigates).
 *
 * A SINGLE ValueAnimator drives a 0→1 progress that lerps the bar height AND every tab's width/alpha
 * together, so it grows out-and-up (and shrinks) as one motion — opening and closing are symmetric.
 * The view's own box is fixed at the fanned height with the bar pinned to its BOTTOM, so the bar
 * grows upward inside a stable box and the parent never reflows (no Y-shake).
 */
class FrameTabsView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : FrameLayout(context, attrs, defStyle) {

    enum class Tab(val label: String, val icon: Int) {
        FRAME("Frame", R.drawable.ic_frame),
        LIBRARY("Library", R.drawable.ic_library),
        ALBUMS("Shared Albums", R.drawable.ic_albums),
        WIDGETS("Widgets", R.drawable.ic_widgets)
    }

    companion object {
        /** Set by a tab tap that navigates to another screen; the destination arrives with its bar
         *  already at the fanned END STATE (and clears this), so switching screens continues the open
         *  bar — no condensed→fanned re-animation on arrival. */
        var openOnNextArrival = false

        /** Set when the Frame tab is picked from another screen: the Frame arrives showing the still-
         *  fanned tab group, then plays the close animation and fades the chrome out (a graceful exit
         *  back into the immersive frame, rather than a hard cut). */
        var closeOnNextArrival = false
    }

    private val blue = 0xFF0091FF.toInt()
    private val bar = LinearLayout(context)
    private val tabViews = LinkedHashMap<Tab, LinearLayout>()
    private val badges = LinkedHashMap<Tab, TextView>()
    private val tfSemi = ResourcesCompat.getFont(context, R.font.sf_pro_text_semibold)

    private var focused = Tab.FRAME
    private var expanded = false
    private var light = false   // Library/Albums set this; the Frame (slideshow) stays dark.
    private var onSelect: (Tab) -> Unit = {}
    /** Notified whenever the bar fans out (true) or condenses (false), so a host can show/hide a
     *  sibling (e.g. the Library's Years/Months/All switcher that shares the condensed bar's row). */
    var onExpandChanged: (Boolean) -> Unit = {}
    /** Called every animation frame with the open progress (0 condensed … 1 fanned), so a host can
     *  grow/shrink sibling chrome (e.g. the slideshow's settings gear) in lock-step with the bar. */
    var onProgress: (Float) -> Unit = {}

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun restingH() = dp(48)   // condensed height — a short circle; other chrome matches this
    private fun fannedH() = dp(66)    // fanned height — tall enough for icon-over-label tabs
    private val circleW get() = restingH() - dp(10)   // condensed circle = resting minus the 5dp insets

    // Open/close animation state — declared before init() because init() lays out the condensed state.
    private var animP = 0f                 // 0 = condensed, 1 = fanned
    private var anim: ValueAnimator? = null
    private var measured = false
    private val fannedW = HashMap<Tab, Int>()
    private val ease = PathInterpolator(0.22f, 1f, 0.36f, 1f)   // iOS-style ease-out

    init {
        bar.orientation = LinearLayout.HORIZONTAL
        bar.gravity = Gravity.CENTER_VERTICAL
        applyCapsule()
        bar.setPadding(dp(5), dp(5), dp(5), dp(5))
        bar.clipChildren = false
        // Fixed box at the fanned height, bar pinned to the bottom (grows upward, parent never reflows).
        // A generous minimum size gives the condensed circle a much larger tap target than the 38dp
        // circle alone — taps near it still open the bar.
        minimumHeight = fannedH()
        minimumWidth = dp(84)
        isClickable = true
        addView(bar, LayoutParams(LayoutParams.WRAP_CONTENT, restingH(), Gravity.BOTTOM or Gravity.START))

        Tab.values().forEach { tab ->
            val col = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isSoundEffectsEnabled = false
                setOnClickListener { onTabTap(tab) }
            }
            // Icon (30x30) with an overlapping red count badge (used for new photos).
            val iconWrap = FrameLayout(context)
            iconWrap.addView(ImageView(context).apply { setImageResource(tab.icon) },
                FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER))
            val badge = TextView(context).apply {
                setTextColor(Color.WHITE); typeface = tfSemi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                gravity = Gravity.CENTER
                background = ResourcesCompat.getDrawable(resources, R.drawable.badge_red, null)
                visibility = View.GONE
            }
            badges[tab] = badge
            iconWrap.addView(badge, FrameLayout.LayoutParams(dp(16), dp(16), Gravity.TOP or Gravity.END).apply {
                leftMargin = dp(20); bottomMargin = dp(20)
            })
            col.addView(iconWrap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            col.addView(TextView(context).apply {
                text = tab.label
                setTextColor(Color.WHITE); typeface = tfSemi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                includeFontPadding = false
                setSingleLine(true)
                ellipsize = null
                gravity = Gravity.CENTER
                tag = "label"
                val lp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                lp.topMargin = dp(2); layoutParams = lp
            })
            tabViews[tab] = col
            bar.addView(col, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT))
        }
        applyAppearance()
        applyProgress(0f)
    }

    /** Condensed (resting) height. Other bottom chrome (settings gear, the switcher) matches this. */
    fun barHeight() = restingH()

    internal fun tintFrame(colors: IntArray) {
        if (!light) (bar.background as? android.graphics.drawable.GradientDrawable)?.colors = colors
    }

    /** Light/dark: the Library and Albums screens are themeable; the Frame (slideshow) stays dark. */
    fun setLight(on: Boolean) {
        if (light == on) return
        light = on
        applyCapsule(); applyAppearance()
        if (anim?.isRunning != true) applyProgress(animP)
    }

    /** The capsule background + edge glow, swapped for light mode (light frosted pill, no bright rim). */
    private fun applyCapsule() {
        if (light) {
            bar.background = Glass.capsule(dp(44).toFloat(), true)
            bar.foreground = null
        } else {
            bar.background = Glass.stableSurface(dp(44).toFloat())
            bar.foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.72f)  // pill edge glow @ 50%
        }
    }

    // ---- unified open/close animation ----

    /** Measure each tab's natural fanned width once, so the open/close animation can lerp to it. */
    private fun ensureMeasured() {
        if (measured && fannedW.size == tabViews.size) return
        val hSpec = MeasureSpec.makeMeasureSpec(fannedH() - dp(10), MeasureSpec.EXACTLY)
        val wSpec = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        tabViews.forEach { (tab, col) ->
            val label = col.getChildAt(1) as TextView
            val vis = label.visibility; val a = label.alpha
            label.visibility = View.VISIBLE; label.alpha = 1f
            col.setPadding(dp(16), dp(3), dp(16), dp(3))
            col.measure(wSpec, hSpec)
            // Only the container animates. The text layout always has its full width.
            label.layoutParams = label.layoutParams.apply {
                width = label.measuredWidth
                height = label.measuredHeight
            }
            fannedW[tab] = maxOf(col.measuredWidth, dp(84))
            label.visibility = vis; label.alpha = a
        }
        measured = true
    }

    private fun lerpI(a: Int, b: Int, p: Float) = (a + (b - a) * p).toInt()

    private fun setBarHeight(h: Int) {
        val lp = bar.layoutParams; if (lp.height != h) { lp.height = h; bar.layoutParams = lp }
    }

    /** Lay the bar out for a given progress — height, and every tab's width/padding/alpha together. */
    private fun applyProgress(p: Float) {
        ensureMeasured()
        setBarHeight(lerpI(restingH(), fannedH(), p))
        val pad = lerpI(0, dp(16), p)
        tabViews.forEach { (tab, col) ->
            val isFocus = tab == focused
            val target = fannedW[tab] ?: dp(84)
            val lp = col.layoutParams as LinearLayout.LayoutParams
            val w = if (isFocus) lerpI(circleW, target, p) else lerpI(0, target, p)
            if (lp.width != w) { lp.width = w; col.layoutParams = lp }
            if (col.paddingLeft != pad || col.paddingTop != dp(3)) col.setPadding(pad, dp(3), pad, dp(3))
            col.alpha = if (isFocus) 1f else p
            // Focus pill fades in only as the bar fans out, so the CONDENSED circle shows no darkening.
            // In light mode the dark pill is kept much fainter (~10%) so it doesn't look heavy on the
            // light frosted bar.
            if (isFocus) col.background?.alpha = ((if (light) 90 else 255) * p).toInt()
            col.visibility = if (!isFocus && p <= 0.001f) View.GONE else View.VISIBLE
            val label = col.getChildAt(1) as TextView
            val room = w - 2 * pad
            val textWidth = label.layoutParams.width.coerceAtLeast(1)
            val reveal = (room.toFloat() / textWidth).coerceIn(0f, 1f)
            label.scaleX = reveal
            label.scaleY = reveal
            label.alpha = ((p - .55f) / .45f).coerceIn(0f, 1f)
            label.visibility = if (p <= .001f) View.GONE else View.VISIBLE
        }
        onProgress(p)
    }

    /** Colours only (focus pill + blue tint) — independent of the open/close progress, so changing
     *  the focused tab while fanned just moves the pill, with no size change. */
    private fun applyAppearance() {
        val fg = if (light) 0xFF1C1C1E.toInt() else Color.WHITE   // non-focused icon/label tint
        tabViews.forEach { (tab, col) ->
            val isFocus = tab == focused
            // .mutate() so applyProgress can fade just this pill's alpha with the fan-out progress.
            col.background = if (isFocus) ResourcesCompat.getDrawable(resources, R.drawable.tab_focus_pill, null)?.mutate() else null
            val iconWrap = col.getChildAt(0) as FrameLayout
            (iconWrap.getChildAt(0) as ImageView).colorFilter = when {
                isFocus -> PorterDuffColorFilter(blue, PorterDuff.Mode.SRC_IN)
                light -> PorterDuffColorFilter(fg, PorterDuff.Mode.SRC_IN)
                else -> null
            }
            (col.getChildAt(1) as TextView).setTextColor(if (isFocus) blue else fg)
        }
    }

    private fun animateTo(target: Boolean) {
        val to = if (target) 1f else 0f
        if (animP == to && anim?.isRunning != true) { applyProgress(to); return }
        anim?.cancel()
        anim = ValueAnimator.ofFloat(animP, to).apply {
            duration = (280 * kotlin.math.abs(to - animP)).toLong().coerceAtLeast(80L)
            interpolator = ease
            var cancelled = false
            addUpdateListener { animP = it.animatedValue as Float; applyProgress(animP) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationCancel(a: Animator) { cancelled = true }
                // Don't snap to this animator's target if it was cancelled mid-flight (e.g. a quick
                // expand→collapse) — otherwise the bar pops to the stale end state for a frame.
                override fun onAnimationEnd(a: Animator) { if (!cancelled) { animP = to; applyProgress(to) } }
            })
            start()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        anim?.cancel()   // don't let a running animator retain this view after detach
    }

    // ---- public API ----

    /** Set which screen we're on and what happens when the user picks a different tab. */
    fun bind(current: Tab, onSelect: (Tab) -> Unit) {
        this.focused = current
        this.onSelect = onSelect
        expanded = false
        anim?.cancel(); animP = 0f
        applyAppearance(); applyProgress(0f)
    }

    /** Change the focused tab. While fanned this just moves the pill (no size change, no jump); while
     *  condensed it swaps which tab's circle is shown. */
    fun setFocus(tab: Tab) {
        focused = tab
        applyAppearance()
        if (anim?.isRunning != true) applyProgress(animP)
    }

    /** Jump straight to the fanned END STATE with the given focus — no animation. Used on arrival so a
     *  screen switch shows the open bar immediately, differing only in which tab is focused. */
    fun setExpandedInstant(focus: Tab) {
        focused = focus
        expanded = true
        anim?.cancel(); animP = 1f
        applyAppearance(); applyProgress(1f)
        onExpandChanged(true)
    }

    fun setBadge(tab: Tab, count: Int) {
        badges[tab]?.apply {
            if (count > 0) { text = if (count > 99) "99+" else count.toString(); visibility = View.VISIBLE }
            else visibility = View.GONE
        }
    }

    fun expand() {
        val was = expanded
        expanded = true
        applyAppearance()
        animateTo(true)
        if (!was) onExpandChanged(true)
    }

    fun collapse() {
        val was = expanded
        expanded = false
        applyAppearance()
        animateTo(false)
        if (was) onExpandChanged(false)
    }

    fun isExpanded() = expanded

    fun collapseIfExpanded() { if (expanded) collapse() }

    private fun onTabTap(tab: Tab) {
        if (!expanded) { expand(); return }
        if (tab == focused) { collapse(); return }
        onSelect(tab)
    }

    /** Taps anywhere in the (enlarged) box open the condensed bar, so a near-miss on the small circle
     *  still works. When fanned, taps fall through to the tab columns. */
    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!expanded) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> return true
                MotionEvent.ACTION_UP -> { expand(); return true }
            }
        }
        return super.onTouchEvent(ev)
    }
}
