package com.adam.photoframe

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.annotation.DrawableRes

/**
 * The app's one capsule toolbar: a horizontal row of glass icon buttons (the "unified toolbar" the
 * Frame tab established). It OWNS the glass treatment — the frosted capsule fill plus the rim glow —
 * so no screen hand-sets `Glass.capsule(...)` + `GlassEdgeDrawable` on its own LinearLayout, and every
 * toolbar stays identical. Use it in XML as the container around `ImageView` buttons, or build one in
 * code with [addIcon]. Set [light] for the browse screens that follow the light/dark toggle; leave it
 * false (the default) for the always-dark full-screen viewers.
 *
 * Adding an icon is a one-place change: drop an `ImageView` child in the XML, or call [addIcon].
 *
 * NOTE: the Frame tab's top-right toolbar is the one exception — it uses LIVE AGSL refraction
 * (`Glass.apply`) over the moving slideshow plus the tab-fan scaling, so it stays bespoke in
 * `SlideshowActivity`. This component is the STATIC-glass standard for every other screen; see
 * `docs/toolbar-system.md`.
 */
class GlassToolbar @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null)
    : LinearLayout(context, attrs) {

    private val d = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    /** Radius of the capsule; 22dp matches the Frame/viewer toolbars. */
    var radiusDp: Int = 22
        set(v) { field = v; applyGlass() }

    /** Light mode: a light frosted capsule with its own rim (no bright edge glow). */
    var light: Boolean = false
        set(v) { field = v; applyGlass() }

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        applyGlass()
    }

    private fun applyGlass() {
        background = Glass.capsule(dp(radiusDp).toFloat(), light)
        foreground = if (light) null else GlassEdgeDrawable(d, -1f, 0.5f)
    }

    /** Add a 44dp round-tap icon button; returns it so the caller can tint it or wire its click. */
    fun addIcon(@DrawableRes icon: Int, contentDescription: String? = null, onClick: (() -> Unit)? = null): ImageView {
        val iv = ImageView(context).apply {
            setImageResource(icon)
            scaleType = ImageView.ScaleType.CENTER
            setPadding(dp(11), dp(11), dp(11), dp(11))
            isSoundEffectsEnabled = false
            if (contentDescription != null) this.contentDescription = contentDescription
            if (onClick != null) setOnClickListener { onClick() }
        }
        addView(iv, LayoutParams(dp(44), dp(44)))
        return iv
    }
}
