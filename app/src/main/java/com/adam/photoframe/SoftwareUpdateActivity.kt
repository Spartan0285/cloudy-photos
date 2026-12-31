package com.adam.photoframe

import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * iOS-style "Software Update" screen: current version, automatic-update controls, and — when a
 * newer GitHub release exists — an update card (version, size, release notes, Update Now / Later).
 * Opened from Settings → Software Updates. Installs go through [UpdateManager] (silent via root on
 * the gift frame; a one-tap system prompt elsewhere).
 */
class SoftwareUpdateActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private val light get() = prefs.lightMode
    private val BG get() = if (light) 0xFFF2F2F7.toInt() else Color.BLACK
    private val GROUP get() = if (light) 0xFFFFFFFF.toInt() else 0xFF1C1C1E.toInt()
    private val DIVIDER get() = if (light) 0xFFC6C6C8.toInt() else 0xFF38383A.toInt()
    private val LABEL get() = if (light) 0xFF000000.toInt() else Color.WHITE
    private val VALUE get() = if (light) 0xFF8E8E93.toInt() else 0xFF8E8E93.toInt()
    private val BLUE get() = if (light) 0xFF0088FF.toInt() else 0xFF0091FF.toInt()

    private lateinit var tfReg: Typeface
    private lateinit var tfMed: Typeface
    private lateinit var tfSemi: Typeface
    private lateinit var tfDispSemi: Typeface
    private lateinit var tfBold: Typeface

    private var updStartH = 2
    private var updEndH = 6
    private lateinit var content: LinearLayout
    private lateinit var cardSlot: FrameLayout
    private var busy = false

    private val d get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()
    private val idle by lazy { IdleReturn(this, 90_000L) { CastState.isCasting } }   // don't return to the frame mid-cast

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        prefs = Prefs(this)
        goImmersive()
        Brightness.apply(this, prefs)
        tfReg = ResourcesCompat.getFont(this, R.font.sf_pro_text_regular)!!
        tfMed = ResourcesCompat.getFont(this, R.font.sf_pro_text_medium)!!
        tfSemi = ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold)!!
        tfDispSemi = ResourcesCompat.getFont(this, R.font.sf_pro_display_semibold)!!
        tfBold = ResourcesCompat.getFont(this, R.font.sf_pro_display_bold)!!
        updStartH = prefs.updateWindowStart
        updEndH = prefs.updateWindowEnd
        buildUi()
        checkForUpdate()
    }

    override fun onUserInteraction() { super.onUserInteraction(); idle.reset() }
    override fun onResume() { super.onResume(); goImmersive(); idle.reset() }
    override fun onPause() { super.onPause(); idle.cancel(); persist() }

    private fun persist() {
        prefs.updateWindowStart = updStartH.coerceIn(0, 23)
        prefs.updateWindowEnd = updEndH.coerceIn(0, 23)
    }

    private fun buildUi() {
        val scroll = ScrollView(this).apply { setBackgroundColor(BG); isFillViewport = true }
        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, dp(30))
        }
        scroll.addView(content, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        setContentView(scroll)
        scroll.silenceTapSounds()   // back button + rows make no system click tone

        // Top bar: circular back button + centered title.
        val bar = FrameLayout(this).apply { setPadding(dp(10), dp(6), dp(10), dp(10)) }
        val back = FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (light) 0xFFE3E3E8.toInt() else 0xFF2C2C2E.toInt())
            }
            isClickable = true
            setOnClickListener { finishToFrame() }
            addView(ImageView(this@SoftwareUpdateActivity).apply {
                setImageResource(R.drawable.ic_chevron); scaleX = -1f   // chevron points left
                setColorFilter(LABEL)
            }, FrameLayout.LayoutParams(dp(15), dp(15), Gravity.CENTER))
        }
        bar.addView(back, FrameLayout.LayoutParams(dp(38), dp(38), Gravity.START or Gravity.CENTER_VERTICAL))
        content.addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Large left-aligned title, consistent with the other screens.
        content.addView(TextView(this).apply {
            text = "Software Update"; setTextColor(LABEL); typeface = tfBold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f); letterSpacing = -0.02f
            includeFontPadding = false
            setPadding(dp(20), dp(2), dp(20), dp(6))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Automatic Updates group.
        content.addView(header("Automatic Updates"))
        groupOf().let { g ->
            val sw = switchRow(g, "Automatic Updates", prefs.autoUpdate)
            sw.setOnCheckedChangeListener { _, on -> prefs.autoUpdate = on }
            hourRow(g, "Install from") { updStartH }
            hourRow(g, "Until") { updEndH }
        }
        content.addView(footnote("When on, new versions install automatically overnight during this " +
            "window. Some frames finish the install with a single on-screen tap."))

        // Version / update card slot.
        cardSlot = FrameLayout(this)
        content.addView(cardSlot, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            setMargins(dp(16), dp(24), dp(16), 0)
        })
        showStatus("Checking for updates\u2026")
    }

    // ---------------- Update card / status ----------------

    private fun checkForUpdate() {
        if (busy) return
        busy = true
        showStatus("Checking for updates\u2026")
        lifecycleScope.launch {
            val result = UpdateManager.check(this@SoftwareUpdateActivity, prefs)
            busy = false
            when {
                result == null -> showCheckResult("Couldn’t check for updates. Check your connection.")
                result.update != null -> showUpdateCard(result.update)
                else -> showCheckResult("Your frame is up to date.")
            }
        }
    }

    /** Dark rounded "card" matching iOS: icon + title/size, release notes, Update Now / Later. */
    private fun showUpdateCard(upd: UpdateChecker.Update) {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(GROUP); cornerRadius = dp(16).toFloat() }
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }

        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(appIcon(dp(52)))
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "Cloudy Photos ${upd.version}"; setTextColor(LABEL); typeface = tfDispSemi
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
        })
        titleCol.addView(TextView(this).apply {
            text = fmtSize(upd.sizeBytes); setTextColor(VALUE); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
        head.addView(titleCol, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(14) })
        card.addView(head)

        val notes = upd.notes.trim().ifEmpty { "This update includes improvements and fixes." }
        card.addView(TextView(this).apply {
            text = notes; setTextColor(LABEL); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); setLineSpacing(dp(3).toFloat(), 1f)
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT); lp.topMargin = dp(16); layoutParams = lp
        })

        card.addView(View(this).apply { setBackgroundColor(DIVIDER) },
            LinearLayout.LayoutParams(MATCH_PARENT, (d * 0.5f).toInt().coerceAtLeast(1)).apply { setMargins(0, dp(16), 0, 0) })

        // Download/install progress (hidden until Update Now), iOS-style.
        val progress = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; isIndeterminate = false; visibility = View.GONE
            progressTintList = android.content.res.ColorStateList.valueOf(BLUE)
            progressBackgroundTintList = android.content.res.ColorStateList.valueOf(DIVIDER)
        }
        card.addView(progress, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })
        val status = TextView(this).apply {
            setTextColor(VALUE); typeface = tfReg; setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            visibility = View.GONE
        }
        card.addView(status, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(8) })

        val updateBtn = TextView(this).apply {
            text = "Update Now"; setTextColor(Color.WHITE); typeface = tfSemi; gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            background = GradientDrawable().apply { setColor(BLUE); cornerRadius = dp(14).toFloat() }
            isClickable = true
        }
        card.addView(updateBtn, LinearLayout.LayoutParams(MATCH_PARENT, dp(50)).apply { topMargin = dp(16) })

        val laterBtn = TextView(this).apply {
            text = "Update Later"; setTextColor(BLUE); typeface = tfReg; gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); isClickable = true
            setPadding(0, dp(12), 0, dp(4))
            setOnClickListener { finishToFrame() }
        }
        card.addView(laterBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        updateBtn.setOnClickListener { doUpdateNow(upd, updateBtn, laterBtn, progress, status) }

        cardSlot.removeAllViews(); cardSlot.addView(card)
    }

    private fun doUpdateNow(upd: UpdateChecker.Update, btn: TextView, later: TextView,
                            progress: android.widget.ProgressBar, status: TextView) {
        if (busy) return
        busy = true
        idle.cancel()   // don't bounce back to the frame mid-install
        btn.visibility = View.GONE; later.visibility = View.GONE
        progress.visibility = View.VISIBLE; status.visibility = View.VISIBLE
        progress.isIndeterminate = false; progress.progress = 0; status.text = "Downloading\u2026 0%"
        val ctx = this
        lifecycleScope.launch {
            val apk = UpdateChecker.download(ctx, upd) { pct ->
                runOnUiThread {
                    if (pct < 0) { progress.isIndeterminate = true; status.text = "Downloading\u2026" }
                    else { progress.isIndeterminate = false; progress.progress = pct; status.text = "Downloading\u2026 $pct%" }
                }
            }
            if (apk == null) {
                progress.visibility = View.GONE; status.visibility = View.GONE
                btn.visibility = View.VISIBLE; later.visibility = View.VISIBLE
                busy = false; idle.reset()
                IosToast.show(ctx, "Download failed \u2014 check Wi\u2011Fi")
                return@launch
            }
            progress.isIndeterminate = true; status.text = "Installing\u2026"
            val silent = withContext(Dispatchers.IO) {
                UpdateChecker.rootAvailable() && UpdateChecker.installSilent(apk)
            }
            if (silent) {
                prefs.pendingUpdateVersion = ""
                status.text = "Installing\u2026"   // the app relaunches as the new version shortly
            } else {
                UpdateChecker.install(ctx, apk)   // system installer prompt
                status.text = "Tap Install to finish"
                busy = false; idle.reset()
            }
        }
    }

    private fun showCheckResult(message: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply { setColor(GROUP); cornerRadius = dp(16).toFloat() }
            setPadding(dp(16), dp(26), dp(16), dp(26))
        }
        box.addView(appIcon(dp(60)))
        box.addView(TextView(this).apply {
            text = "Cloudy Photos ${UpdateManager.currentVersion(this@SoftwareUpdateActivity)}"
            setTextColor(LABEL); typeface = tfDispSemi; setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT); lp.topMargin = dp(12); layoutParams = lp
        })
        box.addView(TextView(this).apply {
            text = message; setTextColor(VALUE); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT); lp.topMargin = dp(4); layoutParams = lp
        })
        box.addView(TextView(this).apply {
            text = "Check Again"; setTextColor(BLUE); typeface = tfReg; gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f); isClickable = true
            setPadding(dp(20), dp(16), dp(20), dp(4))
            setOnClickListener { checkForUpdate() }
        })
        cardSlot.removeAllViews(); cardSlot.addView(box)
    }

    private fun showStatus(text: String) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply { setColor(GROUP); cornerRadius = dp(16).toFloat() }
            setPadding(dp(16), dp(26), dp(16), dp(26))
        }
        box.addView(TextView(this).apply {
            this.text = text; setTextColor(VALUE); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        })
        cardSlot.removeAllViews(); cardSlot.addView(box)
    }

    private fun appIcon(size: Int): ImageView = ImageView(this).apply {
        setImageResource(R.drawable.ic_app_icon)
        clipToOutline = true
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, size * 0.22f)
        }
        layoutParams = LinearLayout.LayoutParams(size, size)
    }

    private fun fmtSize(bytes: Long): String {
        if (bytes <= 0) return "Update"
        val mb = bytes / 1_000_000.0
        return if (mb >= 10) String.format(java.util.Locale.getDefault(), "%.0f MB", mb) else String.format(java.util.Locale.getDefault(), "%.1f MB", mb)
    }

    // ---------------- Shared row/style helpers (mirror SettingsActivity) ----------------

    private fun header(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(if (light) 0xFF6D6D72.toInt() else 0xFFB3B3B8.toInt()); typeface = tfDispSemi
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.setMargins(dp(32), dp(22), dp(32), dp(3)); layoutParams = lp
    }

    private fun footnote(text: String) = TextView(this).apply {
        this.text = text; setTextColor(VALUE); typeface = tfReg
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.setMargins(dp(32), dp(7), dp(32), 0); layoutParams = lp
    }

    private fun groupOf(): LinearLayout {
        val g = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { setColor(GROUP); cornerRadius = dp(12).toFloat() }
            clipToOutline = true
        }
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.setMargins(dp(16), 0, dp(16), 0); g.layoutParams = lp
        content.addView(g)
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
        val sw = IosSwitch(this).apply {
            offColor = if (light) 0xFFE9E9EA.toInt() else 0xFF39393D.toInt()
            isChecked = checked
        }
        row.addView(sw, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { gravity = Gravity.CENTER_VERTICAL })
        addRow(group, row)
        return sw
    }

    /** A row showing an hour like "2:00 AM" that opens a TimePicker; stores back the hour. */
    private fun hourRow(group: LinearLayout, label: String, get: () -> Int) {
        val row = rowBase()
        row.addView(labelView(label), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val value = TextView(this).apply {
            setTextColor(VALUE); typeface = tfReg; setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            text = fmtHour(get())
        }
        row.addView(value)
        row.addView(ImageView(this).apply { setImageResource(R.drawable.ic_chevron) },
            LinearLayout.LayoutParams(dp(13), dp(13)).apply { marginStart = dp(5); gravity = Gravity.CENTER_VERTICAL })
        row.isClickable = true
        row.setOnClickListener {
            IosTimePicker.show(this, label, get(), 0, showMinute = false) { hh, _ ->
                if (label == "Install from") updStartH = hh else updEndH = hh
                value.text = fmtHour(hh)
                persist()
            }
        }
        addRow(group, row)
    }

    private fun fmtHour(h: Int): String {
        val h12 = when { h == 0 -> 12; h > 12 -> h - 12; else -> h }
        return String.format(java.util.Locale.getDefault(), "%d:00 %s", h12, if (h < 12) "AM" else "PM")
    }

    private fun finishToFrame() {
        idle.cancel(); persist()
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
        finish()
    }

    private fun goImmersive() {
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
    }
}
