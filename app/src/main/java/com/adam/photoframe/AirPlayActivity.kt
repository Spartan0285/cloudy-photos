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
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.res.ResourcesCompat
import androidx.lifecycle.lifecycleScope
import com.adam.photoframe.airplay.AirPlay2Link
import com.adam.photoframe.airplay.AirPlayDevice
import com.adam.photoframe.airplay.AirPlayDiscovery
import com.adam.photoframe.airplay.AirPlaySender
import com.adam.photoframe.airplay.AirPlayStore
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
        // Fall back to the default face instead of !! — a null font load would otherwise crash
        // onCreate (and this app is the device HOME launcher).
        val def = android.graphics.Typeface.DEFAULT
        tfReg = ResourcesCompat.getFont(this, R.font.sf_pro_text_regular) ?: def
        tfMed = ResourcesCompat.getFont(this, R.font.sf_pro_text_medium) ?: def
        tfSemi = ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold) ?: def
        tfDispSemi = ResourcesCompat.getFont(this, R.font.sf_pro_display_semibold) ?: def
        tfBold = ResourcesCompat.getFont(this, R.font.sf_pro_display_bold) ?: def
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
            "on your Wi\u2011Fi. Beta: the first time you pick a TV it shows a 4\u2011digit code to enter here; " +
            "after that it reconnects on its own."))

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
    private var pairLink: AirPlay2Link? = null

    private fun deviceId(device: AirPlayDevice): String = device.txt["deviceid"] ?: device.name

    /**
     * Tap a receiver: if we already hold its pairing, run pair-verify; otherwise ask the TV to show
     * its code, prompt for it, and run the full PIN pair-setup. Verbose detail is in logcat (AirPlay2).
     */
    private fun castTo(device: AirPlayDevice) {
        if (casting) return
        casting = true
        idleJob?.cancel()
        val id = deviceId(device)
        AirPlayStore.pairing(this, id)?.let { verifyOnly(device, id, it); return }

        setStatus("Starting pairing with ${device.name}\u2026")
        castJob?.cancel()
        castJob = lifecycleScope.launch {
            val link = AirPlay2Link(device.host ?: "", device.port)
            val started = withContext(Dispatchers.IO) {
                try { link.connect(); link.pairPinStart() }
                catch (t: Throwable) { android.util.Log.w("AirPlay2", "pin-start failed", t); false }
            }
            if (!started) {
                link.close(); casting = false
                setStatus("Couldn\u2019t reach ${device.name}", error = true); return@launch
            }
            pairLink = link
            promptPin(device, id)
        }
    }

    private fun promptPin(device: AirPlayDevice, id: String) {
        val field = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            hint = "0000"; setTextColor(LABEL); setHintTextColor(VALUE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f); letterSpacing = 0.3f
            filters = arrayOf(android.text.InputFilter.LengthFilter(4))
            setPadding(dp(24), dp(10), dp(24), dp(10))
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Pair with ${device.name}")
            .setMessage("Enter the 4\u2011digit code shown on the TV.")
            .setView(field)
            .setCancelable(true)
            .setOnCancelListener { cancelPairing(null) }
            .setNegativeButton("Cancel") { _, _ -> cancelPairing(null) }
            .setPositiveButton("Pair") { _, _ ->
                val pin = field.text?.toString()?.trim().orEmpty()
                if (pin.length < 4) cancelPairing("Need the 4\u2011digit code") else completePairing(device, id, pin)
            }
            .show()
    }

    private fun cancelPairing(message: String?) {
        pairLink?.close(); pairLink = null; casting = false
        setStatus(message, error = message != null)
    }

    private fun completePairing(device: AirPlayDevice, id: String, pin: String) {
        setStatus("Pairing with ${device.name}\u2026")
        castJob = lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val cid = AirPlayStore.clientId(this@AirPlayActivity)
                val ltsk = AirPlayStore.clientLtsk(this@AirPlayActivity)
                try {
                    val creds = pairLink?.pairSetupPin(pin, cid, ltsk) ?: return@withContext false
                    AirPlayStore.savePairing(this@AirPlayActivity, id, creds)
                    pairLink?.close()
                    // Verify on a fresh connection, exactly as a normal later session would.
                    val vlink = AirPlay2Link(device.host ?: "", device.port)
                    try { vlink.connect(); vlink.pairVerify(cid, ltsk, creds) } finally { vlink.close() }
                } catch (t: Throwable) {
                    android.util.Log.w("AirPlay2", "pairing error", t); false
                } finally { pairLink?.close(); pairLink = null }
            }
            casting = false
            if (!ok) AirPlayStore.forgetPairing(this@AirPlayActivity, id)
            report(ok, device, paired = true)
        }
    }

    private fun verifyOnly(device: AirPlayDevice, id: String, creds: com.adam.photoframe.airplay.PairCreds) {
        setStatus("Connecting to ${device.name}\u2026")
        castJob?.cancel()
        castJob = lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val link = AirPlay2Link(device.host ?: "", device.port)
                try {
                    link.connect()
                    link.pairVerify(AirPlayStore.clientId(this@AirPlayActivity),
                        AirPlayStore.clientLtsk(this@AirPlayActivity), creds)
                } catch (t: Throwable) {
                    android.util.Log.w("AirPlay2", "verify error", t); false
                } finally { link.close() }
            }
            casting = false
            if (!ok) AirPlayStore.forgetPairing(this@AirPlayActivity, id)
            report(ok, device, paired = false)
        }
    }

    private fun report(ok: Boolean, device: AirPlayDevice, paired: Boolean) {
        val msg = when {
            ok && paired -> "Paired & verified \u2014 ${device.name}"
            ok -> "Connected \u2014 ${device.name}"
            else -> "Couldn\u2019t pair with ${device.name} \u2014 check the code and try again"
        }
        setStatus(msg, error = !ok)
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()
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
