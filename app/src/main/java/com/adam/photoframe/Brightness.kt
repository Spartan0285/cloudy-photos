package com.adam.photoframe

import android.app.Activity

/**
 * Frame brightness, applied as the activity window's own brightness (0..1). The frame is always
 * our app in the foreground, so the window brightness IS the screen brightness — and it needs no
 * WRITE_SETTINGS permission. Persisted in [Prefs.brightness] and re-applied on every screen.
 */
object Brightness {
    /** Never let the frame go fully black — keep a readable floor. */
    const val MIN = 0.06f

    fun clamp(v: Float) = v.coerceIn(MIN, 1f)

    fun apply(activity: Activity, level: Float) {
        val lp = activity.window.attributes
        lp.screenBrightness = clamp(level)
        activity.window.attributes = lp
    }

    fun apply(activity: Activity, prefs: Prefs) = apply(activity, prefs.brightness)
}
