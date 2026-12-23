package com.adam.photoframe

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import com.adam.photoframe.airplay.AirPlayDevice
import com.adam.photoframe.airplay.AirPlayDiscovery
import com.adam.photoframe.airplay.AirPlaySender
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * AirPlay (beta) device picker — casts the frame's current slide to an AirPlay receiver (e.g. an
 * Apple TV) over the legacy HTTP photo API. Deliberately ISOLATED from the shipping slideshow: it is
 * reached only from Settings, owns its own [AirPlayDiscovery] + [AirPlaySender], and never changes the
 * slideshow's behaviour or UI.
 *
 * Privacy note for this screen: it shows only receiver *names* and a cast status — never the photo —
 * so it is safe to view/screenshot even though the cast itself sends a (private) still to the Apple TV.
 *
 * This is best-effort: works against legacy/permissive receivers; modern Apple TVs that require
 * AirPlay-2 pairing are detected and reported (see [AirPlaySender] and `docs/airplay-research.md`).
 */
class AirPlayActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private val light get() = prefs.lightMode

    private lateinit var tfReg: Typeface
    private lateinit var tfMed: Typeface
    private lateinit var tfSemi: Typeface
    private lateinit var tfDispSemi: Typeface
    private lateinit var tfBold: Typeface

    private var discovery: AirPlayDiscovery? = null
    private val devices = LinkedHashMap<String, AirPlayDevice>()
    private var casting = false

    private lateinit var listGroup: LinearLayout
    private lateinit var emptyRow: View
    private lateinit var statusText: TextView

    private val d get() = resources.displayMetrics.density
    private fun dp(v: Int) = (v * d).toInt()

    private val BG get() = Theme.bg(light)
    private val GROUP get() = Theme.card(light)
    private val LABEL get() = Theme.label(light)
    private val VALUE get() = Theme.subtle(light)
    private val DIVIDER get() = if (light) 0xFFC6C6C8.toInt() else 0xFF38383A.toInt()
    private val BLUE get() = if (light) 0xFF007AFF.toInt() else 0xFF0A84FF.toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        Brightness.apply(this, prefs)
        tfReg = ResourcesCompat.getFont(this, R.font.sf_pro_text_regular)!!
        tfMed = ResourcesCompat.getFont(this, R.font.sf_pro_text_medium)!!
        tfSemi = ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold)!!
        tfDispSemi = ResourcesCompat.getFont(this, R.font.sf_pro_display_semibold)!!
        tfBold = ResourcesCompat.getFont(this, R.font.sf_pro_display_bold)!!
        setContentView(buildUi())
    }

    // ---------------- UI ----------------

    private fun buildUi(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(BG) }
        val scroll = ScrollView(this).apply { isFillViewport = true; overScrollMode = View.OVER_SCROLL_NEVER }
        val c = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(32))
        }
        scroll.addView(c, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // Title bar: large "AirPlay" + a beta chip, and a Close pill.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(16), dp(6))
        }
        val titleWrap = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        titleWrap.addView(TextView(this).apply {
            text = "AirPlay"; setTextColor(LABEL); typeface = tfBold
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f); letterSpacing = -0.02f
            includeFontPadding = false
        })
        titleWrap.addView(betaChip(), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            marginStart = dp(10); gravity = Gravity.CENTER_VERTICAL
        })
        bar.addView(titleWrap, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        bar.addView(closePill(), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        c.addView(bar)

        c.addView(footnote("Shows the frame\u2019s current photo on an Apple TV or other AirPlay receiver " +
            "on your Wi\u2011Fi. Beta: works with receivers set to allow anyone on the network; newer Apple " +
            "TVs that require pairing aren\u2019t supported yet."))

        c.addView(header("Receivers"))
        listGroup = groupOf(c)
        emptyRow = searchingRow().also { listGroup.addView(it) }

        statusText = TextView(this).apply {
            setTextColor(VALUE); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            lp.setMargins(dp(32), dp(10), dp(32), 0); layoutParams = lp
            visibility = View.GONE
        }
        c.addView(statusText)

        c.addView(footnote("Tap a receiver to show the current slide on it. Casting doesn\u2019t change what " +
            "the frame is showing."))

        root.silenceTapSounds()
        return root
    }

    private fun betaChip() = TextView(this).apply {
        text = "BETA"; setTextColor(Color.WHITE); typeface = tfSemi
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); includeFontPadding = false
        letterSpacing = 0.04f
        setPadding(dp(8), dp(3), dp(8), dp(3))
        background = GradientDrawable().apply { setColor(0xFFFF9500.toInt()); cornerRadius = dp(7).toFloat() }
    }

    private fun closePill() = TextView(this).apply {
        text = "Close"; setTextColor(Color.WHITE); typeface = tfSemi
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); includeFontPadding = false
        gravity = Gravity.CENTER
        setPadding(dp(18), dp(8), dp(18), dp(8))
        background = Glass.glow(dp(19).toFloat())
        isClickable = true; isSoundEffectsEnabled = false
        setOnClickListener { finish() }
    }

    private fun header(text: String) = TextView(this).apply {
        this.text = text; setTextColor(if (light) 0xFF6D6D72.toInt() else 0xFFB3B3B8.toInt())
        typeface = tfDispSemi; setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.setMargins(dp(32), dp(20), dp(32), dp(3)); layoutParams = lp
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
            background = GradientDrawable().apply { setColor(GROUP); cornerRadius = dp(12).toFloat() }
            clipToOutline = true
        }
        val lp = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        lp.setMargins(dp(16), 0, dp(16), 0); g.layoutParams = lp
        parent.addView(g)
        return g
    }

    /** The "Searching for receivers…" placeholder row shown until a device is found. */
    private fun searchingRow(): View {
        val row = rowBase()
        row.addView(TextView(this).apply {
            text = "Searching for receivers\u2026"; setTextColor(VALUE); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        return row
    }

    private fun rowBase() = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(54); setPadding(dp(16), dp(8), dp(16), dp(8))
    }

    private fun deviceRow(device: AirPlayDevice): View {
        val row = rowBase()
        // AirPlay glyph (reuse the chevron-less look: a TV-ish icon would need an asset; a simple
        // leading blue dot keeps it iOS-like without a new drawable).
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_check_circle)
            imageTintList = android.content.res.ColorStateList.valueOf(BLUE)
            alpha = 0.9f
        }, LinearLayout.LayoutParams(dp(22), dp(22)))

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(TextView(this).apply {
            text = device.name; setTextColor(LABEL); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); includeFontPadding = false
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        })
        val sub = device.host?.let { "$it:${device.port}" } ?: "resolving\u2026"
        col.addView(TextView(this).apply {
            text = sub; setTextColor(VALUE); typeface = tfReg
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f); includeFontPadding = false
            val lp = LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT); lp.topMargin = dp(2); layoutParams = lp
        })
        row.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = dp(12) })

        row.addView(ImageView(this).apply { setImageResource(R.drawable.ic_chevron) },
            LinearLayout.LayoutParams(dp(13), dp(13)).apply { gravity = Gravity.CENTER_VERTICAL })

        row.isClickable = true
        row.isEnabled = device.isResolved
        row.setOnClickListener { if (device.isResolved) castTo(device) }
        return row
    }

    private fun renderList() {
        listGroup.removeAllViews()
        if (devices.isEmpty()) {
            listGroup.addView(searchingRow())
            return
        }
        var first = true
        for (device in devices.values) {
            if (!first) {
                listGroup.addView(View(this).apply { setBackgroundColor(DIVIDER) },
                    LinearLayout.LayoutParams(MATCH_PARENT, (d * 0.5f).toInt().coerceAtLeast(1)).apply {
                        setMargins(dp(16), 0, dp(16), 0)
                    })
            }
            first = false
            listGroup.addView(deviceRow(device))
        }
        listGroup.silenceTapSounds()
    }

    private fun setStatus(text: String?, error: Boolean = false) {
        if (text == null) { statusText.visibility = View.GONE; return }
        statusText.text = text
        statusText.setTextColor(if (error) (if (light) 0xFFFF3B30.toInt() else 0xFFFF453A.toInt()) else VALUE)
        statusText.visibility = View.VISIBLE
    }

    // ---------------- Casting ----------------

    private var castJob: Job? = null

    private fun castTo(device: AirPlayDevice) {
        if (casting) return
        casting = true
        setStatus("Casting to ${device.name}\u2026")
        castJob?.cancel()
        castJob = lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                val sender = AirPlaySender.create(this@AirPlayActivity)
                sender.start(device)
                val jpeg = currentSlideJpeg()
                val r = sender.sendPhoto(jpeg, "Dissolve")
                r
            }
            casting = false
            // Inline status AND a toast: on a frame with several receivers the status line can sit
            // below the list, so the toast guarantees the outcome is visible wherever the user tapped.
            val msg: String
            val err: Boolean
            when (result) {
                AirPlaySender.CastResult.OK -> {
                    msg = "Showing the current photo on ${device.name}."; err = false
                }
                AirPlaySender.CastResult.NEEDS_PAIRING -> {
                    msg = "${device.name} needs pairing \u2014 not supported yet."; err = true
                    showPairingAlert(device)
                }
                AirPlaySender.CastResult.UNREACHABLE ->
                    { msg = "Couldn\u2019t reach ${device.name}. Make sure it\u2019s awake and on this Wi\u2011Fi."; err = true }
                AirPlaySender.CastResult.FAILED ->
                    { msg = "${device.name} didn\u2019t accept the photo."; err = true }
            }
            setStatus(msg, error = err)
            if (result != AirPlaySender.CastResult.NEEDS_PAIRING) {
                android.widget.Toast.makeText(this@AirPlayActivity, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showPairingAlert(device: AirPlayDevice) {
        IosAlert.show(
            context = this,
            light = light,
            tfTitle = tfSemi,
            tfBody = tfReg,
            tfButton = tfSemi,
            title = "Pairing required",
            message = "${device.name} requires AirPlay pairing, which Cloudy doesn\u2019t support yet. " +
                "Casting works with older Apple TVs, or when the receiver is set to allow access to " +
                "anyone on the network (AirPlay settings \u2192 Allow Access).",
            destructiveLabel = "OK",
            destructiveColor = BLUE,
            onConfirm = {}
        )
    }

    /**
     * JPEG bytes to cast: the current/last slide if the frame has shown one and it is cached, else a
     * generated "Cloudy Photos" test card (so the feature is demonstrable even before any slideshow).
     * Reads the already-encoded cached thumbnail directly — no decode needed for the common path.
     */
    private fun currentSlideJpeg(): ByteArray {
        val id = prefs.lastFrameId
        if (id.isNotBlank()) {
            val f = ThumbStore.file(this, id)
            if (f.exists() && f.length() > 0L) {
                try {
                    // Validate it decodes as an image; if cache is corrupt, fall through to the test card.
                    if (BitmapFactory.decodeFile(f.absolutePath) != null) return f.readBytes()
                } catch (_: Throwable) {}
            }
        }
        return testCardJpeg()
    }

    /** A self-contained placeholder still (gradient + wordmark), encoded to JPEG. Not a user photo. */
    private fun testCardJpeg(): ByteArray {
        val w = 1280; val h = 800
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val cv = Canvas(bmp)
        val bg = Paint().apply {
            shader = LinearGradient(0f, 0f, w.toFloat(), h.toFloat(),
                0xFF1C2230.toInt(), 0xFF0A0C12.toInt(), Shader.TileMode.CLAMP)
        }
        cv.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)
        val title = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE; textAlign = Paint.Align.CENTER
            textSize = 92f; typeface = tfBold
        }
        val sub = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF9AA0AA.toInt(); textAlign = Paint.Align.CENTER
            textSize = 40f; typeface = tfReg
        }
        cv.drawText("Cloudy Photos", w / 2f, h / 2f - 10f, title)
        cv.drawText("AirPlay test card", w / 2f, h / 2f + 56f, sub)
        return ByteArrayOutputStream().use { bos ->
            bmp.compress(Bitmap.CompressFormat.JPEG, 90, bos)
            bmp.recycle()
            bos.toByteArray()
        }
    }

    // ---------------- Discovery lifecycle ----------------

    private val discoveryListener = object : AirPlayDiscovery.Listener {
        override fun onDeviceFound(device: AirPlayDevice) {
            if (!device.isScreen) return   // screens only (Apple TV / Mac), not audio speakers
            runOnUiThread {
                devices[device.name] = device
                renderList()
            }
        }
        override fun onDeviceLost(device: AirPlayDevice) {
            runOnUiThread {
                devices.remove(device.name)
                renderList()
            }
        }
        override fun onError(message: String) {
            runOnUiThread { setStatus("Discovery error: $message", error = true) }
        }
    }

    override fun onStart() {
        super.onStart()
        devices.clear()
        renderList()
        discovery = AirPlayDiscovery(this).also { it.start(discoveryListener) }
    }

    override fun onStop() {
        super.onStop()
        discovery?.stop()
        discovery = null
        castJob?.cancel()
        casting = false
    }

    // After a stretch of no interaction, return to the frame so the device never sits on this screen.
    private var idleJob: Job? = null
    private fun resetIdle() {
        idleJob?.cancel()
        idleJob = lifecycleScope.launch { kotlinx.coroutines.delay(60_000); finish() }
    }
    override fun onUserInteraction() { super.onUserInteraction(); resetIdle() }
    override fun onResume() { super.onResume(); resetIdle() }
    override fun onPause() { super.onPause(); idleJob?.cancel() }
}
