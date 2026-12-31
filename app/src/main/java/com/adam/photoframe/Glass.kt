package com.adam.photoframe

import android.graphics.Bitmap
import android.graphics.RenderEffect
import android.graphics.RuntimeShader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Build
import android.widget.ImageView
import androidx.annotation.RequiresApi

/**
 * Apple-style "Liquid Glass" chrome, built on native Android graphics (no deps):
 *   - the backdrop (a blurred screenshot) is drawn as the panel's own content,
 *   - an AGSL runtime shader refracts it near the rounded edges, adds a specular
 *     sheen + bright rim, tints it for legibility, and clips to a rounded rect.
 *
 * AGSL RuntimeShader needs API 33 (Tiramisu); the onn frame is Android 13, so it
 * runs there. Older frames fall back to a translucent rounded tint.
 */
object Glass {

    internal const val SRC = """
        uniform shader content;
        uniform float2 iSize;
        uniform float iRadius;
        uniform float iRefract;
        uniform float iTint;
        uniform float iLight;
        uniform float iOpacity;

        float roundedDist(float2 p) {
            float2 q = abs(p - iSize * 0.5) - (iSize * 0.5 - iRadius);
            return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - iRadius;
        }

        half4 main(float2 p) {
            float d = roundedDist(p);                       // <0 inside
            // Refraction: bend the backdrop inward near the edges, like thick glass.
            float depth = clamp(-d / max(iRadius, 1.0), 0.0, 1.0);
            float2 dir = (iSize * 0.5 - p) / (length(iSize * 0.5 - p) + 1e-3);
            float disp = (1.0 - smoothstep(0.0, 1.0, depth)) * iRefract;
            half4 col = content.eval(p + dir * disp);

            // Frosted tint: darken slightly for white-text legibility, with a faint lift
            // so the capsule still reads as its own panel over dark letterbox corners.
            col.rgb = mix(col.rgb, half3(0.09, 0.09, 0.11), iTint);
            col.rgb += half3(0.02);

            // Specular: soft sheen falling from the top edge.
            float sheen = smoothstep(iSize.y * 0.6, 0.0, p.y) * iLight;
            col.rgb += half3(sheen);

            // Gentle glass rim right at the edge.
            float rim = (1.0 - smoothstep(0.0, 2.0, abs(d))) * iLight * 1.8;
            col.rgb += half3(rim);

            // Rounded-rect alpha (anti-aliased) + an overall glass opacity (<1 lets the live
            // content behind show through a little, for a real liquid-glass translucency),
            // premultiplied.
            float aa = (1.0 - smoothstep(-1.0, 1.0, d)) * iOpacity;
            col.a *= aa;
            col.rgb *= aa;
            return col;
        }
    """

    val supported: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU

    /**
     * Turn [panel] into a glass surface over [backdrop] (a full-screen blurred
     * bitmap in screen pixels). Uses the panel's on-screen position to sample the
     * region behind it. Call once the panel is laid out and visible.
     */
    fun apply(panel: ImageView, backdrop: Bitmap?, radiusPx: Float, tint: Float = 0.30f, light: Float = 0.18f, opacity: Float = 0.9f) {
        if (!supported || backdrop == null) { fallback(panel, radiusPx); return }
        panel.post { if (panel.isAttachedToWindow && !backdrop.isRecycled) applyNow(panel, backdrop, radiusPx, tint, light, opacity) }
    }

    @RequiresApi(Build.VERSION_CODES.TIRAMISU)
    private fun applyNow(panel: ImageView, backdrop: Bitmap, radiusPx: Float, tint: Float, light: Float, opacity: Float) {
        val vw = panel.width; val vh = panel.height
        if (vw <= 0 || vh <= 0) return
        val loc = IntArray(2); panel.getLocationOnScreen(loc)
        // Dialogs and popups report screen coordinates even for a downsampled backdrop.
        val display = panel.resources.displayMetrics
        val sx = backdrop.width.toFloat() / display.widthPixels.coerceAtLeast(1)
        val sy = backdrop.height.toFloat() / display.heightPixels.coerceAtLeast(1)
        val x = (loc[0] * sx).toInt().coerceIn(0, backdrop.width - 1)
        val y = (loc[1] * sy).toInt().coerceIn(0, backdrop.height - 1)
        val cw = (vw * sx).toInt().coerceIn(1, backdrop.width - x)
        val ch = (vh * sy).toInt().coerceIn(1, backdrop.height - y)
        val crop = try { Bitmap.createBitmap(backdrop, x, y, cw, ch) } catch (_: Exception) { return }
        panel.scaleType = ImageView.ScaleType.FIT_XY
        panel.background = null
        panel.setImageBitmap(crop)
        val sh = RuntimeShader(SRC).apply {
            setFloatUniform("iSize", vw.toFloat(), vh.toFloat())
            setFloatUniform("iRadius", radiusPx)
            setFloatUniform("iRefract", 18f)
            setFloatUniform("iTint", tint)
            setFloatUniform("iLight", light)
            setFloatUniform("iOpacity", opacity.coerceIn(0f, 1f))
        }
        panel.setRenderEffect(RenderEffect.createRuntimeShaderEffect(sh, "content"))
    }

    private fun fallback(panel: ImageView, radiusPx: Float) {
        if (Build.VERSION.SDK_INT >= 31) panel.setRenderEffect(null)
        panel.setImageDrawable(null)
        panel.background = GradientDrawable().apply {
            setColor(0x59101014)                 // translucent dark
            cornerRadius = radiusPx
            setStroke((radiusPx * 0.06f).coerceAtLeast(1f).toInt(), 0x33FFFFFF)
        }
    }

    /**
     * A synthesized liquid-glass background for chrome that has NO photo backdrop to refract
     * (e.g. the Settings screen, or a solid-colour surface): a frosted dark fill, a bright edge
     * rim, and a soft top sheen, so it reads like the app's real glass even without live content
     * behind it. [radiusPx] is the corner radius (use half the height for a capsule). Keeps a dark
     * fill so white text/icons stay legible over both light and dark backgrounds.
     */
    fun glow(radiusPx: Float, light: Boolean = false): Drawable {
        // iOS-27 "Liquid Glass" recipe, translated from the kit's --ios-glass-shadow token:
        //   inset 0 0 0 .5px white/.55         → the bright rim (dark mode)
        //   inset 1.5px 1.5px 1px -1px white/.95 → the top catch-light (the sheen, brightest at top)
        //   0 0 0 .5px black/.06               → the thin dark edge outline
        //   0 6px 22px black/.10               → the drop shadow (set as View elevation at call sites)
        // Synthesized here for chrome with no live backdrop to refract; the fill stays opaque enough
        // for legibility over a flat surface while still reading as glass.
        if (light) {
            val fill = GradientDrawable().apply {
                setColor(0xF0FFFFFF.toInt())                   // frosted light (kit light glass)
                cornerRadius = radiusPx
                setStroke(1, 0x14000000)                       // thin dark edge (kit black/.06)
            }
            val sheen = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x77FFFFFF, 0x22FFFFFF, 0x00FFFFFF)  // bright top catch-light
            ).apply { cornerRadius = radiusPx }
            return LayerDrawable(arrayOf(fill, sheen)).apply { setLayerInset(1, 1, 1, 1, 1) }
        }
        val fill = GradientDrawable().apply {
            setColor(0xBC191B21.toInt())                       // frosted dark (kit rgb(30 30 32/.58))
            cornerRadius = radiusPx
            setStroke(1, 0x8CFFFFFF.toInt())                   // bright glass rim (kit white/.55)
        }
        val sheen = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(0x39FFFFFF, 0x0CFFFFFF, 0x00FFFFFF)     // specular catch-light fading down
        ).apply { cornerRadius = radiusPx }
        return LayerDrawable(arrayOf(fill, sheen)).apply {
            setLayerInset(1, 1, 1, 1, 1)                       // keep the rim crisp under the sheen
        }
    }

    /**
     * The canonical frosted dropdown/card background: [Theme.glassCardFill] + a 1dp [Theme.glassCardRim]
     * hairline at [radiusPx]. The single source for every morph card — the Frame's Wi-Fi/menu morph,
     * [MenuCard], the viewer info card and the AirPlay picker — so their material never drifts.
     */
    fun cardBg(radiusPx: Float, light: Boolean, strokePx: Int = 1): Drawable = GradientDrawable().apply {
        setColor(Theme.glassCardFill(light)); cornerRadius = radiusPx
        setStroke(strokePx.coerceAtLeast(1), Theme.glassCardRim(light))
    }

    /** Apply the canonical frosted card to [view]: [cardBg] fill/rim at [Theme.glassRadiusDp] plus the
     *  standard lift and a rounded clip/shadow outline — for custom cards (info, AirPlay) that aren't
     *  built by [MenuCard] but must look identical to the morph they grow out of. */
    fun frostCard(view: android.view.View, light: Boolean) {
        val d = view.resources.displayMetrics.density
        val r = Theme.glassRadiusDp * d
        view.background = cardBg(r, light, d.toInt())
        view.elevation = Theme.glassElevationDp * d
        view.clipToOutline = true
        view.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(v: android.view.View, o: android.graphics.Outline) =
                o.setRoundRect(0, 0, v.width, v.height, r)
        }
    }

    /**
     * A round glass background for a chrome button sitting over a photo (no live refraction): a
     * frosted dark (or, in light mode, frosted light) circle with a thin rim. Pair with a white (dark
     * mode) or near-black (light mode) icon tint. Mirrors drawable/circle_glass but theme-aware.
     */
    fun circle(light: Boolean): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        if (light) { colors = intArrayOf(0xFAFFFFFF.toInt(), 0xD8EFF1F6.toInt()); setStroke(1, 0x19000000) }
        else { colors = intArrayOf(0xAD454A53.toInt(), 0xAF181A21.toInt()); setStroke(1, 0x52FFFFFF) }
    }

    /** A capsule (pill) glass background for a multi-button chrome toolbar over a photo. */
    fun capsule(radiusPx: Float, light: Boolean): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        if (light) { colors = intArrayOf(0xFAFFFFFF.toInt(), 0xD8EFF1F6.toInt()); setStroke(1, 0x19000000) }
        else { colors = intArrayOf(0xAD454A53.toInt(), 0xAF181A21.toInt()); setStroke(1, 0x52FFFFFF) }
    }

    /**
     * A true-PILL glass fill for a wider-than-tall TEXT button (Select, Hide/Show, Close) over a
     * photo. The large radius renders as a pill at any button height — unlike [circle] / [circle_glass]
     * (an oval), which only reads as a circle on a square view and stretches into an ellipse here.
     */
    fun pill(light: Boolean): android.graphics.drawable.Drawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 1000f                                   // >= half-height ⇒ pill at any size
        if (light) { colors = intArrayOf(0xFAFFFFFF.toInt(), 0xD8EFF1F6.toInt()); setStroke(1, 0x19000000) }
        else { setColor(0xD91C1C1E.toInt()); setStroke(1, 0x26FFFFFF) }
    }

    /**
     * Apply the canonical text-pill treatment to [view] in one call: a pill glass fill plus the pill
     * rim glow over a photo (dark mode). In light mode the light fill carries its own rim, so the
     * bright [GlassEdgeDrawable] glow is dropped — matching how the round icon buttons theme. Use this
     * for every glass TEXT button so the shape/fill/glow never drift apart again.
     */
    /** Neutral material for controls over moving media. Only the edge catches light. */
    fun stableSurface(radius: Float, light: Boolean = false): GradientDrawable = GradientDrawable().apply {
        cornerRadius = radius
        colors = if (light) intArrayOf(0xffffffff.toInt(), 0xfff4f5f8.toInt())
            else intArrayOf(0xff393b40.toInt(), 0xff292b30.toInt())
        setStroke(1, if (light) 0x19000000 else 0x38ffffff)
    }

    fun closeControl(view: android.view.View, light: Boolean) {
        val d = view.resources.displayMetrics.density
        view.minimumHeight = (48 * d).toInt()
        val material = stableSurface(32 * d, light)
        view.background = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(if (light) 0x15000000 else 0x22ffffff), material, null)
        view.foreground = GlassEdgeDrawable(d, -1f, if (light) .9f else .45f)
        view.elevation = d * 3
    }

    fun glassPill(view: android.view.View, light: Boolean) {
        view.background = pill(light)
        view.foreground = if (light) null
            else GlassEdgeDrawable(view.resources.displayMetrics.density, -1f, 0.5f)
        liftGlass(view)
    }

    /** The kit's glass drop shadow (--ios-glass-shadow's 0 6px 22px rgb(0 0 0 / .10)) as native view
     *  elevation, so floating chrome lifts off the photo behind it like real iOS Liquid Glass. */
    private fun liftGlass(view: android.view.View) {
        val d = view.resources.displayMetrics.density
        view.elevation = d * 7f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            view.outlineSpotShadowColor = 0x33000000
            view.outlineAmbientShadowColor = 0x1A000000
        }
    }

    /**
     * The canonical treatment for a SQUARE round icon button (back, filter, viewer back): a circle
     * glass fill plus the pill rim glow over a photo (dark); in light mode the light circle carries its
     * own rim so the bright glow is dropped. Use this everywhere instead of hand-setting circle_glass +
     * GlassEdgeDrawable, so round buttons stay consistent. Pair with [glassPill] (text buttons) and
     * [GlassToolbar] (capsule toolbars).
     */
    fun glassCircle(view: android.view.View, light: Boolean) {
        view.background = circle(light)
        view.foreground = if (light) null
            else GlassEdgeDrawable(view.resources.displayMetrics.density, -1f, 0.5f)
        liftGlass(view)
    }
}
