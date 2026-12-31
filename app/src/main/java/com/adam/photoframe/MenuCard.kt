package com.adam.photoframe

import android.app.Activity
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.content.res.ResourcesCompat

/**
 * The frame's own glass dropdown, shared by every Library / Shared-Albums view so we never fall back
 * to a stock Android menu. It MATCHES the slideshow's Wi-Fi / duration morph exactly: a dark frosted
 * glass card that GROWS out of the [anchor] (pivoting at its top-right), with the same corner radius,
 * row treatment (leading check slot + 20sp regular label on a [menu_row] press highlight) and the
 * same 280ms decelerate motion — rather than a flat pop-down.
 */
object MenuCard {
    /**
     * Grow an already-built, already-measured [card] out of [anchor]'s footprint — the Frame's
     * toolbar->card morph, for custom cards (the photo-info card, the AirPlay picker) that can't use
     * [show]. Pins the card's top-right onto the anchor's top-right in the window, pivots there, scales
     * up from the anchor's size over 280ms while the anchor fades. Call from the card's `post`.
     * [card] must be a child of a MATCH_PARENT FrameLayout host.
     */
    fun growFromAnchor(card: View, anchor: View) {
        val host = card.parent as? ViewGroup ?: return
        val edge = (8 * card.resources.displayMetrics.density).toInt()
        val al = IntArray(2); anchor.getLocationInWindow(al)
        val hl = IntArray(2); host.getLocationInWindow(hl)
        val cw = card.width.coerceAtLeast(1); val ch = card.height.coerceAtLeast(1)
        (card.layoutParams as? FrameLayout.LayoutParams)?.let { lp ->
            lp.gravity = Gravity.TOP or Gravity.START
            lp.leftMargin = (al[0] - hl[0] + anchor.width - cw)
                .coerceIn(edge, (host.width - cw - edge).coerceAtLeast(edge))
            lp.topMargin = (al[1] - hl[1]).coerceAtLeast(edge)
            card.layoutParams = lp
        }
        card.pivotX = cw.toFloat(); card.pivotY = 0f
        card.scaleX = anchor.width.coerceAtLeast(1).toFloat() / cw
        card.scaleY = anchor.height.coerceAtLeast(1).toFloat() / ch
        card.alpha = 0f
        card.animate().scaleX(1f).scaleY(1f).alpha(1f)
            .setDuration(280).setInterpolator(DecelerateInterpolator(1.4f)).start()
        anchor.animate().alpha(0f).setDuration(160).start()
    }

    /** Reverse [growFromAnchor]: shrink [card] back into [anchor]'s footprint, fade the anchor back in,
     *  then run [onEnd] (typically remove the card/host). */
    fun shrinkToAnchor(card: View, anchor: View, onEnd: () -> Unit) {
        card.pivotX = card.width.coerceAtLeast(1).toFloat(); card.pivotY = 0f
        anchor.animate().alpha(1f).setDuration(200).start()
        card.animate()
            .scaleX(anchor.width.coerceAtLeast(1).toFloat() / card.width.coerceAtLeast(1))
            .scaleY(anchor.height.coerceAtLeast(1).toFloat() / card.height.coerceAtLeast(1))
            .alpha(0f).setDuration(180).setInterpolator(DecelerateInterpolator(1.4f))
            .withEndAction(onEnd).start()
    }

    /**
     * ONE menu check-row: `[check slot] [label]` on a `menu_row` press highlight, white 20sp regular.
     * The single definition of a menu row, shared by the browse-screen dropdowns ([show]) and the
     * Frame's live-glass choice morph (`SlideshowActivity.choiceRow`) so the two can never drift.
     */
    fun row(ctx: android.content.Context, label: String, checked: Boolean, light: Boolean = false, onTap: () -> Unit): View {
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val reg = try { ResourcesCompat.getFont(ctx, R.font.sf_pro_text_regular) } catch (_: Exception) { null }
        val fg = Theme.label(light)
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(14), dp(11), dp(16), dp(11))
            background = ContextCompat.getDrawable(ctx,
                if (light) R.drawable.menu_row_light else R.drawable.menu_row)
            isSoundEffectsEnabled = false
        }
        row.addView(ImageView(ctx).apply {
            if (checked) setImageResource(R.drawable.ic_check)
            imageTintList = android.content.res.ColorStateList.valueOf(fg)
        }, LinearLayout.LayoutParams(dp(24), dp(24)))
        row.addView(TextView(ctx).apply {
            text = label; setTextColor(fg); reg?.let { typeface = it }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f); includeFontPadding = false
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
        row.setOnClickListener { onTap() }
        return row
    }

    /** The menu heading: 15sp semibold at the card's standard title inset (white dark / near-black light). */
    fun titleView(ctx: android.content.Context, text: String, light: Boolean = false): TextView {
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val semi = try { ResourcesCompat.getFont(ctx, R.font.sf_pro_text_semibold) } catch (_: Exception) { null }
        return TextView(ctx).apply {
            this.text = text; setTextColor(Theme.label(light)); semi?.let { typeface = it }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(dp(18), dp(14), dp(18), dp(5))
        }
    }

    /**
     * A full-screen blurred snapshot of what's on screen right now, for the live liquid-metal glass to
     * refract (pass as [show]'s `backdrop`). The browse screens are static while a menu is open, so one
     * capture at open is enough. Returns null if the window isn't laid out yet.
     */
    fun captureBackdrop(activity: Activity): android.graphics.Bitmap? {
        val dv = activity.window?.decorView ?: return null
        val w = dv.width; val h = dv.height
        if (!Glass.supported || w <= 0 || h <= 0) return null
        return try {
            // Blur works at 80 px wide. Avoid a full-resolution window copy on the UI thread.
            val sw = minOf(160, w)
            val sh = (h * sw / w).coerceAtLeast(1)
            val src = android.graphics.Bitmap.createBitmap(sw, sh, android.graphics.Bitmap.Config.ARGB_8888)
            dv.draw(android.graphics.Canvas(src).apply { scale(sw.toFloat() / w, sh.toFloat() / h) })
            BlurUtil.blurredFill(src, w / 2, h / 2).also { src.recycle() }
        } catch (_: Exception) { null }
    }

    fun show(anchor: View, labels: List<String>, selected: Int = -1, widthDp: Int = 260, title: String? = null,
             light: Boolean = false, backdrop: android.graphics.Bitmap? = null, onPick: (Int) -> Unit) {
        val ctx = anchor.context
        val root = (ctx as? Activity)?.findViewById<ViewGroup>(android.R.id.content)
            ?: (anchor.rootView as? ViewGroup) ?: return
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val radius = dp(Theme.glassRadiusDp).toFloat()

        val host = FrameLayout(ctx)
        lateinit var dismiss: () -> Unit
        host.addView(View(ctx).apply { isSoundEffectsEnabled = false; setOnClickListener { dismiss() } },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        // Content column: the shared title + rows.
        val contentCol = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        title?.let {
            contentCol.addView(titleView(ctx, it, light), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        labels.forEachIndexed { i, label ->
            contentCol.addView(row(ctx, label, i == selected, light) { onPick(i); dismiss() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // Card: a frosted base fill + rim, with an optional LIVE liquid-metal glass layer that refracts
        // the [backdrop] (the same Glass.apply the Frame uses). Null backdrop → static frosted card.
        val glassLayer = if (backdrop != null) ImageView(ctx) else null
        val card = FrameLayout(ctx).apply {
            background = Glass.cardBg(radius, light, dp(1))   // canonical frosted card (Theme spec)
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, radius)
            }
            elevation = dp(16).toFloat()
            alpha = 0f
            glassLayer?.let { addView(it, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)) }
            addView(contentCol, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // Pin the card's TOP-RIGHT to the anchor's top-right so it grows OUT of the toolbar's footprint
        // (the whole pill becomes the card) — exactly like the Frame's openMorph.
        val al = IntArray(2); anchor.getLocationInWindow(al)
        val rl = IntArray(2); root.getLocationInWindow(rl)
        val ax = al[0] - rl[0]; val ay = al[1] - rl[1]
        val cardW = dp(widthDp)
        host.addView(card, FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = (ax + anchor.width - cardW).coerceIn(dp(8), (root.width - cardW - dp(8)).coerceAtLeast(dp(8)))
            topMargin = ay
        })
        root.addView(host, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        val ease = DecelerateInterpolator(1.4f)
        dismiss = {
            // Shrink back into the toolbar's footprint and fade the toolbar back in — the morph reversed.
            anchor.animate().alpha(1f).setDuration(200).start()
            card.animate().scaleX(anchor.width.coerceAtLeast(1).toFloat() / card.width.coerceAtLeast(1))
                .scaleY(anchor.height.coerceAtLeast(1).toFloat() / card.height.coerceAtLeast(1))
                .alpha(0f).setDuration(180).setInterpolator(ease)
                .withEndAction { (host.parent as? ViewGroup)?.removeView(host) }.start()
        }
        // Grow out of the toolbar (scale up from its footprint, top-right pivot) while the toolbar fades
        // out — the toolbar becomes the card. The glass refracts the backdrop at full size, then scales.
        card.post {
            glassLayer?.let { Glass.apply(it, backdrop, radius) }
            card.pivotX = card.width.toFloat(); card.pivotY = 0f
            card.scaleX = anchor.width.coerceAtLeast(1).toFloat() / card.width.coerceAtLeast(1)
            card.scaleY = anchor.height.coerceAtLeast(1).toFloat() / card.height.coerceAtLeast(1)
            card.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(280).setInterpolator(ease).start()
            anchor.animate().alpha(0f).setDuration(160).start()
        }
    }
}
