package com.adam.photoframe

import android.widget.LinearLayout

/**
 * Settings-as-data: a screen is a list of [SettingsSection]s, each a list of [Setting]s. The renderer
 * (`SettingsActivity.renderSettings`) turns these into the iOS-style grouped UI — adding a setting is a
 * new entry in `buildSections()`, not a new block of view code. Every common row type (toggle, choice,
 * slider, time, action) persists LIVE through its `set` lambda the moment the user changes it; the two
 * free-text fields (weather location, local folders) are the only deferred writes and stay as [Custom]
 * items committed in `save()`. See docs/toolbar-system.md for how this sits beside the chrome system.
 */
sealed class Setting {
    /** A labelled iOS switch. */
    data class Toggle(val label: String, val get: () -> Boolean, val set: (Boolean) -> Unit) : Setting()

    /** A labelled value row that opens the shared glass MenuCard with [options]; value is an index. */
    data class Choice(
        val label: String,
        val options: List<String>,
        val get: () -> Int,
        val set: (Int) -> Unit,
    ) : Setting()

    /** A labelled 0..[max] slider that fires [set] live as it is dragged. */
    data class Slider(val label: String, val get: () -> Int, val max: Int, val set: (Int) -> Unit) : Setting()

    /** A labelled time row (hour, minute) that opens a time picker. */
    data class TimePick(
        val label: String,
        val get: () -> Pair<Int, Int>,
        val set: (Int, Int) -> Unit,
    ) : Setting()

    /** A full-width ghost button (not inside a group). [tint] null = default label color. */
    data class Action(val label: String, val tint: Int? = null, val onClick: () -> Unit) : Setting()

    /** Escape hatch for composite/async rows (text fields, storage, update, AirPlay) that build
     *  themselves into the group and manage their own persistence. */
    class Custom(val build: (LinearLayout) -> Unit) : Setting()
}

/**
 * One grouped section. [header] and [footnote] are optional; group rows (everything but [Setting.Action])
 * render inside a single rounded group, and any [Setting.Action]s render as standalone buttons below it.
 */
data class SettingsSection(
    val header: String? = null,
    val footnote: String? = null,
    val items: List<Setting>,
)
