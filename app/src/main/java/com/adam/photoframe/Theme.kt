package com.adam.photoframe

import android.graphics.Color

/**
 * Shared light/dark palette for the Library, Shared Albums, album detail and the full-screen
 * photo viewer, driven by the manual `prefs.lightMode` toggle (the same values the Settings
 * screen uses). The always-on slideshow deliberately stays dark regardless of this, so photos
 * pop — only the browse/manage surfaces follow the toggle.
 */
object Theme {
    /** Screen background. */
    fun bg(light: Boolean) = if (light) 0xFFF2F2F7.toInt() else Color.BLACK
    /** Grouped card / row background. */
    fun card(light: Boolean) = if (light) 0xFFFFFFFF.toInt() else 0xFF1C1C1E.toInt()
    /** Primary text / icon tint. */
    fun label(light: Boolean) = if (light) Color.BLACK else Color.WHITE
    /** Secondary text. */
    fun subtle(light: Boolean) = 0xFF8E8E93.toInt()
    /** Hairline separators. */
    fun separator(light: Boolean) = if (light) 0x1A000000 else 0x1AFFFFFF
    /** Icon / glyph tint for chrome that sits on themed glass (near-black in light, white in dark). */
    fun icon(light: Boolean) = if (light) 0xFF1C1C1E.toInt() else Color.WHITE

    // ---- Canonical liquid-glass dropdown/card spec (the single source for every morph card:
    //      the Frame's Wi-Fi/menu morph, the viewer info card and the AirPlay picker). ----
    /** Frosted glass card fill — semi-transparent, sits over a photo/backdrop. */
    fun glassCardFill(light: Boolean) = if (light) 0xF2FFFFFF.toInt() else 0xF21C1C1E.toInt()
    /** Glass card rim — a 1dp hairline. */
    fun glassCardRim(light: Boolean) = if (light) 0x1A000000 else 0x26FFFFFF
    /** Card corner radius (dp). */
    const val glassRadiusDp = 22
    /** Card lift / drop-shadow (dp). */
    const val glassElevationDp = 16
    /** Active / AirPlay accent (iOS-27 blue) — the one source for the casting highlight. */
    val accent = 0xFF0091FF.toInt()
}
