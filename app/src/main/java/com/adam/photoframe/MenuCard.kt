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
     * ONE menu check-row: `[check slot] [label]` on a `menu_row` press highlight, white 20sp regular.
     * The single definition of a menu row, shared by the browse-screen dropdowns ([show]) and the
     * Frame's live-glass choice morph (`SlideshowActivity.choiceRow`) so the two can never drift.
     */
    fun row(ctx: android.content.Context, label: String, checked: Boolean, onTap: () -> Unit): View {
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val reg = try { ResourcesCompat.getFont(ctx, R.font.sf_pro_text_regular) } catch (_: Exception) { null }
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(16), dp(11))
            background = ContextCompat.getDrawable(ctx, R.drawable.menu_row)
            isSoundEffectsEnabled = false
        }
        row.addView(ImageView(ctx).apply {
            if (checked) setImageResource(R.drawable.ic_check)
            imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        }, LinearLayout.LayoutParams(dp(24), dp(24)))
        row.addView(TextView(ctx).apply {
            text = label; setTextColor(Color.WHITE); reg?.let { typeface = it }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f); includeFontPadding = false
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
        row.setOnClickListener { onTap() }
        return row
    }

    /** The menu heading: white 20sp semibold at the card's standard title inset. Shared with the Frame. */
    fun titleView(ctx: android.content.Context, text: String): TextView {
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val semi = try { ResourcesCompat.getFont(ctx, R.font.sf_pro_text_semibold) } catch (_: Exception) { null }
        return TextView(ctx).apply {
            this.text = text; setTextColor(Color.WHITE); semi?.let { typeface = it }
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(dp(18), dp(14), dp(18), dp(6))
        }
    }

    fun show(anchor: View, labels: List<String>, selected: Int = -1, widthDp: Int = 260, title: String? = null, onPick: (Int) -> Unit) {
        val ctx = anchor.context
        val root = (ctx as? Activity)?.findViewById<ViewGroup>(android.R.id.content)
            ?: (anchor.rootView as? ViewGroup) ?: return
        val d = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        val radius = dp(22).toFloat()

        // Card: same frosted-glass fill + rim + radius as the slideshow morph card.
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(0xF21F1F22.toInt()); cornerRadius = radius
                setStroke(dp(1).coerceAtLeast(1), 0x26FFFFFF)
            }
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, radius)
            }
            elevation = dp(16).toFloat()
            // No outer padding: rows run edge-to-edge (clipped to the rounded card) exactly like the
            // Frame's morph card, so the row inset matches everywhere.
            alpha = 0f
        }

        val host = FrameLayout(ctx)
        lateinit var dismiss: () -> Unit
        host.addView(View(ctx).apply { setOnClickListener { dismiss() } },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))

        title?.let {
            card.addView(titleView(ctx, it), LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        labels.forEachIndexed { i, label ->
            card.addView(row(ctx, label, i == selected) { onPick(i); dismiss() },
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // Position the card just below the anchor with its right edge aligned to the anchor's.
        val al = IntArray(2); anchor.getLocationInWindow(al)
        val rl = IntArray(2); root.getLocationInWindow(rl)
        val ax = al[0] - rl[0]; val ay = al[1] - rl[1]
        val cardW = dp(widthDp)
        // Pin the card's TOP-RIGHT to the anchor's top-right (not below it) so it grows out of the
        // toolbar itself — the toolbar's footprint becomes the card — exactly like the Frame's morph.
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
        // Grow out of the toolbar (scale up from its footprint, top-right pivot) while the toolbar
        // fades out — the toolbar becomes the card, exactly like the slideshow's openMorph.
        card.post {
            card.pivotX = card.width.toFloat(); card.pivotY = 0f
            card.scaleX = anchor.width.coerceAtLeast(1).toFloat() / card.width.coerceAtLeast(1)
            card.scaleY = anchor.height.coerceAtLeast(1).toFloat() / card.height.coerceAtLeast(1)
            card.animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(280).setInterpolator(ease).start()
            anchor.animate().alpha(0f).setDuration(160).start()
        }
    }
}
