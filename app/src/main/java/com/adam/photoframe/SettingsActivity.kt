package com.adam.photoframe

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PorterDuff
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import com.adam.photoframe.databinding.ActivitySettingsBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class SettingsActivity : AppCompatActivity() {

    companion object {
        /** When true, open scrolled to the Slideshow section (from the duration/transition dropdowns). */
        const val EXTRA_SCROLL_SLIDESHOW = "scroll_slideshow"
    }

    private var slideshowHeader: View? = null
    private lateinit var settingsBar: LinearLayout   // large-title bar (fades out on scroll)
    private var headerFadeDist = 1                    // scroll distance over which title collapses

    private lateinit var b: ActivitySettingsBinding
    private lateinit var prefs: Prefs

    private val light get() = prefs.lightMode
    private val BG get() = if (light) 0xFFF2F2F7.toInt() else Color.BLACK
    private val GROUP get() = if (light) 0xFFFFFFFF.toInt() else 0xFF1C1C1E.toInt()
    private val DIVIDER get() = if (light) 0xFFC6C6C8.toInt() else 0xFF38383A.toInt()
    private val LABEL get() = if (light) 0xFF000000.toInt() else Color.WHITE
    private val VALUE get() = if (light) 0xFF8E8E93.toInt() else 0xFF8E8E93.toInt()
    private val HEADER get() = if (light) 0xFF6D6D72.toInt() else 0xFF8E8E93.toInt()
    // Accents from the iOS-27 kit tokens (--ios-blue / --ios-red / --ios-green).
    private val BLUE get() = if (light) 0xFF0088FF.toInt() else 0xFF0091FF.toInt()
    private val GREEN = 0xFF34C759.toInt()
    private val RED get() = if (light) 0xFFFF383C.toInt() else 0xFFFF383C.toInt()

    private lateinit var tfReg: Typeface
    private lateinit var tfMed: Typeface
    private lateinit var tfSemi: Typeface
    private lateinit var tfDispSemi: Typeface
    private lateinit var tfBold: Typeface

    private val slideLabels = listOf("5 seconds", "10 seconds", "15 seconds", "30 seconds", "45 seconds",
        "1 minute", "2 minutes", "5 minutes", "10 minutes", "30 minutes", "1 hour")
    private val slideSecs = listOf(5, 10, 15, 30, 45, 60, 120, 300, 600, 1800, 3600)
    private val transitionLabels = listOf("Ken Burns + Fade", "Crossfade", "Dissolve", "Slide", "None")
    private val clockPosLabels = listOf("Top center", "Top left", "Top right", "Center", "Bottom left", "Bottom right")

    // The only deferred writes: free-text fields committed in save() (everything else persists live).
    private lateinit var receiverNameEt: EditText
    private lateinit var placeEt: EditText
    // Curated US zones (the frame is a US gift: weather is a US zip, units are °F). "" = follow device.
    private val tzIds = listOf("", "America/New_York", "America/Chicago", "America/Denver",
        "America/Phoenix", "America/Los_Angeles", "America/Anchorage", "Pacific/Honolulu")
    private val tzLabels = listOf("Device default", "Eastern", "Central", "Mountain",
        "Arizona (no DST)", "Pacific", "Alaska", "Hawaii")
    private lateinit var localEt: EditText
    private lateinit var albumRow: LinearLayout
    private lateinit var updateLabel: TextView
    private lateinit var updateSub: TextView
    private lateinit var updateBadge: TextView
    private var updateBusy = false
    private lateinit var storageSub: TextView

    private val d get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private fun coverDir() = File(cacheDir, "albumcovers")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySettingsBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        Brightness.apply(this, prefs)
        tfReg = ResourcesCompat.getFont(this, R.font.sf_pro_text_regular)!!
        tfMed = ResourcesCompat.getFont(this, R.font.sf_pro_text_medium)!!
        tfSemi = ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold)!!
        tfDispSemi = ResourcesCompat.getFont(this, R.font.sf_pro_display_semibold)!!
        tfBold = ResourcesCompat.getFont(this, R.font.sf_pro_display_bold)!!
        buildUi()
        buildTopHeader()
        b.root.silenceTapSounds()
        b.scroll.setOnScrollChangeListener { _, _, y, _, _ -> onSettingsScroll(y) }
        val scrollToSlideshow = intent.getBooleanExtra(EXTRA_SCROLL_SLIDESHOW, false)
        b.scroll.post {
            headerFadeDist = settingsBar.height.coerceAtLeast(dp(40))
            if (scrollToSlideshow) slideshowHeader?.let { b.scroll.scrollTo(0, (it.top - dp(16)).coerceAtLeast(0)) }
            onSettingsScroll(b.scroll.scrollY)   // set initial crossfade state
        }
        autoCheckForUpdate()
    }

    /** Quietly check GitHub whenever Settings opens, so the row and badge reflect reality right
     *  away (bypasses the 6-hour background throttle). No toast — unlike a manual tap. */
    private fun autoCheckForUpdate() {
        if (updateBusy) return
        updateBusy = true
        if (prefs.pendingUpdateVersion.isEmpty()) { updateSub.text = "Checking\u2026"; updateSub.visibility = View.VISIBLE }
        lifecycleScope.launch {
            val result = UpdateManager.check(this@SettingsActivity, prefs)
            updateBusy = false
            refreshUpdateRow()
            if (result == null && prefs.pendingUpdateVersion.isEmpty()) updateSub.text = "Check unavailable"
        }
    }

    // ---------------- iOS large-title collapse ----------------

    /** A liquid-glass "Close" pill (the app's translucent-tint glass fallback, which Settings uses
     *  since there's no photo backdrop to refract): frosted dark fill, hairline rim, white text. */
    private fun closePill() = TextView(this).apply {
        text = "Close"; setTextColor(if (light) Color.BLACK else Color.WHITE); typeface = tfSemi
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); includeFontPadding = false
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(8), dp(18), dp(8))
        minimumHeight = dp(48)
        background = Glass.glow(dp(24).toFloat(), light)   // frosted fill + rim + sheen (theme-aware)
        isClickable = true; isSoundEffectsEnabled = false
        setOnClickListener { save() }
    }

    /** Builds the fixed compact header: translucent bar (rows show through), centered "Settings" at
     *  row-text size, and a Close pill — all starting hidden, faded in by [onSettingsScroll]. */
    private fun buildTopHeader() {
        val h = b.topHeader
        h.setBackgroundColor(if (light) 0xCCF2F2F7.toInt() else 0xCC000000.toInt())
        // Fixed-height bar with NO vertical padding: the title and pill are centered within the
        // full height by gravity, and the bottom hairline sits at the true bottom edge. (Using
        // bottom padding instead would push the Gravity.BOTTOM hairline up into the padding, so the
        // visible divider would land above the pill and the pill would look jammed at the bottom.)
        val barHeight = dp(68)               // comfortably tall; pill (36px) gets even room each side
        h.layoutParams = h.layoutParams.apply { height = barHeight }
        h.setPadding(0, 0, 0, 0)
        h.addView(TextView(this).apply {
            text = "Settings"; setTextColor(LABEL); typeface = tfSemi
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); includeFontPadding = false
            gravity = Gravity.CENTER
        }, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.CENTER))
        h.addView(closePill(), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT,
            Gravity.CENTER_VERTICAL or Gravity.END).apply { marginEnd = dp(16) })
        // Hairline separator along the true bottom edge, like an iOS nav bar when scrolled.
        h.addView(View(this).apply { setBackgroundColor(if (light) 0x1A000000 else 0x24FFFFFF) },
            FrameLayout.LayoutParams(MATCH_PARENT, Math.max(1, dp(1)), Gravity.BOTTOM))
        h.alpha = 0f
        h.visibility = View.GONE
    }

    /** Crossfade the large-title bar out and the compact header in as the list scrolls. */
    private fun onSettingsScroll(y: Int) {
        val f = (y.toFloat() / headerFadeDist).coerceIn(0f, 1f)
        settingsBar.alpha = 1f - f
        b.topHeader.alpha = f
        b.topHeader.visibility = if (f <= 0.001f) View.GONE else View.VISIBLE
    }

    // ---------------- UI construction ----------------

    private fun buildUi() {
        val c = b.content
        b.root.setBackgroundColor(BG)
        // Let the cards' elevation shadows spill past the scroll content instead of being clipped.
        c.clipChildren = false; c.clipToPadding = false
        b.scroll.clipChildren = false; b.scroll.clipToPadding = false

        // Top bar: large title + Close (both fade out as the compact header fades in).
        settingsBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(16), dp(6))
        }
        settingsBar.addView(TextView(this).apply {
            text = "Settings"; setTextColor(LABEL); typeface = tfBold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f); letterSpacing = -0.02f
            includeFontPadding = false
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        settingsBar.addView(closePill(), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        c.addView(settingsBar)

        // (Albums live in the tap-to-open Gallery now, not here.)

        // Settings-as-data: the whole screen is declared in buildSections() and drawn by
        // renderSettings(). Adding a setting is a new entry there, not a new block of view code.
        renderSettings(c, buildSections())
    }

    /** The entire Settings screen, as data. Common rows persist LIVE through their set lambda the
     *  moment they change; the two free-text fields stay deferred (committed in save()). */
    private fun buildSections(): List<SettingsSection> {
        val am = getSystemService(android.content.Context.AUDIO_SERVICE) as android.media.AudioManager
        val musicStream = android.media.AudioManager.STREAM_MUSIC
        return listOf(
            SettingsSection("Appearance",
                "Light mode themes Settings and the Library. The slideshow stays dark so photos pop.",
                listOf(Setting.Toggle("Light mode", { prefs.lightMode }) {
                    if (it != prefs.lightMode) { prefs.lightMode = it; recreate() }
                })),
            SettingsSection("Slideshow",
                "A photo\u2019s reactions from your shared albums drift in over it when the slide duration is over 10 seconds.",
                listOf(
                    Setting.Choice("Duration", slideLabels, { nearestDurationIndex() }) { prefs.slideSeconds = slideSecs.getOrElse(it) { 8 } },
                    Setting.Choice("Transition", transitionLabels, { prefs.transition }) { prefs.transition = it },
                    Setting.Toggle("Shuffle order", { prefs.shuffle }) { prefs.shuffle = it },
                    Setting.Toggle("Blurred fill behind photos", { prefs.blurredFill }) { prefs.blurredFill = it },
                    Setting.Toggle("Play videos", { prefs.playVideos }) { prefs.playVideos = it },
                    Setting.Toggle("Show reactions", { prefs.showActivity }) { prefs.showActivity = it },
                    Setting.Toggle("Focus Ken Burns on faces", { prefs.faceKenBurns }) { prefs.faceKenBurns = it },
                    Setting.Toggle("New-photo banner", { prefs.newPhotoBanner }) { prefs.newPhotoBanner = it },
                )),
            SettingsSection("Clock & date", null, listOf(
                Setting.Choice("Position", clockPosLabels, { prefs.clockPosition }) { prefs.clockPosition = it },
                Setting.Toggle("Show clock & date", { prefs.showClock }) { prefs.showClock = it },
                Setting.Toggle("24-hour time", { prefs.clock24Hour }) { prefs.clock24Hour = it },
                Setting.Toggle("Hide until I tap", { prefs.clockHideUntilTap }) { prefs.clockHideUntilTap = it },
            )),
            SettingsSection("AirPlay",
                "Receive photos, video and screen mirroring while the frame is showing the slideshow. " +
                    "You can still cast to an Apple TV when receiving is off.",
                listOf(
                    Setting.Toggle("Receive AirPlay", { prefs.airPlayReceiving }) { prefs.airPlayReceiving = it },
                    Setting.Custom { g ->
                        receiverNameEt = inlineEditRow(g, "Receiver name", Prefs.DEFAULT_AIRPLAY_NAME,
                            prefs.airPlayName, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
                        receiverNameEt.isSingleLine = true
                    },
                )),
            SettingsSection("Weather",
                "Enter a ZIP code (e.g. 10001) or a city (e.g. Austin, TX).",
                listOf(
                    Setting.Toggle("Show weather", { prefs.showWeather }) { prefs.showWeather = it },
                    Setting.Toggle("Fahrenheit", { prefs.useFahrenheit }) { prefs.useFahrenheit = it },
                    Setting.Custom { g ->
                        placeEt = inlineEditRow(g, "Location", "ZIP or city",
                            prefs.weatherPlace, InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS)
                    },
                )),
            SettingsSection("Night dimming",
                "Dims the screen overnight between these times. A tap wakes it to full brightness for a few minutes. Set the time zone if the clock or dimming is off by hours \u2014 the frame\u2019s own clock may be wrong.",
                listOf(
                    Setting.Toggle("Night dimming", { prefs.nightDimEnabled }) { prefs.nightDimEnabled = it },
                    Setting.TimePick("Dim from", { prefs.nightStartHour to prefs.nightStartMinute }) { h, m ->
                        prefs.nightStartHour = h; prefs.nightStartMinute = m
                    },
                    Setting.TimePick("Until", { prefs.nightEndHour to prefs.nightEndMinute }) { h, m ->
                        prefs.nightEndHour = h; prefs.nightEndMinute = m
                    },
                    Setting.Choice("Time zone", tzLabels,
                        { tzIds.indexOf(prefs.frameTimeZoneId).let { if (it < 0) 0 else it } }) {
                        prefs.frameTimeZoneId = tzIds.getOrElse(it) { "" }
                    },
                )),
            SettingsSection("Sound",
                "Playback volume for videos in your albums. The slideshow keeps videos muted.",
                listOf(Setting.Slider("Volume", { am.getStreamVolume(musicStream) },
                    am.getStreamMaxVolume(musicStream)) { am.setStreamVolume(musicStream, it, 0) })),
            SettingsSection("Local photo folders",
                "One folder per line. Photos you copy to the frame appear here.",
                listOf(Setting.Custom { g ->
                    localEt = EditText(this).apply {
                        setText(prefs.localFolders.joinToString("\n"))
                        hint = "/sdcard/PhotoFrame"; setHintTextColor(VALUE); setTextColor(LABEL)
                        typeface = tfReg; setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                        background = null; gravity = Gravity.TOP or Gravity.START
                        minLines = 1; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
                        setPadding(dp(16), dp(12), dp(16), dp(12))
                        if (android.os.Build.VERSION.SDK_INT >= 26) setAutofillHints()
                    }
                    g.addView(localEt)
                })),
            SettingsSection("Library", null, listOf(Setting.Custom { group ->
                val row = rowBase()
                row.addView(TextView(this).apply {
                    text = "Photos per row"; textSize = 17f; typeface = tfReg; setTextColor(LABEL)
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                val choices = LinearLayout(this)
                choices.segments(listOf("3", "4", "5"), prefs.libraryColumns - 3, light) { prefs.libraryColumns = it + 3 }
                row.addView(choices, LinearLayout.LayoutParams(dp(168), dp(52)))
                addRow(group, row)
            })),
            SettingsSection("Storage",
                "While the frame is playing, Cloudy saves shared album photos at the best resolution " +
                    "available from iCloud to a writable SD card or USB drive. It keeps 300 MB free. " +
                    "Videos download after photos. Without a card, the frame keeps a limited cache of recently viewed photos.",
                listOf(Setting.Custom { g -> storageRow(g) })),
            SettingsSection("Updates",
                "Version ${UpdateManager.currentVersion(this)}. Updates install automatically overnight; " +
                    "some frames finish with a single on-screen tap.",
                listOf(Setting.Custom { g -> updateRow(g) })),
            // Headerless footer buttons.
            SettingsSection(items = listOf(
                Setting.Action("Open Android Settings") {
                    try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {}
                },
                Setting.Action("Developer options (ADB)") {
                    try { startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) }
                    catch (_: Exception) { try { startActivity(Intent(Settings.ACTION_SETTINGS)) } catch (_: Exception) {} }
                },
            )),
            SettingsSection("Device",
                "Restart and Power Off control the frame itself. Reset erases everything and returns Cloudy to a fresh setup.",
                listOf(
                    Setting.Action("Restart Frame") { confirmRestart() },
                    Setting.Action("Power Off") { confirmPowerOff() },
                    Setting.Action("Reset Cloudy Photos", RED) { confirmReset() },
                )),
        )
    }

    /** Draws [sections] into [c] as iOS-style grouped rows. The first header hugs the title; the
     *  "Slideshow" header is kept for the scroll-to-slideshow jump. */
    private fun renderSettings(c: LinearLayout, sections: List<SettingsSection>) {
        var firstHeaderDone = false
        for (sec in sections) {
            sec.header?.let { title ->
                val hv = header(title)
                if (!firstHeaderDone) {
                    (hv.layoutParams as LinearLayout.LayoutParams).topMargin = dp(6); firstHeaderDone = true
                }
                c.addView(hv)
                if (title == "Slideshow") slideshowHeader = hv
            }
            val groupItems = sec.items.filterNot { it is Setting.Action }
            if (groupItems.isNotEmpty()) {
                val g = groupOf(c)
                for (item in groupItems) renderInGroup(g, item)
            }
            for (item in sec.items) if (item is Setting.Action) {
                c.addView(ghostButton(item.label, item.tint ?: BLUE) { item.onClick() })
            }
            sec.footnote?.let { c.addView(footnote(it)) }
        }
    }

    /** Renders one group-row setting using the shared row helpers; wires live persistence. */
    private fun renderInGroup(g: LinearLayout, item: Setting) {
        when (item) {
            is Setting.Toggle -> switchRow(g, item.label, item.get())
                .setOnCheckedChangeListener { _, on -> item.set(on) }
            is Setting.Choice -> spinnerRow(g, item.label, item.options, item.get()) { item.set(it) }
            is Setting.Slider -> sliderRow(g, item.label, item.get(), item.max) { item.set(it) }
            is Setting.TimePick -> timeRow(g, item.label, item.get) { h, m -> item.set(h, m) }
            is Setting.Custom -> item.build(g)
            is Setting.Action -> {} // standalone buttons are rendered outside the group
        }
    }

    // ---------------- Device actions ----------------

    /** Clears every stored preference and relaunches the app at its entry screen (SlideshowActivity),
     *  clearing the back stack so Cloudy reloads from first-run defaults. */
    private fun confirmReset() {
        iosAlert(
            title = "Reset Cloudy Photos?",
            message = "This removes ALL albums, settings and hidden-photo choices and returns the frame " +
                "to a fresh setup. This can\u2019t be undone.",
            destructiveLabel = "Reset"
        ) {
            prefs.clearAll()
            val i = Intent(this, SlideshowActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            startActivity(i)
            finishAffinity()
        }
    }

    private fun confirmRestart() {
        iosAlert(
            title = "Restart the frame?",
            message = "The frame will turn off and come back on in a moment.",
            destructiveLabel = "Restart"
        ) { rootExec("reboot") }
    }

    private fun confirmPowerOff() {
        iosAlert(
            title = "Power off the frame?",
            message = "The frame will turn off. You\u2019ll need to unplug and replug it, or use the power " +
                "button, to turn it back on.",
            destructiveLabel = "Power Off"
        ) { rootExec("reboot", "-p") }
    }

    /** One reusable iOS 26/27-style liquid-glass confirmation alert for the Device section. */
    private fun iosAlert(title: String, message: String, destructiveLabel: String, onConfirm: () -> Unit) {
        IosAlert.show(
            context = this,
            light = light,
            tfTitle = tfSemi,
            tfBody = tfReg,
            tfButton = tfSemi,
            title = title,
            message = message,
            destructiveLabel = destructiveLabel,
            destructiveColor = RED,
            onConfirm = onConfirm
        )
    }

    /** Runs a root command on the frame off the main thread, AOSP `su 0 <cmd>` form (same approach as
     *  [WifiController]), falling back to `su root` / `su -c`. */
    private fun rootExec(vararg cmd: String) {
        lifecycleScope.launch(Dispatchers.IO) {
            val forms = listOf(
                listOf("su", "0") + cmd,
                listOf("su", "root") + cmd,
                listOf("su", "-c", cmd.joinToString(" "))
            )
            for (full in forms) {
                try {
                    val p = ProcessBuilder(full).redirectErrorStream(true).start()
                    if (p.waitFor() == 0) break
                } catch (_: Exception) { /* try next form */ }
            }
        }
    }

    private fun header(text: String) = TextView(this).apply {
        this.text = text.split(" ").joinToString(" ") { w ->
            if (w.isNotEmpty() && w[0].isLetter()) w.replaceFirstChar { it.uppercase() } else w
        }
        setTextColor(if (light) 0xFF6D6D72.toInt() else 0xFFB3B3B8.toInt()); typeface = tfDispSemi
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f); letterSpacing = 0f
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.setMargins(dp(32), dp(26), dp(32), dp(3)); layoutParams = lp
    }

    private fun footnote(text: String) = TextView(this).apply {
        this.text = text; setTextColor(VALUE); typeface = tfReg
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.setMargins(dp(32), dp(7), dp(32), 0); layoutParams = lp
    }

    private fun groupOf(parent: LinearLayout): LinearLayout {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = Glass.cardBg(dp(20).toFloat(), light, dp(1))
            clipToOutline = true
            // Soft iOS-style lift. In dark mode the black drop shadow is suppressed (it would just be
            // a muddy halo on black); depth there comes from the rim + the fill/background contrast.
            // Kit spec: card drop shadow is a soft, wide 0 6px 22px rgb(0 0 0 / .10) — not a heavy
            // lift. Wide elevation for the 22px blur, low shadow opacity for the ~10% tone.
            elevation = dp(11).toFloat()
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                outlineSpotShadowColor = if (light) 0x26000000 else 0x00000000
                outlineAmbientShadowColor = if (light) 0x12000000 else 0x00000000
            }
        }
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.setMargins(dp(16), 0, dp(16), 0); g.layoutParams = lp
        parent.addView(g)
        // A group that ends up with a single row renders as a full pill (corner radius = half
        // its height), iOS-style; multi-row groups keep the 12dp rounded-rectangle.
        g.post {
            val bg = g.background
            if (g.childCount == 1 && bg is GradientDrawable) {
                bg.cornerRadius = g.height / 2f
                g.invalidateOutline()
            }
        }
        return g
    }

    private fun rowBase() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(50); setPadding(dp(16), dp(6), dp(16), dp(6))
    }

    private fun labelView(text: String) = TextView(this).apply {
        this.text = text; setTextColor(LABEL); typeface = tfReg
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
    }

    private fun addRow(group: LinearLayout, row: View) {
        if (group.childCount > 0) {
            val div = View(this).apply { setBackgroundColor(DIVIDER) }
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, (d * 0.5f).toInt().coerceAtLeast(1))
            lp.setMargins(dp(16), 0, dp(16), 0); div.layoutParams = lp
            group.addView(div)
        }
        group.addView(row)
    }

    private fun switchRow(group: LinearLayout, label: String, checked: Boolean): IosSwitch {
        val row = rowBase()
        row.addView(labelView(label), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        // Custom hand-drawn iOS switch (SwitchCompat squished the thumb into a capsule and
        // scaled the whole track down). This draws an exact 51x31 pill with a round 27dp knob.
        val sw = IosSwitch(this).apply {
            offColor = if (light) 0xFFE9E9EA.toInt() else 0xFF39393D.toInt()
            isChecked = checked
        }
        row.addView(sw, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_VERTICAL })
        addRow(group, row)
        return sw
    }

    /** Holds a picker row's current selection (replaces the stock Spinner's state). */
    inner class PickerRow(val items: List<String>, sel: Int) {
        var selectedItemPosition: Int = sel.coerceIn(0, (items.size - 1).coerceAtLeast(0))
    }

    /**
     * A value-picker row that opens the SAME glass [MenuCard] morph as the Frame and Library
     * dropdowns — never a stock Android Spinner, so every dropdown in the app looks and animates
     * alike. Shows the current value (gray, iOS-style) + chevron; the frosted card grows out of it.
     */
    private fun spinnerRow(group: LinearLayout, label: String, items: List<String>, sel: Int,
                           onPick: (Int) -> Unit = {}): PickerRow {
        val picker = PickerRow(items, sel)
        val row = rowBase()
        row.addView(labelView(label), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val valWrap = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        val value = TextView(this).apply {
            text = items.getOrElse(picker.selectedItemPosition) { "" }
            setTextColor(VALUE); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); maxLines = 1
        }
        valWrap.addView(value)
        valWrap.addView(ImageView(this).apply { setImageResource(R.drawable.ic_chevron) },
            LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginStart = dp(5) })
        row.addView(valWrap, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        row.isClickable = true
        row.setOnClickListener {
            MenuCard.show(valWrap, items, picker.selectedItemPosition, widthDp = 230, title = label, light = light, backdrop = MenuCard.captureBackdrop(this@SettingsActivity)) { i ->
                picker.selectedItemPosition = i
                value.text = items.getOrElse(i) { "" }
                onPick(i)
            }
        }
        addRow(group, row)
        return picker
    }

    /** A row with a label and a slider (0..max). onChange fires live as the user drags. */
    private fun sliderRow(group: LinearLayout, label: String, value: Int, max: Int, onChange: (Int) -> Unit) {
        val row = rowBase()
        row.addView(labelView(label), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_VERTICAL })
        val sb = android.widget.SeekBar(this).apply {
            this.max = max; progress = value.coerceIn(0, max)
            setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: android.widget.SeekBar, p: Int, fromUser: Boolean) { if (fromUser) onChange(p) }
                override fun onStartTrackingTouch(s: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(s: android.widget.SeekBar) {}
            })
        }
        row.addView(sb, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(16); gravity = Gravity.CENTER_VERTICAL })
        addRow(group, row)
    }

    /** A row showing a time like "10:00 PM" that opens the iOS-style time picker to change it. */
    private fun timeRow(group: LinearLayout, label: String, get: () -> Pair<Int, Int>, onPick: (Int, Int) -> Unit) {
        val row = rowBase()
        row.addView(labelView(label), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val value = TextView(this).apply {
            setTextColor(VALUE); typeface = tfReg; setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            val (h, m) = get(); text = fmtTime(h, m)
        }
        row.addView(value)
        row.addView(ImageView(this).apply { setImageResource(R.drawable.ic_chevron) },
            LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginStart = dp(5); gravity = Gravity.CENTER_VERTICAL })
        row.isClickable = true
        row.setOnClickListener {
            val (h, m) = get()
            IosTimePicker.show(this, label, h, m, showMinute = true) { hh, mm ->
                onPick(hh, mm); value.text = fmtTime(hh, mm)
            }
        }
        addRow(group, row)
    }

    private fun fmtTime(h: Int, m: Int): String {
        val h12 = when { h == 0 -> 12; h > 12 -> h - 12; else -> h }
        return String.format(java.util.Locale.getDefault(), "%d:%02d %s", h12, m, if (h < 12) "AM" else "PM")
    }

    private fun inlineEditRow(group: LinearLayout, label: String, hint: String, text: String, inType: Int): EditText {
        val row = rowBase()
        row.addView(labelView(label))
        val et = EditText(this).apply {
            setText(text); this.hint = hint; setHintTextColor(VALUE); setTextColor(LABEL)
            typeface = tfReg; setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            background = null; gravity = Gravity.END or Gravity.CENTER_VERTICAL
            maxLines = 1; inputType = inType; setPadding(dp(10), 0, 0, 0)
            if (android.os.Build.VERSION.SDK_INT >= 26) setAutofillHints()
        }
        row.addView(et, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        addRow(group, row)
        return et
    }

    /** The "Check for Updates" / "Update Available" row, with a red "1" badge when one is waiting. */
    private fun updateRow(group: LinearLayout) {
        val row = rowBase()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        updateLabel = TextView(this).apply {
            setTextColor(LABEL); typeface = tfReg; setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            includeFontPadding = false
        }
        updateSub = TextView(this).apply {
            setTextColor(VALUE); typeface = tfReg; setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false; visibility = View.GONE
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT); lp.topMargin = dp(2); layoutParams = lp
        }
        col.addView(updateLabel); col.addView(updateSub)
        row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        updateBadge = TextView(this).apply {
            text = "1"; setTextColor(Color.WHITE); typeface = tfSemi; gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); includeFontPadding = false
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(RED) }
            visibility = View.GONE
        }
        row.addView(updateBadge, LinearLayout.LayoutParams(dp(22), dp(22)).apply {
            marginEnd = dp(8); gravity = Gravity.CENTER_VERTICAL
        })
        row.addView(ImageView(this).apply { setImageResource(R.drawable.ic_chevron) },
            LinearLayout.LayoutParams(dp(13), dp(13)).apply { gravity = Gravity.CENTER_VERTICAL })
        row.isClickable = true
        row.setOnClickListener { onUpdateRowTap() }
        addRow(group, row)
        refreshUpdateRow()
    }

    private fun refreshUpdateRow() {
        updateLabel.text = "Software Updates"
        if (UpdateManager.hasPendingUpdate(this, prefs)) {
            updateSub.text = "Version ${prefs.pendingUpdateVersion} available"
            updateSub.visibility = View.VISIBLE
            updateBadge.visibility = View.VISIBLE
        } else {
            updateSub.text = "Up to date"
            updateSub.visibility = View.VISIBLE
            updateBadge.visibility = View.GONE
        }
    }

    /** Opens the iOS-style Software Update screen (version, auto-update controls, update card). */
    private fun onUpdateRowTap() {
        startActivity(Intent(this, SoftwareUpdateActivity::class.java))
    }

    /** "Cast to Apple TV" with a BETA chip; opens the isolated AirPlay picker. */
    private fun airplayRow(group: LinearLayout) {
        val row = rowBase()
        row.addView(labelView("Cast to Apple TV"), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_VERTICAL
        })
        row.addView(TextView(this).apply {
            text = "BETA"; setTextColor(Color.WHITE); typeface = tfSemi
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); includeFontPadding = false
            letterSpacing = 0.04f; setPadding(dp(8), dp(3), dp(8), dp(3))
            background = GradientDrawable().apply { setColor(0xFFFF8D28.toInt()); cornerRadius = dp(7).toFloat() }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginStart = dp(10); gravity = Gravity.CENTER_VERTICAL
        })
        row.addView(View(this), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(ImageView(this).apply { setImageResource(R.drawable.ic_chevron) },
            LinearLayout.LayoutParams(dp(13), dp(13)).apply { gravity = Gravity.CENTER_VERTICAL })
        row.isClickable = true
        row.setOnClickListener { startActivity(Intent(this, AirPlayActivity::class.java)) }
        addRow(group, row)
    }

    /** "Photo cache — N used · M free" with a blue Clear action. */
    private fun storageRow(group: LinearLayout) {
        val row = rowBase()
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = "Offline media"; setTextColor(LABEL); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); includeFontPadding = false
        })
        storageSub = TextView(this).apply {
            setTextColor(VALUE); typeface = tfReg; setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            includeFontPadding = false; text = "Calculating\u2026"
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT); lp.topMargin = dp(2); layoutParams = lp
        }
        col.addView(storageSub)
        row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(TextView(this).apply {
            text = "Rebuild"; setTextColor(BLUE); typeface = tfSemi
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); includeFontPadding = false
            minimumHeight = dp(48); gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8)); isClickable = true
            setOnClickListener { confirmRebuildLibrary() }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_VERTICAL })
        row.addView(TextView(this).apply {
            text = "Clear"; setTextColor(BLUE); typeface = tfSemi
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); includeFontPadding = false
            minimumHeight = dp(48); gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(2), dp(8)); isClickable = true
            setOnClickListener { confirmClearCache() }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_VERTICAL })
        addRow(group, row)
        refreshStorageRow()
    }

    private fun refreshStorageRow() {
        if (!::storageSub.isInitialized) return
        lifecycleScope.launch {
            val ctx = this@SettingsActivity
            storageSub.text = withContext(Dispatchers.IO) {
                val items = (application as CloudyApp).repository.loadCache().filter {
                    it.id.startsWith("icloud:") && (!it.isVideo || it.videoUrl != null)
                }.distinctBy { it.id }
                val dir = OfflinePhotos.directory(ctx)
                val files = dir?.listFiles().orEmpty().filter { it.length() > 0 }.map { it.name }.toSet()
                val saved = items.count { OfflinePhotos.fileName(it) in files }
                fun fmt(bytes: Long) = Storage.fmt(ctx, bytes)
                buildString {
                    appendLine("Frame   ${fmt(filesDir.usableSpace)} free of ${fmt(filesDir.totalSpace)}")
                    appendLine("Cache   ${fmt(Storage.cacheBytes(ctx))} total · ${fmt(java.io.File(filesDir, "thumbs").listFiles().orEmpty().sumOf { it.length() })} thumbnails")
                    if (dir == null) append("No writable SD card or USB drive")
                    else {
                        val volume = dir.parentFile ?: dir
                        appendLine("SD / USB   ${fmt(volume.usableSpace)} free of ${fmt(volume.totalSpace)}")
                        appendLine("$saved of ${items.size} saved · ${items.size - saved} remaining")
                        append(when {
                            items.isEmpty() -> "Waiting for shared album media"
                            saved == items.size -> "Available offline"
                            volume.usableSpace <= 300L * 1024 * 1024 -> "Paused · low storage"
                            else -> "Downloads retry during slideshow"
                        })
                        if (prefs.cardSync > 0) append("\nLast verified   ${java.text.DateFormat.getDateTimeInstance(3, 3).format(java.util.Date(prefs.cardSync))}")
                    }
                }
            }
        }
    }

    private fun confirmClearCache() {
        IosAlert.confirm(this, "Clear photo cache?",
            "This removes cached photos and videos from the frame and connected card. Downloads resume when the slideshow starts.", "Clear") {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) { Storage.clearCache(applicationContext) }
                IosToast.show(this@SettingsActivity, "Photo cache cleared")
                refreshStorageRow()
            }
        }
    }

    /** Full reset: clears cached photos AND the stored photo lists, forcing a fresh fetch from the
     *  shared albums. Fixes display glitches caused by stale cached metadata (e.g. wrong orientation,
     *  a video mislabeled as a photo). Heavier than Clear — everything re-downloads. */
    private fun confirmRebuildLibrary() {
        IosAlert.confirm(this, "Rebuild library?",
            "Clears all cached photos and photo lists, then re-downloads everything from " +
                "your shared albums. Use this if photos show wrong (e.g. wrong orientation). It may take " +
                "a minute over Wi-Fi.", "Rebuild") {
            lifecycleScope.launch {
                withContext(Dispatchers.IO) {
                    Storage.clearCache(applicationContext)
                    AlbumCache.clearAll(applicationContext)
                    (application as CloudyApp).repository.clear()
                }
                IosToast.show(this@SettingsActivity, "Rebuilding library\u2026 photos will reload")
                refreshStorageRow()
            }
        }
    }

    // A hand-built TextView control (not a stock Button) so it matches the app's other rows: no
    // Material elevation / all-caps / default ripple — just the grouped fill plus a subtle highlight
    // clipped to the rounded corners.
    private fun ghostButton(text: String, textColor: Int = BLUE, onClick: () -> Unit) = TextView(this).apply {
        this.text = text; setTextColor(textColor); typeface = tfReg
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        // iOS 27: a full capsule with a LEFT-aligned label (like a grouped row's leading title),
        // not a centered full-width slab.
        gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
        val h = dp(52)
        val r = h / 2f                                    // >= half-height ⇒ pill at this height
        setPadding(dp(20), 0, dp(20), 0)
        background = GradientDrawable().apply { setColor(GROUP); cornerRadius = r }
        val mask = GradientDrawable().apply { setColor(android.graphics.Color.WHITE); cornerRadius = r }
        foreground = android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(if (light) 0x14000000 else 0x22FFFFFF), null, mask)
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, h)
        lp.setMargins(dp(16), dp(14), dp(16), 0); layoutParams = lp
        isClickable = true; isFocusable = true
        setOnClickListener { onClick() }
    }

    // ---------------- Album gallery ----------------

    private fun renderAlbums() {
        albumRow.removeAllViews()
        val meta = prefs.cachedAlbumMeta().associateBy { it.token }
        for (link in prefs.icloudAlbums) {
            val tok = ICloudSharedAlbum.extractToken(link) ?: link
            albumRow.addView(albumCard(link, meta[tok]))
        }
        albumRow.addView(addTile())
        albumRow.silenceTapSounds()
    }

    private fun albumCard(link: String, meta: AlbumMeta?): View {
        val size = dp(154)
        val card = FrameLayout(this).apply {
            background = GradientDrawable().apply { setColor(0xFF1C1C1E.toInt()); cornerRadius = dp(18).toFloat() }
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) =
                    o.setRoundRect(0, 0, v.width, v.height, dp(18).toFloat())
            }
        }
        val lp = LinearLayout.LayoutParams(size, size); lp.marginEnd = dp(12); card.layoutParams = lp

        val cover = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP }
        meta?.coverPath?.let { p ->
            val f = File(p)
            if (f.exists()) BitmapFactory.decodeFile(p)?.let { cover.setImageBitmap(it) }
        }
        card.addView(cover, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        val scrim = View(this).apply {
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(0x00000000, 0xBF000000.toInt()))
        }
        card.addView(scrim, FrameLayout.LayoutParams(MATCH_PARENT, dp(78), Gravity.BOTTOM))

        val name = TextView(this).apply {
            text = meta?.name ?: "Loading\u2026"
            setTextColor(Color.WHITE); typeface = tfDispSemi
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); maxLines = 2
            ellipsize = android.text.TextUtils.TruncateAt.END
            setShadowLayer(6f, 0f, 1f, 0x99000000.toInt())
        }
        card.addView(name, FrameLayout.LayoutParams(dp(130), WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            setMargins(dp(11), 0, dp(10), dp(11))
        })

        if (!meta?.initials.isNullOrBlank()) {
            val badge = TextView(this).apply {
                text = meta!!.initials; setTextColor(Color.WHITE); typeface = tfSemi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); gravity = Gravity.CENTER
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(0x80000000.toInt())
                    setStroke(dp(1), 0xCCFFFFFF.toInt())
                }
            }
            card.addView(badge, FrameLayout.LayoutParams(dp(28), dp(28), Gravity.TOP or Gravity.END).apply {
                setMargins(0, dp(9), dp(9), 0)
            })
        }

        card.isClickable = true
        card.setOnClickListener {
            startActivity(Intent(this, AlbumDetailActivity::class.java)
                .putExtra(AlbumDetailActivity.EXTRA_LINK, link)
                .putExtra(AlbumDetailActivity.EXTRA_NAME, meta?.name ?: "Album"))
        }
        card.setOnLongClickListener { confirmRemove(link, meta?.name); true }
        return card
    }

    private fun addTile(): View {
        val size = dp(154)
        val card = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                setColor(0xFF1C1C1E.toInt()); cornerRadius = dp(18).toFloat()   // kit card gray
                setStroke(dp(1), 0xFF2C2C2E.toInt())
            }
            isClickable = true
            setOnClickListener { AddAlbumSheet.show(this@SettingsActivity, prefs, null) { onAlbumsChanged() } }
        }
        card.layoutParams = LinearLayout.LayoutParams(size, size)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
        }
        col.addView(TextView(this).apply {
            text = "+"; setTextColor(BLUE); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 46f); gravity = Gravity.CENTER
            includeFontPadding = false
        })
        col.addView(TextView(this).apply {
            text = "Add Album"; setTextColor(VALUE); typeface = tfMed
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); gravity = Gravity.CENTER
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT); lp.topMargin = dp(9); layoutParams = lp
        })
        card.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        return card
    }

    private fun confirmRemove(link: String, name: String?) {
        IosAlert.confirm(this, "Remove ${name ?: "this album"}?",
            "Its photos will stop showing on the frame. You can add it back any time.", "Remove") {
            val tok = ICloudSharedAlbum.extractToken(link)
            prefs.icloudAlbums = prefs.icloudAlbums.filter { ICloudSharedAlbum.extractToken(it) != tok }
            onAlbumsChanged()
        }
    }

    private fun onAlbumsChanged() { renderAlbums(); refreshMeta() }

    private fun refreshMeta() {
        lifecycleScope.launch {
            val links = prefs.icloudAlbums
            val have = prefs.cachedAlbumMeta().associateBy { it.token }.toMutableMap()
            for (link in links) {
                val tok = ICloudSharedAlbum.extractToken(link) ?: continue
                val existing = have[tok]
                if (existing?.coverPath != null && File(existing.coverPath).exists()) continue
                // If the album is momentarily unreachable, keep any prior meta, else show a
                // neutral placeholder (no cover ⇒ it's retried next time Settings opens).
                val m = withContext(Dispatchers.IO) { ICloudSharedAlbum.fetchMeta(link, coverDir()) }
                    ?: existing ?: AlbumMeta(tok, "Shared Album", "", null)
                have[tok] = m
                prefs.cacheAlbumMeta(links.mapNotNull { l -> ICloudSharedAlbum.extractToken(l)?.let { have[it] } })
                renderAlbums()
            }
        }
    }

    // ---------------- Save ----------------

    private fun nearestDurationIndex(): Int {
        val i = slideSecs.indexOf(prefs.slideSeconds)
        if (i >= 0) return i
        val nearest = slideSecs.minByOrNull { kotlin.math.abs(it - prefs.slideSeconds) }
        return slideSecs.indexOf(nearest).coerceAtLeast(0)
    }

    // After 30s of no interaction, save and return to the frame (like tapping Done) so the device
    // never sits on Settings. save() persists prefs and finish()es back to the slideshow.
    private var idleJob: kotlinx.coroutines.Job? = null
    private fun resetIdle() {
        idleJob?.cancel()
        idleJob = lifecycleScope.launch { kotlinx.coroutines.delay(30_000); save() }
    }
    override fun onUserInteraction() { super.onUserInteraction(); resetIdle() }
    override fun onResume() { super.onResume(); resetIdle(); refreshUpdateRow() }
    override fun onPause() { super.onPause(); idleJob?.cancel() }

    private fun save() {
        idleJob?.cancel()
        prefs.airPlayName = receiverNameEt.text.toString()
        prefs.localFolders = localEt.text.toString().split("\n").map { it.trim() }.filter { it.isNotEmpty() }

        val place = placeEt.text.toString().trim()
        if (place.isNotEmpty() && place != prefs.weatherPlace) {
            lifecycleScope.launch {
                val resolved = withContext(Dispatchers.IO) { GeocodeService.resolve(place) }
                if (resolved != null) {
                    prefs.weatherPlace = place; prefs.weatherLat = resolved.lat; prefs.weatherLon = resolved.lon
                    finish()
                } else {
                    IosToast.show(this@SettingsActivity, "Couldn't find \u201C$place\u201D")
                }
            }
        } else {
            if (place.isEmpty()) prefs.weatherPlace = ""
            finish()
        }
    }
}
