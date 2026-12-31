package com.adam.photoframe

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.adam.photoframe.airplay.AirPlay2Link
import com.adam.photoframe.airplay.AirPlayDevice
import com.adam.photoframe.airplay.AirPlayDiscovery
import com.adam.photoframe.airplay.AirPlayStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Shared AirPlay/live-canvas controller used by any screen that casts (the slideshow and the Library
 * viewer). Owns the [AirPlay2Caster], receiver discovery, the connect/PIN-pair flow, the dark
 * "Playing on <TV>" cover, and the feed into the live canvas. Each host supplies its own receiver-list
 * UI (which calls [connect]/[stop]) and its own feed source (photos / video frames); everything else is
 * here so the two screens stay in step.
 */
class CastController(private val act: AppCompatActivity, private val overlayRoot: ViewGroup) {

    val caster = AirPlay2Caster(act, act.lifecycleScope).apply {
        onInterrupted = {
            setOverlay(false)
            IosToast.show(act, "AirPlay disconnected")
        }
    }
    val devices = LinkedHashMap<String, AirPlayDevice>()
    var connecting: String? = null; private set

    val casting: Boolean get() = caster.casting
    val castingName: String? get() = caster.device?.name

    private var discovery: AirPlayDiscovery? = null
    private val tfSemi by lazy { androidx.core.content.res.ResourcesCompat.getFont(act, R.font.sf_pro_text_semibold) ?: Typeface.DEFAULT }
    private val tfReg by lazy { androidx.core.content.res.ResourcesCompat.getFont(act, R.font.sf_pro_text_regular) ?: Typeface.DEFAULT }

    private fun dp(v: Int) = (act.resources.displayMetrics.density * v).toInt()

    // ---- discovery ---------------------------------------------------------------------------

    /** Start scanning for screen receivers; [onChange] fires (on the main thread) as the set changes. */
    fun startDiscovery(onChange: () -> Unit) {
        devices.clear()
        discovery = AirPlayDiscovery(act).also {
            it.start(object : AirPlayDiscovery.Listener {
                override fun onDeviceFound(device: AirPlayDevice) {
                    if (!device.isScreen) return
                    act.runOnUiThread { devices[device.name] = device; onChange() }
                }
                override fun onDeviceLost(device: AirPlayDevice) {
                    act.runOnUiThread { devices.remove(device.name); onChange() }
                }
            })
        }
    }

    fun stopDiscovery() { try { discovery?.stop() } catch (_: Exception) {}; discovery = null }

    // ---- connect / pair ----------------------------------------------------------------------

    /**
     * Connect to [device]: cast straight away if we already hold its pairing, else run the PIN pairing
     * first. [onState] fires whenever [connecting] changes so the host can refresh its rows; [onConnected]
     * fires once the cast is live (the host then pushes its current content); [onFailed] carries a message.
     */
    fun connect(device: AirPlayDevice, firstJpeg: ByteArray?, slideSeconds: Int,
                onState: () -> Unit, onConnected: () -> Unit, onFailed: (String) -> Unit,
                showOverlay: Boolean = true) {
        if (connecting != null) return
        val id = device.txt["deviceid"] ?: device.name
        connecting = device.name
        onState()
        startWithPairing(firstJpeg,
            start = { image, done -> caster.start(device, image, slideSeconds, done) },
            pair = { resume -> beginPairing(device, id, resume, onState, onFailed) },
            finish = { result ->
                connecting = null
                onState()
                when (result) {
                    AirPlay2Caster.Result.OK -> {
                        if (showOverlay) setOverlay(true, device.name)
                        onConnected()
                    }
                    AirPlay2Caster.Result.NEEDS_PAIRING -> onFailed("Pairing could not be verified. Please reconnect.")
                    AirPlay2Caster.Result.UNREACHABLE -> onFailed("Couldn’t reach ${device.name}. Check Wi-Fi and try again.")
                    AirPlay2Caster.Result.NO_IMAGE -> onFailed("Wait for a photo to load, then try AirPlay again.")
                    AirPlay2Caster.Result.ENCODER -> onFailed("This frame couldn’t prepare the video stream.")
                    AirPlay2Caster.Result.NO_PLAYBACK -> onFailed("TV connected but didn’t load video. Check that both devices share Wi-Fi.")
                    AirPlay2Caster.Result.FAILED -> onFailed("AirPlay setup with ${device.name} failed. Please reconnect.")
                }
            })
    }

    fun stop() { caster.stop(); setOverlay(false) }

    private fun beginPairing(device: AirPlayDevice, id: String, resumeCast: () -> Unit,
                             onState: () -> Unit, onFailed: (String) -> Unit) {
        act.lifecycleScope.launch {
            val link = AirPlay2Link(device.host ?: "", device.port)
            val started = withContext(Dispatchers.IO) {
                try { link.connect(); link.pairPinStart() }
                catch (t: Throwable) { android.util.Log.w("AirPlay2", "pin-start failed", t); false }
            }
            if (!started) {
                withContext(Dispatchers.IO) { try { link.close() } catch (_: Exception) {} }
                connecting = null; onState(); onFailed("Couldn\u2019t reach ${device.name}"); return@launch
            }
            promptPin(device, id, link, resumeCast, onState, onFailed)
        }
    }

    private fun promptPin(device: AirPlayDevice, id: String, link: AirPlay2Link, resumeCast: () -> Unit,
                          onState: () -> Unit, onFailed: (String) -> Unit) {
        val cancel = {
            act.lifecycleScope.launch { withContext(Dispatchers.IO) { try { link.close() } catch (_: Exception) {} } }
            connecting = null; onState()
        }
        IosAlert.showInput(
            context = act, light = Prefs(act).lightMode,
            tfTitle = tfSemi, tfBody = tfReg, tfButton = tfSemi,
            title = "Pair with ${device.name}",
            message = "Enter the 4\u2011digit code shown on the TV.",
            hint = "0000", maxLen = 4, confirmLabel = "Pair",
            onConfirm = { pin ->
                if (pin.length < 4) { cancel(); onFailed("Need the 4\u2011digit code") }
                else completePairing(device, id, pin, link, resumeCast, onState, onFailed)
            },
            onCancel = { cancel() },
        )
    }

    private fun completePairing(device: AirPlayDevice, id: String, pin: String, link: AirPlay2Link,
                                resumeCast: () -> Unit, onState: () -> Unit, onFailed: (String) -> Unit) {
        act.lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val cid = AirPlayStore.clientId(act); val ltsk = AirPlayStore.clientLtsk(act)
                try {
                    val creds = link.pairSetupPin(pin, cid, ltsk) ?: return@withContext false
                    AirPlayStore.savePairing(act, id, creds); true
                } catch (t: Throwable) { android.util.Log.w("AirPlay2", "pairing error", t); false }
                finally { try { link.close() } catch (_: Exception) {} }
            }
            if (ok) resumeCast()
            else { connecting = null; AirPlayStore.forgetPairing(act, id); onState()
                onFailed("Pairing with ${device.name} failed \u2014 check the code and try again") }
        }
    }

    // ---- feed into the live canvas -----------------------------------------------------------

    fun sendPhoto(a: Bitmap?, b: Bitmap?) = caster.sendSlide(a, b)
    fun sendVideoFrame(frame: Bitmap?) = caster.sendVideoFrame(frame)
    fun endVideo() = caster.endVideo()

    // ---- the dark "Playing on <TV>" cover ----------------------------------------------------

    private var overlay: View? = null
    private var overlayLabel: TextView? = null

    fun overlayVisible(): Boolean = overlay?.visibility == View.VISIBLE

    /** iOS-style AirPlay cover: the content is on the TV, not here. A glass Disconnect button stops. */
    fun setOverlay(on: Boolean, name: String? = null) {
        if (on) {
            val ov = overlay ?: buildOverlay().also { overlay = it; overlayRoot.addView(it) }
            overlayLabel?.text = "Playing on ${name?.takeUnless { it.isBlank() } ?: "Apple TV"}"
            ov.bringToFront(); ov.visibility = View.VISIBLE
            ov.animate().cancel(); ov.alpha = 0f
            ov.animate().alpha(1f).setDuration(320).start()
        } else {
            val ov = overlay ?: return
            ov.animate().cancel()
            ov.animate().alpha(0f).setDuration(280).withEndAction { ov.visibility = View.GONE }.start()
        }
    }

    private fun buildOverlay(): View {
        fun centered(top: Int) = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(top)
        }
        val wrap = FrameLayout(act).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(0xFF0B0B0C.toInt())
            isClickable = true; isFocusable = true
            clipChildren = false; clipToPadding = false
        }
        val col = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false; clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        col.addView(ImageView(act).apply {
            setImageResource(R.drawable.ic_airplay); setColorFilter(Color.WHITE)
            layoutParams = centered(0).apply { width = dp(80); height = dp(80) }
        })
        overlayLabel = TextView(act).apply {
            setTextColor(Color.WHITE); textSize = 22f; typeface = tfSemi
            gravity = Gravity.CENTER; layoutParams = centered(22)
        }
        col.addView(overlayLabel)
        col.addView(TextView(act).apply {
            text = "Disconnect"; setTextColor(Color.WHITE); textSize = 16f
            typeface = tfSemi; gravity = Gravity.CENTER
            setPadding(dp(30), dp(12), dp(30), dp(13)); layoutParams = centered(26)
            isClickable = true; isFocusable = true
            setOnClickListener { stop() }
            Glass.glassPill(this, false)
        })
        wrap.addView(col)
        return wrap
    }
}

// Hold the original image and callbacks for this attempt only, across the asynchronous PIN prompt.
// Saved credentials can expire. Allow one fresh pairing, never a repeating prompt.
internal fun startWithPairing(
    firstJpeg: ByteArray?,
    start: (ByteArray, (AirPlay2Caster.Result) -> Unit) -> Unit,
    pair: (() -> Unit) -> Unit,
    finish: (AirPlay2Caster.Result) -> Unit
) {
    if (firstJpeg == null || firstJpeg.isEmpty()) return finish(AirPlay2Caster.Result.NO_IMAGE)
    start(firstJpeg) { result ->
        if (result == AirPlay2Caster.Result.NEEDS_PAIRING) {
            pair { start(firstJpeg, finish) }
        } else finish(result)
    }
}
