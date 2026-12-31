package com.adam.photoframe

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.PointF
import android.net.wifi.WifiManager
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.adam.photoframe.airplay.AirPlayDevice
import com.adam.photoframe.airplay.AirPlayReceiver
import com.adam.photoframe.airplay.AirPlaySender
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import coil.ImageLoader
import coil.request.ImageRequest
import coil.size.Scale
import com.adam.photoframe.databinding.ActivitySlideshowBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.random.Random

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class SlideshowActivity : AppCompatActivity() {

    private lateinit var b: ActivitySlideshowBinding
    private lateinit var prefs: Prefs
    private lateinit var repo: PhotoRepository
    private lateinit var loader: ImageLoader

    private var slideshowJob: Job? = null
    private var weather: WeatherService.Weather? = null
    private var showingFront = true
    private var activityJob: Job? = null

    private var barHideJob: Job? = null
    private var morphHost: FrameLayout? = null   // the open Wi-Fi picker (morphed from the toolbar)
    private var morphGlass: ImageView? = null       // open morph card's glass layer, refreshed each slide
    private var morphRadius = 0f                     // open morph card's corner radius (pill for brightness)
    private var clockJob: Job? = null
    private var clockHideJob: Job? = null
    private var weatherJob: Job? = null
    private var player: ExoPlayer? = null

    // Per-moment mute override for the current video. Videos play muted by default; the toolbar mute
    // button toggles this while a clip is on screen. Reset to muted whenever a new clip starts.
    private var videoMuted = true
    // The id of the photo/video currently on screen, for the double-tap "open in Library" gesture.
    @Volatile private var currentPhotoId: String? = null
    private var castBmpA: Bitmap? = null          // the live slide's bitmaps, so a fresh cast starts on it
    private var castBmpB: Bitmap? = null

    // AirPlay RECEIVER: the frame advertises itself as a full AirPlay-2 receiver
    // via the ported PhairPlay subsystem (mDNS + RTSP + HomeKit pairing + native FairPlay). An
    // incoming still is shown full-screen over the slideshow; screen mirroring and AirPlay video-URL
    // playback decode onto an overlay Surface. Crash-safe (the frame is the HOME launcher) — see
    // airplay/AirPlayReceiverHost.kt and the com.phairplay.* port.
    private var airplayHost: com.adam.photoframe.airplay.AirPlayReceiverHost? = null
    private var receivedPhotoView: ImageView? = null
    private val dismissReceivedRun = Runnable { dismissReceivedPhoto() }

    // AirPlay: the shared controller owns the caster, discovery, the connect/pair flow and the overlay.
    // This screen keeps its own morph receiver-list UI, which calls into the controller.
    private val cast by lazy { CastController(this, b.root) }

    // Night dimming: wake to full brightness on a tap, re-dim 3 min after the last interaction.
    private var lastInteraction = 0L
    private val wakeMs = 3 * 60_000L
    private val redimRun = Runnable { applyBrightness() }
    private var activeDialog: android.app.Dialog? = null   // open Wi-Fi password sheet, dismissed on destroy

    // Manual navigation: a swipe sends +1 (next) / -1 (prev); the slideshow wait resumes on it.
    private var slideIndex = 0
    private val navChannel = Channel<Int>(Channel.CONFLATED)
    /** A fresh (unexpired-URL) playlist produced by a background refresh, for the slide loop to pick up. */
    private var displayedRevision = -1L
    private var displayedHidden = emptySet<String>()
    private val gestureDetector by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            // onSingleTapConfirmed (not onSingleTapUp) so a double-tap doesn't also toggle the chrome:
            // a single tap still reveals it (after the brief double-tap window), preserving behavior.
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (prefs.clockHideUntilTap) revealClock() else showTopBar(); return true
            }
            // Double-tap a photo → open that exact photo full-screen in the Library (quick way to e.g.
            // hide a photo you just saw on the frame). Ignored while a morph card / dialog is open.
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (morphHost == null) openCurrentInLibrary(); return true
            }
            override fun onLongPress(e: MotionEvent) { showTopBar() }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x; val dy = e2.y - e1.y
                if (kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.4f &&
                    kotlin.math.abs(dx) > dp(60) && kotlin.math.abs(vx) > 220f) {
                    navigate(if (dx < 0) 1 else -1); return true
                }
                return false
            }
        })
    }

    /** Feed every touch to the gesture detector first, then let normal dispatch proceed. This way a
     *  swipe is recognised even over the PlayerView or other children that would consume it. */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            // Collapse the fanned-out tab bar when the user touches anywhere else on the screen.
            if (::b.isInitialized && b.frameTabs.isExpanded() && !hitsTabBar(ev)) b.frameTabs.collapseIfExpanded()
            // Wake the frame to full brightness on any touch during night dimming; re-dim 3 min later.
            lastInteraction = System.currentTimeMillis()
            if (::b.isInitialized && prefs.nightDimEnabled && inNightWindow()) {
                applyBrightness()
                b.root.removeCallbacks(redimRun)
                b.root.postDelayed(redimRun, wakeMs)
            }
        }
        gestureDetector.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    private fun hitsTabBar(ev: MotionEvent): Boolean {
        val r = android.graphics.Rect()
        b.frameTabs.getGlobalVisibleRect(r)
        return r.contains(ev.rawX.toInt(), ev.rawY.toInt())
    }

    private val tfSemi by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold) }
    private val tfRegular by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_regular) }

    private val durSecs = listOf(5, 10, 15, 30, 45, 60, 120, 300, 600, 1800, 3600)
    private val durLabels = listOf("5 seconds", "10 seconds", "15 seconds", "30 seconds", "45 seconds",
        "1 minute", "2 minutes", "5 minutes", "10 minutes", "30 minutes", "1 hour")
    private val transitionNames = listOf("Ken Burns", "Crossfade", "Dissolve", "Slide", "None")
    private var topBarUp = false
    private var glassBackdrop: android.graphics.Bitmap? = null

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private var clockRevealed = false

    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        b = ActivitySlideshowBinding.inflate(layoutInflater)
        setContentView(b.root)
        b.root.silenceTapSounds()   // no system click sound on chrome taps
        Glass.glassCircle(b.activityReactionCircle, false)   // frosted liquid-glass bubble for reactions (frame is dark)
        prefs = Prefs(this)
        repo = (application as CloudyApp).repository
        // One-time cache reset after a thumbnail-handling change, so stale wrong-oriented local
        // thumbnails are purged and regenerated correctly on next view.
        if (prefs.thumbCacheVersion < Prefs.THUMB_CACHE_VERSION) {
            prefs.thumbCacheVersion = Prefs.THUMB_CACHE_VERSION
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                Storage.clearCache(applicationContext)
                // Photo-list caches stored the raw (wrong-orientation) dimensions; drop them so the
                // next fetch re-saves each photo with the medium derivative's correct dims.
                AlbumCache.clearAll(applicationContext)
                repo.clear()
            }
        }
        loader = (application as CloudyApp).slideshowLoader

        goImmersive()
        acquireLocks()
        applyBrightness()
        ensureStorageAccess()

        b.root.silenceTapSounds()
        // Swipes are fed through the Activity's dispatchTouchEvent (below), not a root OnTouchListener,
        // so the gesture detector sees every touch even when the PlayerView (video) is on top and would
        // otherwise consume the swipe before it reached the root.
        b.btnSettings.setOnClickListener { openSettings() }
        // Same glass edge glow as the widget cards, at 50%, on the round chrome buttons.
        b.settingsWrap.foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f)
        b.playPauseWrap.foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f)
        b.muteWrap.foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f)   // mute (video only)
        b.quickWrap.foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f)   // duration/transition/brightness pill
        // Shared condensed→fan-out tab bar. On the Frame screen, picking Frame just hides chrome.
        b.frameTabs.bind(FrameTabsView.Tab.FRAME) { tab ->
            when (tab) {
                FrameTabsView.Tab.FRAME -> hideTopBar()
                FrameTabsView.Tab.LIBRARY -> { FrameTabsView.openOnNextArrival = true; openGallery(false) }
                FrameTabsView.Tab.ALBUMS -> { FrameTabsView.openOnNextArrival = true; openGallery(true) }
                FrameTabsView.Tab.WIDGETS -> openWidgets()
            }
        }
        // Grow/shrink the settings gear (and play/pause) in lock-step with the tab group's open/close
        // animation, so they stay matched in height the whole time. Scale from the BOTTOM so they grow
        // upward exactly like the bar (bottom edge fixed). 66/48 = the fanned/condensed height ratio.
        b.frameTabs.onProgress = { p -> tabProgress = p; applyChromeScale() }
        b.btnDuration.setOnClickListener { showDurationMenu() }
        b.btnTransition.setOnClickListener { showTransitionMenu() }
        b.btnBrightness.setOnClickListener { showBrightnessMorph() }
        b.wifiSignal.isSoundEffectsEnabled = false
        b.wifiSignal.setOnClickListener { showWifiCard() }
        b.btnAirplay.setOnClickListener { showAirplayCard() }
        b.btnPlayPause.setOnClickListener { togglePlayPause() }
        b.btnMute.setOnClickListener { toggleMute() }
        b.hintAdd.setOnClickListener { openAddAlbum() }
        clipRound(b.newBannerThumb, dp(12))
        b.newBanner.setOnClickListener { it.visibility = View.GONE; openGallery(false) }

        startNightDimLoop()
        startUpdateLoop()
    }

    override fun onResume() {
        super.onResume()
        goImmersive()
        lastInteraction = System.currentTimeMillis()   // returning to the frame counts as a wake
        applyBrightness()
        // Returning to the frame: immersive — chrome hidden, bar condensed. (The "arrive fanned out"
        // continuity is for the gallery screens, where the bar is always visible; the Frame stays clean.)
        FrameTabsView.openOnNextArrival = false
        if (FrameTabsView.closeOnNextArrival) {
            FrameTabsView.closeOnNextArrival = false
            playFrameCloseIntro()
        } else {
            topBarUp = false
            b.chrome.visibility = View.INVISIBLE
            b.frameTabs.collapse()
        }
        applyClockPosition()
        startClock()
        startSlideshow()
        startWeatherLoop()
        refreshUpdateDot()
        b.wifiSignal.refresh()
        startAirPlayReceiver()
    }

    private var wifiJob: Job? = null
    private var updateJob: Job? = null
    /** Always-on loop: periodically checks GitHub for a newer release, drives the gear badge, and
     *  (inside the user's overnight window, with auto-update on) installs it — silently via root on
     *  the gift frame, or leaving the badge for a one-tap install elsewhere. See [UpdateManager]. */
    private fun startUpdateLoop() {
        updateJob?.cancel()
        updateJob = lifecycleScope.launch {
            while (isActive) {
                try { UpdateManager.tick(this@SlideshowActivity, prefs, this) }
                catch (t: Throwable) { Log.w("Update", "tick failed", t) }
                refreshUpdateDot()
                delay(30 * 60_000L)   // re-evaluate every 30 min
            }
        }
    }

    /** Show the red dot on the gear only while a version newer than the installed one is waiting.
     *  (hasPendingUpdate also clears a stale pref, so the badge drops as soon as we're on that version.) */
    private fun refreshUpdateDot() {
        b.updateDot.visibility = if (UpdateManager.hasPendingUpdate(this, prefs)) View.VISIBLE else View.GONE
    }

    override fun onPause() {
        super.onPause()
        clockJob?.cancel()
        if (wifiJob != null) dismissMorph()
        slideshowJob?.cancel()
        b.curtain.animate().cancel()
        b.curtain.alpha = 0f
        activityJob?.cancel(); b.activityOverlay.visibility = View.GONE
        b.root.removeCallbacks(redimRun)   // don't let the 3-min re-dim fire while another screen is up
        player?.pause()
        cast.stopDiscovery()
        stopAirPlayReceiver()
    }
    override fun onDestroy() { super.onDestroy(); updateJob?.cancel(); try { cast.stop() } catch (_: Throwable) {}; b.root.removeCallbacks(redimRun); try { activeDialog?.dismiss() } catch (_: Exception) {}; releaseLocks(); player?.release(); player = null; stopAirPlayReceiver() }

    // ---------------- AirPlay receiver (incoming photos) ----------------

    /** Advertise the frame as a full AirPlay-2 receiver and display incoming
     *  photos / video / screen-mirroring. Idempotent; any failure is logged, never thrown (this
     *  Activity is the device launcher). Drives the ported PhairPlay receiver via AirPlayReceiverHost. */
    private fun startAirPlayReceiver() {
        if (!prefs.airPlayReceiving || airplayHost != null) return
        try {
            val host = com.adam.photoframe.airplay.AirPlayReceiverHost(
                activity = this,
                displayName = prefs.airPlayName,
                root = b.root,
                onPhoto = { bmp -> showReceivedPhoto(bmp) },
                onPhotoCleared = { dismissReceivedPhoto() },
                onVideo = { active ->
                    if (active) {
                        slideshowJob?.cancel()
                        player?.pause()
                        activityJob?.cancel()
                    } else if (airplayHost != null && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
                        startSlideshow()
                    }
                }
            )
            airplayHost = host
            host.start()
        } catch (t: Throwable) {
            Log.w("AirPlayRx", "start receiver failed", t)
            airplayHost = null
        }
    }

    private fun stopAirPlayReceiver() {
        try { airplayHost?.stop() } catch (_: Throwable) {}
        airplayHost = null
        dismissReceivedPhoto()
    }

    /** Full-screen (fit, black bars) overlay of an AirPlay'd still, held over the slideshow until the
     *  next still, a sender POST /stop, or an idle timeout, then faded away to reveal the slideshow. */
    private fun showReceivedPhoto(bmp: Bitmap) {
        val view = receivedPhotoView ?: ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(0xFF000000.toInt())
            scaleType = ImageView.ScaleType.FIT_CENTER
            alpha = 0f
            b.root.addView(this)
            receivedPhotoView = this
        }
        view.bringToFront()
        view.setImageBitmap(bmp)
        view.visibility = View.VISIBLE
        view.animate().cancel()
        view.animate().alpha(1f).setDuration(350).start()
        b.root.removeCallbacks(dismissReceivedRun)
        b.root.postDelayed(dismissReceivedRun, RECEIVED_PHOTO_HOLD_MS)
        Log.i("AirPlayRx", "showing received photo ${bmp.width}x${bmp.height}")
    }

    private fun dismissReceivedPhoto() {
        b.root.removeCallbacks(dismissReceivedRun)
        val view = receivedPhotoView ?: return
        view.animate().cancel()
        view.animate().alpha(0f).setDuration(350).withEndAction {
            view.visibility = View.GONE
            view.setImageBitmap(null)
        }.start()
    }

    private fun acquireLocks() {
        releaseLocks()   // avoid leaking the previous locks if onCreate runs again (config-change recreate)
        try {
            val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "PhotoFrame:wifi").apply { setReferenceCounted(false); acquire() }
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            wakeLock = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE, "PhotoFrame:screen").apply { setReferenceCounted(false); acquire() }
        } catch (e: Exception) { Log.w("Locks", "acquire failed", e) }
    }

    private fun releaseLocks() {
        try { wifiLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
        try { wakeLock?.takeIf { it.isHeld }?.release() } catch (_: Exception) {}
    }

    // ---------------- Clock position & visibility ----------------

    private fun applyClockPosition() {
        val d = resources.displayMetrics.density
        fun px(dp: Int) = (dp * d).toInt()
        val lp = b.clockBox.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = 0; lp.rightMargin = 0; lp.topMargin = 0; lp.bottomMargin = 0
        val inner: Int
        when (prefs.clockPosition) {
            // Top positions sit BELOW the top-right quick toolbar (spans ~22-80dp) so the date line
            // never tucks under it.
            1 -> { lp.gravity = Gravity.TOP or Gravity.START; lp.topMargin = px(88); lp.leftMargin = px(40); inner = Gravity.START }
            2 -> { lp.gravity = Gravity.TOP or Gravity.END; lp.topMargin = px(88); lp.rightMargin = px(40); inner = Gravity.END }
            3 -> { lp.gravity = Gravity.CENTER; inner = Gravity.CENTER_HORIZONTAL }
            4 -> { lp.gravity = Gravity.BOTTOM or Gravity.START; lp.bottomMargin = px(44); lp.leftMargin = px(40); inner = Gravity.START }
            5 -> { lp.gravity = Gravity.BOTTOM or Gravity.END; lp.bottomMargin = px(44); lp.rightMargin = px(40); inner = Gravity.END }
            else -> { lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; lp.topMargin = px(88); inner = Gravity.CENTER_HORIZONTAL }
        }
        b.clockBox.layoutParams = lp
        b.clockBox.gravity = inner
        b.lockDate.gravity = inner; b.clock.gravity = inner; b.weather.gravity = inner
    }

    /** Clock shows when: enabled, bar not up, and (not hide-until-tap OR currently revealed). */
    private fun refreshClock() {
        val show = prefs.showClock && (!prefs.clockHideUntilTap || clockRevealed)
        if (show && b.clockBox.visibility != View.VISIBLE) {
            b.clockBox.alpha = 0f; b.clockBox.visibility = View.VISIBLE
            b.clockBox.animate().alpha(1f).setDuration(260).start()
        } else if (!show && b.clockBox.visibility == View.VISIBLE) {
            b.clockBox.animate().alpha(0f).setDuration(260).withEndAction { b.clockBox.visibility = View.GONE }.start()
        }
    }

    private fun revealClock() {
        clockRevealed = true; refreshClock()
        clockHideJob?.cancel()
        clockHideJob = lifecycleScope.launch { delay(8000); clockRevealed = false; refreshClock() }
    }

    // ---------------- Tap-to-reveal chrome ----------------

    private fun showTopBar() {
        if (!topBarUp) {
            topBarUp = true
            b.frameTabs.collapse()   // the tab bar always starts condensed; tap it to fan out
            b.chrome.alpha = 0f; b.chrome.visibility = View.VISIBLE
            b.chrome.animate().alpha(1f).setDuration(220).start()
        }
        updatePlayPauseChrome()
        applyChromeGlass()
        b.wifiSignal.refresh()   // current signal each time the chrome appears
        barHideJob?.cancel()
        barHideJob = lifecycleScope.launch { delay(45_000); hideTopBar() }
    }

    /** Show a play/pause control (left of the gear) only while a video is on screen; keep its icon
     *  in step with the player. */
    private var tabProgress = 0f

    /** Grow the gear + play/pause in lock-step with the tab group (bottom-anchored, matched height).
     *  Re-appliable so play/pause, which is GONE until a video plays, picks up the current scale/pivot
     *  when it appears — otherwise it shows at the open-state scale with a stale (width-0) pivot and
     *  overlaps the gear. */
    private val chromeControls by lazy { arrayOf(b.settingsWrap, b.playPauseWrap, b.muteWrap) }

    private fun applyChromeScale() {
        // The wraps are laid out at the MAX (open-state) 66dp so the vector + glass rasterize at full
        // resolution; we scale DOWN to the 48dp resting size and back toward 1.0 as the tabs open.
        // Down-scaling a raster stays crisp (the old code scaled a 48dp raster UP to 66dp → blurry).
        val rest = 48f / 66f
        val s = rest + (1f - rest) * tabProgress
        for (w in chromeControls) {
            if (w.width == 0) continue
            w.pivotX = w.width / 2f
            w.pivotY = w.height.toFloat()
            w.scaleX = s; w.scaleY = s
        }
    }

    private fun updatePlayPauseChrome() {
        val onVideo = b.playerView.visibility == View.VISIBLE && b.playerView.alpha == 1f && player?.currentMediaItem != null
        b.playPauseWrap.visibility = if (onVideo) View.VISIBLE else View.GONE
        // The mute button lives (and is glassed) only while a video is on screen; hidden for photos.
        b.muteWrap.visibility = if (onVideo) View.VISIBLE else View.GONE
        if (onVideo) { b.playPauseWrap.post { applyChromeScale() }; b.muteWrap.post { applyChromeScale() } }
        if (onVideo) b.btnPlayPause.setImageResource(
            if (player?.isPlaying == true) R.drawable.ic_pause else R.drawable.ic_play
        )
        if (onVideo) updateMuteIcon()
    }

    private fun togglePlayPause() {
        val p = player ?: return
        if (p.isPlaying) p.pause() else p.play()
        b.btnPlayPause.setImageResource(if (p.isPlaying) R.drawable.ic_pause else R.drawable.ic_play)
        // keep the chrome up a bit longer after an interaction
        barHideJob?.cancel()
        barHideJob = lifecycleScope.launch { delay(45_000); hideTopBar() }
    }

    /** Speaker-off (muted) vs speaker-high (unmuted), reflecting the current override. */
    private fun updateMuteIcon() =
        b.btnMute.setImageResource(if (videoMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_high)

    /** Toggle audio on the CURRENT video only: unmute raises the player volume to full, mute drops it
     *  to 0. A per-moment override so the user can hear a clip they like; the next clip starts muted. */
    private fun toggleMute() {
        val p = player ?: return
        videoMuted = !videoMuted
        p.volume = if (videoMuted) 0f else 1f
        updateMuteIcon()
        barHideJob?.cancel()
        barHideJob = lifecycleScope.launch { delay(45_000); hideTopBar() }
    }

    private fun hideTopBar() {
        barHideJob?.cancel()
        topBarUp = false
        b.frameTabs.collapse()
        b.chrome.animate().alpha(0f).setDuration(220).withEndAction { b.chrome.visibility = View.INVISIBLE }.start()
    }

    /** Arrive at the Frame from a gallery Frame-tap: show the still-fanned tab group over the frame,
     *  hold a beat, play the close (collapse) animation, then fade the chrome out — a graceful return
     *  to the immersive frame instead of a hard cut. */
    private fun playFrameCloseIntro() {
        topBarUp = true
        updatePlayPauseChrome()
        b.chrome.alpha = 1f
        b.chrome.visibility = View.VISIBLE
        b.frameTabs.setExpandedInstant(FrameTabsView.Tab.FRAME)   // arrive fanned, focused on Frame
        applyChromeGlass()
        barHideJob?.cancel()
        // Hold the open bar briefly, then collapse (≈300ms), then fade the whole chrome away.
        b.frameTabs.postDelayed({
            b.frameTabs.collapse()
            b.frameTabs.postDelayed({ hideTopBar() }, 360)
        }, 300)
    }

    /** Refract the blurred backdrop through the three chrome pills (Apple liquid glass). When [fade]
     *  (a slide swap while the chrome is up), the refraction dissolves to the new photo rather than
     *  snapping, so the fills don't jump with each slide. */
    private fun applyChromeGlass(fade: Boolean = false) {
        // Each chrome button is laid out at the 66dp open-state size (then scaled down to rest), so a
        // full-circle glass uses a half-size radius of 33dp. applyChromeScale() shrinks it to the 48dp
        // resting circle (radius 24 visual) without softening — the glass is rendered at 66dp and scaled down.
        Glass.apply(b.settingsGlass, glassBackdrop, dp(33).toFloat())
        if (b.playPauseWrap.visibility == View.VISIBLE) Glass.apply(b.playPauseGlass, glassBackdrop, dp(33).toFloat())
        if (b.muteWrap.visibility == View.VISIBLE) Glass.apply(b.muteGlass, glassBackdrop, dp(33).toFloat())
        // The pills are wrap_content, so a match_parent glass layer measures to 0 there:
        // size each glass layer to its content and use a half-height radius for a TRUE pill.
        glassOverContent(b.quickGlass, b.quickBar)
        // An open morph card (Wi-Fi picker, dropdown, brightness) re-refracts with the moving slides.
        morphGlass?.let { Glass.apply(it, glassBackdrop, morphRadius); if (fade) dissolveGlass(it) }
        // The tab bar is now the self-contained FrameTabsView with its own capsule background.
        if (fade) dissolveGlass(b.settingsGlass, b.playPauseGlass, b.muteGlass, b.quickGlass)
    }

    /** Soft dissolve for the glass layers when the backdrop changes: drop to partial opacity and ease
     *  back to full, timed to the slide crossfade so the refraction changes gently, not in a jump. */
    private fun dissolveGlass(vararg layers: android.widget.ImageView) {
        for (g in layers) {
            if (g.visibility != View.VISIBLE) continue
            g.animate().cancel()
            g.alpha = 0.3f
            g.animate().alpha(1f).setDuration(520).start()
        }
    }

    private fun glassOverContent(glass: android.widget.ImageView, content: View) {
        content.post {
            val w = content.width; val h = content.height
            if (w > 0 && h > 0) {
                val lp = glass.layoutParams
                if (lp.width != w || lp.height != h) { lp.width = w; lp.height = h; glass.layoutParams = lp }
            }
            Glass.apply(glass, glassBackdrop, h / 2f)   // half-height = capsule ends
        }
    }

    /** Generic toolbar->glass-card morph shared by the Wi-Fi picker, dropdowns and brightness.
     *  [build] (given the card's glass layer, so async fills can re-refract it) returns the card
     *  content. The card is pinned to the toolbar's top-right corner and grown from the toolbar's
     *  footprint while the bar fades out; tapping outside reverses the morph. */
    private fun openMorph(cardW: Int, radiusPx: Int = dp(22), build: (ImageView) -> View) {
        if (morphHost != null) return
        barHideJob?.cancel()
        morphRadius = radiusPx.toFloat()
        val glass = ImageView(this)
        val content = build(glass)
        // Programmatic card bg so the corner radius can match the content (a true pill for brightness).
        val bg = Glass.cardBg(radiusPx.toFloat(), false, dp(1))   // canonical frosted card (Theme spec)
        val card = FrameLayout(this).apply {
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(v: View, o: android.graphics.Outline) =
                    o.setRoundRect(0, 0, v.width, v.height, radiusPx.toFloat())
            }
            elevation = dp(16).toFloat()
            addView(glass, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(content, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            background = bg
            alpha = 0f   // hidden until the morph-in sets scale, so there's no full-size flash
        }
        val host = FrameLayout(this)
        host.addView(View(this).apply { setOnClickListener { dismissMorph() } },
            FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        host.addView(card, FrameLayout.LayoutParams(cardW, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.END
            topMargin = dp(22); marginEnd = dp(24)   // align with the toolbar's own top-right inset
        })
        b.chrome.addView(host, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        morphHost = host
        morphGlass = glass
        card.post {
            Glass.apply(glass, glassBackdrop, morphRadius)
            val tbW = b.quickWrap.width.coerceAtLeast(1)
            val tbH = b.quickWrap.height.coerceAtLeast(1)
            card.pivotX = card.width.toFloat(); card.pivotY = 0f
            card.scaleX = tbW / card.width.toFloat()
            card.scaleY = tbH / card.height.toFloat()
            card.alpha = 0f
            card.animate().scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(280).setInterpolator(DecelerateInterpolator(1.4f)).start()
            b.quickWrap.animate().alpha(0f).setDuration(160).start()
        }
    }

    private fun showDurationMenu() =
        showChoiceMorph("Duration", durLabels, durSecs.indexOf(prefs.slideSeconds)) { i -> prefs.slideSeconds = durSecs[i] }

    private fun showTransitionMenu() =
        showChoiceMorph("Transition", transitionNames, prefs.transition) { i -> prefs.transition = i }

    /** A choice list (duration / transition) using the Wi-Fi card's treatment: a heading, left-check
     *  rows at matching font size/weight and row padding, and a pinned "Slideshow Settings\u2026" footer. */
    private fun showChoiceMorph(title: String, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        if (morphHost != null) return
        openMorph(dp(280)) {
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(MenuCard.titleView(this@SlideshowActivity, title),
                    android.widget.LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                val choices = android.widget.LinearLayout(context).apply { orientation = android.widget.LinearLayout.VERTICAL }
                labels.forEachIndexed { i, label ->
                    choices.addView(choiceRow(label, i == selected) { onPick(i); dismissMorph() })
                }
                val scroll = android.widget.ScrollView(context).apply { addView(choices) }
                choices.measure(View.MeasureSpec.makeMeasureSpec(dp(280), View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
                val room = (b.root.height - dp(166)).coerceAtLeast(dp(48))
                addView(scroll, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                    minOf(room, choices.measuredHeight)))
                if (selected in labels.indices) scroll.post {
                    scroll.scrollTo(0, choices.getChildAt(selected).top - scroll.height / 2)
                }
                addSlideshowSettingsRow(this)
            }
        }
    }

    /** One choice row — the shared MenuCard row, so the Frame's live-glass morph and the browse-screen
     *  dropdowns use one definition and can never drift. (The Frame keeps its own live glass + scale +
     *  dismiss engine; only the row/title DNA is shared.) */
    private fun choiceRow(label: String, checked: Boolean, onTap: () -> Unit): View =
        MenuCard.row(this, label, checked, onTap = onTap)   // Frame stays dark (light defaults false)

    /** Footer mirroring the Wi-Fi card's: a hairline divider then "Slideshow Settings\u2026", left-aligned
     *  to the label column, opening Settings scrolled to the Slideshow section. */
    private fun addSlideshowSettingsRow(list: android.widget.LinearLayout) {
        list.addView(View(this).apply { setBackgroundColor(0x1AFFFFFF) },
            android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))).apply {
                marginStart = dp(48) })
        list.addView(android.widget.TextView(this).apply {
            text = "Slideshow Settings\u2026"; setTextColor(android.graphics.Color.WHITE); typeface = tfRegular
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f); includeFontPadding = false
            // Left-align to the label column: row pad(14) + check(24) + label marginStart(10) = 48dp.
            setPadding(dp(48), dp(13), dp(16), dp(13))
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.menu_row)
            isSoundEffectsEnabled = false
            setOnClickListener {
                dismissMorph()
                try {
                    startActivity(Intent(this@SlideshowActivity, SettingsActivity::class.java)
                        .putExtra(SettingsActivity.EXTRA_SCROLL_SLIDESHOW, true))
                    overridePendingTransition(0, 0)
                } catch (_: Exception) {}
            }
        })
    }

    /** The toolbar morphs into a vertical brightness slider whose amber sun sits at the bottom. Drag
     *  to set brightness (live, persisted on release); tap outside to morph back into the toolbar. */
    private fun showBrightnessMorph() {
        if (morphHost != null) return
        openMorph(dp(64), dp(32)) {   // radius = half-width → a true vertical pill, matching the fill
            FrameLayout(this).apply {
                addView(BrightnessSlider(this@SlideshowActivity).apply {
                    level = prefs.brightness
                    onLevel = { lvl, done ->
                        Brightness.apply(this@SlideshowActivity, lvl)
                        if (done) prefs.brightness = lvl
                    }
                }, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(220)))
            }
        }
    }

    // ---- Wi-Fi picker: the quick toolbar morphs into a glass card listing nearby networks. ----

    /** Open the picker. The card is pinned to the toolbar's top-right corner and scaled up from the
     *  toolbar's footprint (pivot = that corner) while the toolbar fades out, so it reads as the bar
     *  growing into a card. Networks are scanned off-thread and filled in; tapping outside reverses
     *  the morph. Joining needs root (these frames have it); without it we open the system panel. */
    private fun showWifiCard() {
        if (morphHost != null) return
        val list = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        openMorph(dp(300)) {
            val title = android.widget.TextView(this).apply {
                text = "Wi\u2011Fi"; setTextColor(android.graphics.Color.WHITE); typeface = tfSemi
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(48), dp(14), dp(18), dp(6))
            }
            val scroll = android.widget.ScrollView(this).apply {
                isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
                addView(list, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(title, android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(scroll, android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(300)))
                addWifiSettingsRow(this)   // pinned below the scrollable network list, iOS-style
                list.addView(wifiStatusRow("Scanning\u2026"))
            }
        }
        val host = morphHost; val glass = morphGlass
        wifiJob?.cancel()
        wifiJob = lifecycleScope.launch {
            val rooted = kotlinx.coroutines.runInterruptible(Dispatchers.IO) { WifiController.available() }
            if (!rooted) { if (morphHost === host) fillWifiFallback(list); return@launch }
            val nets = withContext(Dispatchers.IO) { WifiController.scan() }
            val current = kotlinx.coroutines.runInterruptible(Dispatchers.IO) { WifiController.currentSsid() }
            if (morphHost !== host) return@launch   // closed meanwhile
            fillWifiList(list, nets, current, glass!!)
        }
    }

    private fun fillWifiList(list: android.widget.LinearLayout, nets: List<WifiController.Net>,
                             current: String?, glass: ImageView) {
        list.removeAllViews()
        if (nets.isEmpty()) list.addView(wifiStatusRow("No networks found"))
        else for (net in nets) list.addView(wifiRow(net, net.ssid == current, list, glass))
        glass.post { Glass.apply(glass, glassBackdrop, morphRadius) }
    }

    /** Footer: a hairline divider then "Wi\u2011Fi Settings\u2026", which opens Android's full Wi-Fi
     *  settings (the floating return-to-frame button brings them back). */
    private fun addWifiSettingsRow(list: android.widget.LinearLayout) {
        list.addView(View(this).apply { setBackgroundColor(0x1AFFFFFF) },
            android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, dp(1))).apply {
                marginStart = dp(48) })
        list.addView(android.widget.TextView(this).apply {
            text = "Wi\u2011Fi Settings\u2026"; setTextColor(android.graphics.Color.WHITE); typeface = tfRegular
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f); includeFontPadding = false
            // Left-align to the glyph column: row pad(14) + check(24) + glyph marginStart(6) = 44dp.
            setPadding(dp(44), dp(13), dp(16), dp(13))
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.menu_row)
            isSoundEffectsEnabled = false
            setOnClickListener {
                dismissMorph()
                try { startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) } catch (_: Exception) {}
            }
        })
    }

    private fun fillWifiFallback(list: android.widget.LinearLayout) {
        list.removeAllViews()
        list.addView(wifiStatusRow("Open Android Wi\u2011Fi settings").apply {
            setOnClickListener {
                dismissMorph()
                try { startActivity(Intent(Settings.Panel.ACTION_WIFI)) } catch (_: Exception) {}
            }
        })
    }

    private fun wifiStatusRow(text: String) = android.widget.TextView(this).apply {
        this.text = text; setTextColor(0xB3FFFFFF.toInt()); typeface = tfSemi
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(18), dp(14), dp(18), dp(14))
        isSoundEffectsEnabled = false
    }

    /** One network row: [check slot] [signal glyph + lock] [SSID]. */
    private fun wifiRow(net: WifiController.Net, connected: Boolean,
                        list: android.widget.LinearLayout, glass: ImageView): View {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(16), dp(11))
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.menu_row)
            isSoundEffectsEnabled = false
        }
        val check = ImageView(this).apply {
            if (connected) setImageResource(R.drawable.ic_check)
            imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
        }
        row.addView(check, android.widget.LinearLayout.LayoutParams(dp(24), dp(24)))
        val glyph = WifiGlyphView(this).apply { setState(net.secured) }
        row.addView(glyph, android.widget.LinearLayout.LayoutParams(dp(46), dp(28)).apply { marginStart = dp(6) })
        row.addView(android.widget.TextView(this).apply {
            text = net.ssid; setTextColor(android.graphics.Color.WHITE); typeface = tfRegular
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f); includeFontPadding = false
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
        row.setOnClickListener {
            if (connected) return@setOnClickListener
            if (net.secured) wifiPasswordPrompt(net.ssid) { pw -> wifiConnect(net, pw, list, glass) }
            else wifiConnect(net, "", list, glass)
        }
        return row
    }

    private fun wifiConnect(net: WifiController.Net, password: String,
                            list: android.widget.LinearLayout, glass: ImageView) {
        list.removeAllViews()
        list.addView(wifiStatusRow("Connecting to \u201C${net.ssid}\u201D\u2026"))
        wifiJob?.cancel()
        wifiJob = lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { WifiController.connect(net, password) }
            b.wifiSignal.refresh()
            if (ok) { dismissMorph() }
            else {
                val nets = withContext(Dispatchers.IO) { WifiController.scan() }
                val cur = kotlinx.coroutines.runInterruptible(Dispatchers.IO) { WifiController.currentSsid() }
                if (morphHost == null) return@launch
                list.removeAllViews()
                list.addView(wifiStatusRow("Couldn\u2019t join \u201C${net.ssid}\u201D"))
                for (n in nets) list.addView(wifiRow(n, n.ssid == cur, list, glass))
            }
        }
    }

    /** Bottom-sheet password entry driven by the app's own iOS keyboard (no system IME). */
    private fun wifiPasswordPrompt(ssid: String, onJoin: (String) -> Unit) {
        val field = android.widget.EditText(this).apply {
            hint = "Password for \u201C$ssid\u201D"; setHintTextColor(0x66FFFFFF)
            setTextColor(android.graphics.Color.WHITE); typeface = tfSemi
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f)
            background = null; setPadding(dp(4), dp(10), dp(4), dp(10))
            showSoftInputOnFocus = false
        }
        val nav = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        lateinit var dialog: android.app.Dialog
        nav.addView(android.widget.TextView(this).apply {
            text = "Cancel"; setTextColor(0xFF0091FF.toInt()); typeface = tfSemi
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f); isClickable = true
            setOnClickListener { dialog.dismiss() }
        }, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        nav.addView(android.widget.TextView(this).apply {
            text = ssid; setTextColor(android.graphics.Color.WHITE); typeface = tfSemi
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f); gravity = Gravity.CENTER
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val join = {
            val pw = field.text.toString()
            dialog.dismiss(); onJoin(pw)
        }
        nav.addView(android.widget.TextView(this).apply {
            text = "Join"; setTextColor(0xFF0091FF.toInt()); typeface = tfSemi
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17f); isClickable = true
            setOnClickListener { join() }
        }, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        val panel = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(14))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadii = floatArrayOf(dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), dp(16).toFloat(), 0f, 0f, 0f, 0f)
                setColor(0xF21C1C1E.toInt())
            }
            addView(nav, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(field, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) })
        }
        val kb = IosKeyboardView(this).apply {
            returnLabel = "Join"
            onChar = { s ->
                val st = field.selectionStart.coerceAtLeast(0); val en = field.selectionEnd.coerceAtLeast(st)
                field.text.replace(st, en, s)
            }
            onDelete = {
                val st = field.selectionStart; val en = field.selectionEnd
                if (en > st) field.text.delete(st, en) else if (st > 0) field.text.delete(st - 1, st)
            }
            onDone = { join() }
        }
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(panel, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(kb, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            silenceTapSounds()   // Cancel/Join + keys make no system click tone
        }
        dialog = android.app.Dialog(this, android.R.style.Theme_Translucent_NoTitleBar).apply {
            setContentView(col)
            window?.apply {
                setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                setGravity(Gravity.BOTTOM)
                addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND); setDimAmount(0.45f)
                addFlags(WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM)
                setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
                setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            }
            setOnShowListener { field.requestFocus() }
        }
        activeDialog = dialog
        dialog.show()
    }

    /** Morph the card back into the toolbar and remove it. */
    private fun dismissMorph() {
        val host = morphHost ?: return
        wifiJob?.cancel()
        wifiJob = null
        morphHost = null
        morphGlass = null
        cast.stopDiscovery()   // discovery runs only while a card (AirPlay) is open
        val card = host.getChildAt(1)
        b.quickWrap.animate().alpha(1f).setDuration(180).start()
        if (card != null) {
            val tbW = b.quickWrap.width.coerceAtLeast(1); val tbH = b.quickWrap.height.coerceAtLeast(1)
            card.animate().scaleX(tbW / card.width.toFloat()).scaleY(tbH / card.height.toFloat()).alpha(0f)
                .setDuration(200).setInterpolator(AccelerateDecelerateInterpolator())
                .withEndAction { b.chrome.removeView(host) }.start()
        } else b.chrome.removeView(host)
        if (topBarUp) showTopBar()   // restart the chrome auto-hide timer
    }

    // ---------------- AirPlay (beta): cast the current slide to a receiver ----------------

    /** Tapping the AirPlay toolbar button morphs the whole pill into a receiver list (same treatment as
     *  the Wi-Fi card) with a pinned Start/Stop AirPlay footer. Streams ONLY the current still over the
     *  legacy AirPlay photo API — never the screen. */
    private fun showAirplayCard() {
        if (morphHost != null) return
        val list = android.widget.LinearLayout(this).apply { orientation = android.widget.LinearLayout.VERTICAL }
        openMorph(dp(300)) {
            val title = android.widget.TextView(this).apply {
                text = "AirPlay"; setTextColor(android.graphics.Color.WHITE); typeface = tfSemi
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(48), dp(14), dp(18), dp(6))
            }
            val scroll = android.widget.ScrollView(this).apply {
                isVerticalScrollBarEnabled = false; overScrollMode = View.OVER_SCROLL_NEVER
                addView(list, FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            }
            android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(title, android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(scroll, android.widget.LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(268)))
                list.addView(apStatusRow("Searching for receivers\u2026"))
            }
        }
        val host = morphHost
        cast.startDiscovery { if (morphHost === host) renderApList(list, morphGlass) }
    }

    private fun apStatusRow(text: String) = android.widget.TextView(this).apply {
        this.text = text; setTextColor(0xB3FFFFFF.toInt()); typeface = tfSemi
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(18), dp(14), dp(18), dp(14)); isSoundEffectsEnabled = false
    }

    private fun renderApList(list: android.widget.LinearLayout, glass: ImageView?) {
        list.removeAllViews()
        if (cast.devices.isEmpty()) list.addView(apStatusRow("Searching for receivers\u2026"))
        else for (device in cast.devices.values) list.addView(apRow(device, list, glass))
        glass?.post { Glass.apply(glass, glassBackdrop, morphRadius) }
    }

    /** One receiver row: [check/spinner] [AirPlay glyph] [name]. Tap to connect (pairing if needed);
     *  tap the one you're casting to to stop. No separate Start/Stop footer. */
    private fun apRow(device: AirPlayDevice, list: android.widget.LinearLayout, glass: ImageView?): View {
        val castingThis = cast.casting && cast.castingName == device.name
        val connectingThis = cast.connecting == device.name
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(11), dp(16), dp(11))
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.menu_row)
            isSoundEffectsEnabled = false
        }
        val lead: View = if (connectingThis) {
            android.widget.ProgressBar(this).apply {
                isIndeterminate = true
                indeterminateTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
            }
        } else ImageView(this).apply {
            if (castingThis) setImageResource(R.drawable.ic_check)
            imageTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.WHITE)
        }
        row.addView(lead, android.widget.LinearLayout.LayoutParams(dp(24), dp(24)))
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_airplay)
            imageTintList = android.content.res.ColorStateList.valueOf(
                if (castingThis) Theme.accent else android.graphics.Color.WHITE); alpha = 0.9f
        }, android.widget.LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginStart = dp(6) })
        row.addView(android.widget.TextView(this).apply {
            text = device.name
            setTextColor(if (castingThis) Theme.accent else android.graphics.Color.WHITE); typeface = tfRegular
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 19f); includeFontPadding = false
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
        row.isEnabled = device.isResolved
        row.setOnClickListener {
            if (!device.isResolved || cast.connecting != null) return@setOnClickListener
            if (cast.casting && cast.castingName == device.name) {
                cast.stop(); renderApList(list, glass)
            } else {
                lifecycleScope.launch {
                    val jpeg = currentCastJpeg()
                    if (!row.isAttachedToWindow || cast.connecting != null) return@launch
                    cast.connect(device, jpeg, prefs.slideSeconds,
                    onState = { renderApList(list, glass) },
                    onConnected = { cast.sendPhoto(castBmpA, castBmpB); dismissMorph() },   // start on the live slide
                    onFailed = { toast(it) })
                }
            }
        }
        return row
    }

    private fun toast(msg: String) = IosToast.show(this, msg)

    private suspend fun currentCastJpeg(): ByteArray? {
        val id = currentPhotoId ?: prefs.lastFrameId
        val source = if (b.playerView.visibility == View.VISIBLE)
            (b.playerView.videoSurfaceView as? android.view.TextureView)?.castPreview() ?: castBmpA else castBmpA
        return withContext(Dispatchers.IO) { castJpeg(applicationContext, id, source) }
    }

    private fun openGallery(albums: Boolean) {
        b.frameTabs.setBadge(FrameTabsView.Tab.LIBRARY, 0)   // new-photo badge cleared once viewed
        startActivity(Intent(this, GalleryActivity::class.java).putExtra(GalleryActivity.EXTRA_ALBUMS, albums))
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)   // no screen-switch animation
    }

    /** Double-tap gesture: open the currently-shown photo full-screen in the Library's viewer, via
     *  GalleryActivity.EXTRA_OPEN_PHOTO_ID (handy for quickly hiding a photo you just saw). */
    private fun openCurrentInLibrary() {
        val id = currentPhotoId ?: return
        try {
            startActivity(Intent(this, GalleryActivity::class.java).putExtra(GalleryActivity.EXTRA_OPEN_PHOTO_ID, id))
            @Suppress("DEPRECATION") overridePendingTransition(0, 0)
            Log.d("Slideshow", "double-tap open in Library: $id")
        } catch (t: Throwable) { Log.w("Slideshow", "open in Library failed", t) }
    }

    private fun openWidgets() {
        startActivity(Intent(this, WidgetsActivity::class.java))
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)
    }

    private fun navigate(dir: Int) {
        navChannel.trySend(dir)
        // Break out of a playing video so a swipe takes effect immediately.
        if (b.playerView.visibility == View.VISIBLE) { try { player?.stop() } catch (_: Exception) {} }
    }

    /** Wait up to [ms], but resume early (returning its direction) if the user swipes. */
    private suspend fun waitStep(ms: Long): Int = withTimeoutOrNull(ms) { navChannel.receive() } ?: 1

    private fun clipRound(v: View, r: Int) {
        v.clipToOutline = true
        v.outlineProvider = object : android.view.ViewOutlineProvider() {
            override fun getOutline(view: View, o: android.graphics.Outline) =
                o.setRoundRect(0, 0, view.width, view.height, r.toFloat())
        }
    }
    private fun openAddAlbum() { barHideJob?.cancel(); AddAlbumSheet.show(this, prefs, glassBackdrop) { reloadSoon() } }
    private fun openSettings() {
        val gear = b.settingsWrap
        val options = android.app.ActivityOptions.makeClipRevealAnimation(gear, 0, 0, gear.width, gear.height)
        startActivity(Intent(this, SettingsActivity::class.java), options.toBundle())
    }

    private fun reloadSoon() = startSlideshow()

    /** Detect photos added since last seen; show the banner + a badge on the tab bar. */
    private fun checkNewPhotos(list: List<Photo>) {
        val fresh = try { repo.detectNewPhotos(list) } catch (_: Throwable) { emptyList() }
        if (fresh.isNotEmpty()) {
            showNewBanner(fresh)
            b.frameTabs.setBadge(FrameTabsView.Tab.LIBRARY, fresh.size)
        }
    }

    private fun showNewBanner(fresh: List<Photo>) {
        if (!prefs.newPhotoBanner || fresh.isEmpty()) return
        val first = fresh.first()
        lifecycleScope.launch {
            try {
                val thumb = loadBitmap(first.copy(uri = first.fallbackUri ?: first.uri), 200, 200)
                if (isFinishing || isDestroyed) return@launch
                b.newBannerThumb.setImageBitmap(thumb)
                b.newBannerTitle.text = if (fresh.size == 1) "New photo" else "${fresh.size} new photos"
                b.newBannerSub.text = "Added to your shared albums"
                val banner = b.newBanner
                banner.animate().cancel()
                banner.visibility = View.VISIBLE
                banner.translationY = -dp(120).toFloat(); banner.alpha = 0f
                banner.animate().translationY(0f).alpha(1f).setDuration(420)
                    .setInterpolator(DecelerateInterpolator()).start()
                delay(6500)
                banner.animate().translationY(-dp(120).toFloat()).alpha(0f).setDuration(380)
                    .withEndAction { banner.visibility = View.GONE }.start()
            } catch (t: Throwable) { Log.w("Banner", "failed", t) }
        }
    }

    private fun ensureStorageAccess() {
        // Only ever prompt once. As the device's HOME launcher we re-run onCreate on every config
        // change; without this guard the frame would bounce to system Settings on each launch.
        if (prefs.askedStorageAccess) return
        if (android.os.Build.VERSION.SDK_INT >= 30 && !android.os.Environment.isExternalStorageManager()) {
            prefs.askedStorageAccess = true
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                    .setData(android.net.Uri.parse("package:$packageName")))
            } catch (_: Exception) {
                try { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } catch (_: Exception) {}
            }
        }
    }

    private fun goImmersive() {
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
    }

    // ---------------- Slideshow loop ----------------

    private fun clearSlide() {
        clearFreeze()
        b.curtain.alpha = 0f
        for (stage in listOf(b.stageFront, b.stageBack)) {
            stage.animate().cancel()
            stage.alpha = 0f
        }
        b.bgImage.setImageDrawable(null)
        b.infoBox.visibility = View.GONE
        b.playerView.visibility = View.GONE
        player?.stop()
        castBmpA = null
        castBmpB = null
        glassBackdrop = null
        currentPhotoId = null
        b.bottomScrim.visibility = View.GONE
    }

    private fun startSlideshow() {
        slideshowJob?.cancel()
        b.curtain.animate().cancel()
        b.curtain.alpha = 0f
        val hidden = prefs.hiddenPhotos
        if (displayedRevision != prefs.sourceVersion || displayedHidden != hidden) {
            displayedRevision = prefs.sourceVersion
            displayedHidden = hidden
            clearSlide()
        }
        slideshowJob = lifecycleScope.launch {
            var list = repo.loadCache()
            val albumsOnly = prefs.icloudAlbums.isNotEmpty()
            val lastId = prefs.lastFrameId
            if (lastId in hidden || (albumsOnly && list.none { it.id == lastId })) {
                prefs.lastFrameId = ""
            }
            val cold = list.isEmpty()
            if (cold) {
                showHint(if (albumsOnly) "Loading shared albums…" else "Loading…", null)
                b.hintAdd.visibility = View.GONE
                list = repo.reload()
                checkNewPhotos(list)
            }
            if (list.isEmpty() && !albumsOnly) { showEmptyHint(); return@launch }
            b.hintBox.visibility = View.GONE

            val revision = prefs.sourceVersion
            fun syncCard(items: List<Photo>, verified: Boolean = repo.albumsVerified(revision)) = launch {
                try { OfflinePhotos.sync(applicationContext, items, revision, verified) }
                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (e: Exception) { Log.w("Slideshow", "Removable storage unavailable", e) }
            }
            var cardJob = syncCard(list, cold && repo.albumsVerified(revision))

            // This child follows the slide loop's lifetime. Slow refreshes never delay a slide.
            var pendingRefresh: List<Photo>? = null
            launch {
                val normal = 15 * 60_000L
                var retry = 15_000L
                if (cold) delay(if (list.isEmpty()) retry else normal)
                while (isActive) {
                    try {
                        val fresh = repo.reload()
                        if (fresh.isNotEmpty() || albumsOnly) pendingRefresh = fresh
                        if (fresh.isNotEmpty()) {
                            retry = 15_000L
                            delay(normal)
                            continue
                        }
                    } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                    catch (e: Exception) { Log.w("Slideshow", "Refresh failed", e) }
                    delay(retry)
                    retry = (retry * 2).coerceAtMost(300_000L)
                }
            }
            var consecutiveFails = 0
            var slides: List<List<Photo>> = emptyList()
            var slidesPortrait = b.root.height > b.root.width
            var prepared: kotlinx.coroutines.Deferred<List<Bitmap>?>? = null
            var preparedFor: List<Photo>? = null
            var size = 0 to 0
            var slidesSrc: List<Photo>? = null
            while (isActive) {
                // Pick up a background refresh (fresh URLs / new photos) the moment it's ready.
                pendingRefresh?.let { fresh ->
                    pendingRefresh = null
                    prepared?.cancel()
                    prepared = null
                    checkNewPhotos(fresh)
                    list = fresh
                    cardJob.cancel()
                    cardJob = syncCard(fresh)
                    if (list.isEmpty()) {
                        clearSlide()
                        prefs.lastFrameId = ""
                    } else b.hintBox.visibility = View.GONE
                    slidesSrc = null                 // force a regroup below
                }
                // (Re)group the photos into slides whenever the source list or the screen orientation
                // changes: off-orientation (and square) photos are paired 2-up; the rest are singles.
                val portraitScreen = b.root.height > b.root.width
                if (slidesSrc !== list || slidesPortrait != portraitScreen || slides.isEmpty()) {
                    slides = buildSlides(list, portraitScreen)
                    slidesSrc = list; slidesPortrait = portraitScreen
                }
                if (slides.isEmpty()) {
                    if (b.hintBox.visibility != View.VISIBLE) {
                        showHint(if (albumsOnly) "Waiting for shared album photos" else "No photos to display",
                            "Checking again automatically")
                        b.hintAdd.visibility = View.GONE
                    }
                    waitStep(2000)
                    continue
                }
                val m = slides.size
                val slide = slides[((slideIndex % m) + m) % m]   // wraps for forward and backward swipes
                var step = 1
                // catch Throwable (OOM on a low-RAM frame is an Error, not an Exception) so one bad
                // frame can never kill the loop; every branch waits (and honors a swipe) so we never spin.
                try {
                    if (slide.size == 1 && slide[0].isVideo && slide[0].videoUrl != null) {
                        if (showVideo(slide[0])) {
                            consecutiveFails = 0
                            step = navChannel.tryReceive().getOrNull() ?: 1
                        } else step = waitStep(1200)
                    } else if (showSlide(slide, prepared?.takeIf {
                            slide === preparedFor && size == (b.root.width to b.root.height)
                        }?.await())) {
                        consecutiveFails = 0
                        b.hintBox.visibility = View.GONE
                        val next = slides[Math.floorMod(slideIndex + 1, m)]
                        if (m > 1 && next.none { it.isVideo } && Runtime.getRuntime().maxMemory() >= 96L * 1024 * 1024) {
                            preparedFor = next
                            size = b.root.width to b.root.height
                            val dimensions = size
                            prepared = async {
                                try { decodeSlide(next, dimensions.first, dimensions.second) }
                                catch (e: kotlinx.coroutines.CancellationException) { throw e }
                                catch (_: Throwable) { null }
                            }
                        }
                        step = waitStep(prefs.slideSeconds * 1000L)
                    } else {
                        consecutiveFails++
                        if (consecutiveFails >= 3) showHint("Can\u2019t reach your photos \u2014 retrying\u2026", null)
                        step = waitStep(4000)                  // don't tight-loop on load failures
                    }
                } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (t: Throwable) { Log.w("Slideshow", "show failed", t); step = waitStep(3000) }

                if (step != 1 || slide === preparedFor || slide.first().isVideo) {
                    prepared?.cancel()
                    prepared = null
                }
                slideIndex += step                             // one slide per step (pairing is pre-grouped)

            }
        }
    }

    /** Is this photo's orientation the same as the screen's? Such photos fill the screen; the rest
     *  (off-orientation, and squares) are shown 2-up. Unknown dimensions default to full-screen. */
    private fun photoFits(p: Photo, portraitScreen: Boolean): Boolean {
        if (p.width <= 0 || p.height <= 0) return true
        val landscape = p.width.toFloat() / p.height >= 1.15f
        val portrait = p.height.toFloat() / p.width >= 1.15f
        return if (portraitScreen) portrait else landscape
    }

    /** Group the flat photo list into slides. A photo that matches the screen orientation (or a
     *  video) is its own single slide; off-orientation and square photos are paired two-to-a-slide
     *  (shown 2-up). A leftover unpaired off-orientation photo falls back to a single. */
    private fun buildSlides(list: List<Photo>, portraitScreen: Boolean): List<List<Photo>> {
        val slides = ArrayList<List<Photo>>()
        var pending: Photo? = null
        val src = if (prefs.playVideos) list else list.filter { !it.isVideo }   // "Play videos" off = photos only
        for (p in src) {
            val off = !p.isVideo && !photoFits(p, portraitScreen)
            if (off) {
                val held = pending
                if (held == null) pending = p
                else { slides.add(listOf(held, p)); pending = null }
            } else {
                slides.add(listOf(p))
            }
        }
        pending?.let { slides.add(listOf(it)) }
        return slides
    }

    private suspend fun decodeSlide(items: List<Photo>, w: Int, h: Int): List<Bitmap>? {
        val cw = if (items.size == 2 && w >= h) w / 2 else w
        val ch = if (items.size == 2 && h > w) h / 2 else h
        return items.map { loadBitmap(it, cw, ch) ?: return null }
    }

    private suspend fun showSlide(items: List<Photo>, prepared: List<Bitmap>?): Boolean {
        val two = items.size == 2
        val vw = b.root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val vh = b.root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val portraitScreen = vh > vw
        val bmps = prepared ?: decodeSlide(items, vw, vh) ?: return false
        val first = bmps[0]
        // A single photo that matches the screen orientation fills it (centerCrop, no bars). Only a
        // leftover unpaired off-orientation photo is letterboxed with a blurred fill behind.
        val matchSingle = !two && photoFits(items[0], portraitScreen)
        // The fill and chrome use the same soft image. Upsample once on the GPU.
        val showFill = !two && !matchSingle && prefs.blurredFill
        val gb = if (showFill || (topBarUp && Glass.supported)) withContext(Dispatchers.Default) {
            BlurUtil.blurredFill(first, vw / 2, vh / 2)
        } else null
        // Face-aimed Ken Burns only for a single full photo with the Ken Burns transition.
        val face = if (!two && prefs.faceKenBurns && prefs.transition == 0)
            FaceFinder.center(items[0].cacheId, first) else null

        withContext(Dispatchers.Main) {
            val fromClip = b.playerView.visibility == View.VISIBLE || b.videoFreeze.visibility == View.VISIBLE
            if (fromClip) curtain(1f)
            b.bgImage.setImageBitmap(if (showFill) gb else null)
            b.bgScrim.alpha = 1f
            glassBackdrop = gb ?: first

            val targetStage = if (showingFront) b.stageBack else b.stageFront
            val outgoingStage = if (showingFront) b.stageFront else b.stageBack
            val cellA = if (showingFront) b.cellBackA else b.cellFrontA
            val cellB = if (showingFront) b.cellBackB else b.cellFrontB

            layoutCells(cellA, cellB, bmps, portraitScreen, vw, vh, cropSingle = two || matchSingle)
            // Apply the new cell sizes synchronously so a cell that changed size (e.g. a 2-up half
            // becoming a full single) never flashes at its old size for a frame as it animates in.
            targetStage.measure(
                View.MeasureSpec.makeMeasureSpec(vw, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(vh, View.MeasureSpec.EXACTLY))
            targetStage.layout(0, 0, vw, vh)
            outgoingStage.animate().cancel()
            outgoingStage.translationX = 0f
            runTransition(targetStage, outgoingStage, cellA, if (two) cellB else null, vw, face, fromClip)
            showingFront = !showingFront
            if (fromClip) {
                b.playerView.visibility = View.GONE
                clearFreeze()
                player?.stop()
                player?.clearMediaItems()
                if (topBarUp) updatePlayPauseChrome()
                curtain(0f)
            }
            applyInfo(items[0])   // caption comes from the primary photo
            prefs.lastFrameId = items[0].id   // Widgets screen uses the last shown photo as its backdrop
            currentPhotoId = items[0].id      // double-tap opens this exact photo in the Library
            castBmpA = bmps[0]; castBmpB = bmps.getOrNull(1)     // remember the live slide for a fresh cast
            if (cast.casting) {                                  // keep the AirPlay receiver on the live slide
                Log.i("AirPlay2", "slide advance -> cast id=${items[0].id} two=${bmps.size == 2}")
                cast.sendPhoto(bmps[0], bmps.getOrNull(1))
            } else if (cast.overlayVisible()) {
                cast.setOverlay(false)                           // cast ended elsewhere → drop the cover
            }
            startActivityOverlay(items)
            if (topBarUp) applyChromeGlass(fade = true)
        }
        return true
    }

    /** Arrange a stage's two cells: one full-screen (centerCrop to fill, or fitCenter for a
     *  letterboxed off-orientation fallback), or two halves (centerCrop, no gap). */
    private fun layoutCells(cellA: ImageView, cellB: ImageView, bmps: List<Bitmap>, portraitScreen: Boolean, vw: Int, vh: Int, cropSingle: Boolean = true) {
        cellA.animate().cancel(); cellB.animate().cancel()
        cellA.alpha = 1f; cellB.alpha = 1f
        val lpA = cellA.layoutParams as FrameLayout.LayoutParams
        if (bmps.size == 1) {
            lpA.width = FrameLayout.LayoutParams.MATCH_PARENT
            lpA.height = FrameLayout.LayoutParams.MATCH_PARENT
            lpA.gravity = Gravity.CENTER
            cellA.layoutParams = lpA
            cellA.scaleType = if (cropSingle) ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
            cellA.setImageBitmap(bmps[0])
            cellB.visibility = View.GONE
            cellB.setImageBitmap(null)
        } else {
            val lpB = cellB.layoutParams as FrameLayout.LayoutParams
            if (portraitScreen) {   // stacked: top / bottom
                lpA.width = FrameLayout.LayoutParams.MATCH_PARENT; lpA.height = vh / 2; lpA.gravity = Gravity.TOP
                lpB.width = FrameLayout.LayoutParams.MATCH_PARENT; lpB.height = vh - vh / 2; lpB.gravity = Gravity.BOTTOM
            } else {                // side by side: left / right
                lpA.width = vw / 2; lpA.height = FrameLayout.LayoutParams.MATCH_PARENT; lpA.gravity = Gravity.START
                lpB.width = vw - vw / 2; lpB.height = FrameLayout.LayoutParams.MATCH_PARENT; lpB.gravity = Gravity.END
            }
            cellA.layoutParams = lpA; cellB.layoutParams = lpB
            cellA.scaleType = ImageView.ScaleType.CENTER_CROP
            cellB.scaleType = ImageView.ScaleType.CENTER_CROP
            cellA.setImageBitmap(bmps[0]); cellB.setImageBitmap(bmps[1])
            cellB.visibility = View.VISIBLE
        }
    }

    private val VIDEO_OVERSCAN = 1.04f   // hide the hardware decoder's green edge-padding on local playback
    @Volatile private var castVideoAspect: Float? = null   // current clip w/h, read off-thread by the cast pump

    private fun ensurePlayer(): ExoPlayer =
        player ?: CastAudio.buildPlayer(this).also {
            it.volume = 0f; player = it   // tee PCM for AirPlay audio; muted locally (sound goes to the TV)
            it.addListener(object : Player.Listener {
                override fun onVideoSizeChanged(vs: androidx.media3.common.VideoSize) {
                    castVideoAspect = if (vs.width > 0 && vs.height > 0) vs.width * vs.pixelWidthHeightRatio / vs.height else null
                    // The RK3326 decoder pads the coded frame past the content (e.g. 640x360 -> 640x384)
                    // and a green sliver of that padding can survive the crop on some clips/rotations.
                    // Over-scan the video surface a few % so the padded edge is pushed outside the view
                    // (the TextureView/its parent clip it away), at the cost of a hair of real edge.
                    (b.playerView.videoSurfaceView)?.let { sv ->
                        sv.post {
                            if (sv.width > 0 && sv.height > 0) {
                                sv.pivotX = sv.width / 2f; sv.pivotY = sv.height / 2f
                                sv.scaleX = VIDEO_OVERSCAN; sv.scaleY = VIDEO_OVERSCAN
                            }
                        }
                    }
                }
            })
        }

    private fun clearFreeze() {
        b.videoFreeze.visibility = View.GONE
        b.videoFreeze.setImageDrawable(null)
    }

    private suspend fun curtain(to: Float) {
        if (to > 0f && prefs.transition == 4) return
        if (to == b.curtain.alpha) return
        suspendCancellableCoroutine<Unit> { continuation ->
            b.curtain.animate().alpha(to).setDuration(120).withEndAction {
                if (continuation.isActive) continuation.resume(Unit)
            }.start()
        }
    }

    private suspend fun firstFrame(p: Player, uri: String): Boolean {
        val ready = CompletableDeferred<Boolean>()
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() { ready.complete(true) }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) { ready.complete(false) }
            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_IDLE || state == Player.STATE_ENDED) ready.complete(false)
            }
        }
        p.pause()
        p.setMediaItem(MediaItem.fromUri(uri))
        p.addListener(listener)
        return try {
            p.prepare()
            withTimeoutOrNull(12_000L) { ready.await() } == true
        } finally { p.removeListener(listener) }
    }

    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun showVideo(photo: Photo): Boolean {
        val vw = b.root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val vh = b.root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        val local = withContext(Dispatchers.IO) { OfflinePhotos.video(applicationContext, photo) }
        val poster = if (!photoFits(photo, vh > vw))
            withTimeoutOrNull(900L) {
                if (local == null) loadBitmap(photo, vw / 2, vh / 2)
                else withContext(Dispatchers.IO) {
                    android.graphics.BitmapFactory.decodeFile(ThumbStore.file(applicationContext, photo.id).absolutePath)
                }
            } else null
        val blur = poster?.let { withContext(Dispatchers.Default) { BlurUtil.blurredFill(it, vw / 2, vh / 2) } }
        val player = ensurePlayer()
        run {
            // Coming straight from another video? Its last frame is still live in the shared PlayerView.
            // Freeze it into a static still ABOVE the player before we reconfigure the player for THIS
            // clip — otherwise setMediaItem() re-fits that stale frame to the new clip's aspect/resize
            // mode and it visibly stretches ("shake") until the new clip's first frame draws.
            if (b.playerView.alpha == 1f && b.playerView.visibility == View.VISIBLE && player.currentMediaItem != null) {
                val tex = b.playerView.videoSurfaceView as? android.view.TextureView
                val cap = try { if (tex != null && tex.isAvailable) tex.getBitmap() else null } catch (_: Throwable) { null }
                if (cap != null) {
                    // Crop off the decoder's edge padding (the green sliver) the same way the cast does,
                    // using the OUTGOING clip's aspect (still in castVideoAspect until this clip loads).
                    val frozen = com.adam.photoframe.airplay.cropVideoFrameToContent(cap, castVideoAspect)
                    b.videoFreeze.setImageBitmap(frozen)
                    if (frozen !== cap) cap.recycle()
                    b.videoFreeze.scaleType =
                        if (b.playerView.resizeMode == androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM)
                            ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER
                    b.videoFreeze.alpha = 1f
                    b.videoFreeze.visibility = View.VISIBLE
                }
            }
            // Start the clip UNDER the current photo (the player sits below the stages). We leave the
            // outgoing photo fully visible for now so nothing blank/poster shows while the video is
            // still buffering — the dissolve happens only once the first frame is actually ready.
            val p = player
            b.playerView.player = p
            b.playerView.animate().cancel()
            b.playerView.alpha = 0f
            b.playerView.visibility = View.VISIBLE
            // Fill the screen only when the clip's orientation matches the screen's; otherwise letterbox
            // it (centered, with the blurred poster in the bars) instead of hard-cropping a 16:9 clip on
            // a portrait screen. (A single PlayerView can't do true 50% 2-up video.)
            val portraitScreen = vh > vw
            b.playerView.resizeMode = if (photoFits(photo, portraitScreen))
                androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            else androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            videoMuted = true   // each new clip starts muted; the toolbar button can unmute it
            p.volume = 0f
            p.repeatMode = Player.REPEAT_MODE_OFF
            val fileReady = local != null && firstFrame(p, android.net.Uri.fromFile(local).toString())
            if (!fileReady) {
                if (local != null) {
                    if (p.playerError == null) return false
                    OfflinePhotos.reject(local)
                }
                if (!firstFrame(p, photo.videoUrl!!)) return false
            }
            curtain(1f)
            for (stage in listOf(b.stageFront, b.stageBack)) {
                stage.animate().cancel()
                stage.alpha = 0f
            }
            clearFreeze()
            b.bgImage.setImageBitmap(blur)
            b.playerView.alpha = 1f
            b.hintBox.visibility = View.GONE
            glassBackdrop = blur
            castBmpA = poster
            castBmpB = null
            applyInfo(photo)
            currentPhotoId = photo.id
            startActivityOverlay(listOf(photo))
            curtain(0f)
            if (p.playbackState == Player.STATE_IDLE) return false
            p.play()
            if (topBarUp) { updatePlayPauseChrome(); applyChromeGlass(fade = true) }
        }
        // While casting, pump the player's decoded frames into the live canvas so the clip plays on
        // the TV too (one continuous stream, no re-handshake). ~11fps, aspect-preserved, capped at 720.
        var videoPump: Job? = null
        run {
            val texture = b.playerView.videoSurfaceView as? android.view.TextureView
            if (texture != null) videoPump = lifecycleScope.launch(Dispatchers.Default) {
                while (isActive) {
                    if (!cast.casting) { delay(350); continue }
                    try {
                        val tw = texture.width; val th = texture.height
                        if (texture.isAvailable && tw > 0 && th > 0) {
                            val s = minOf(1f, 720f / maxOf(tw, th))
                            val cap = texture.getBitmap(maxOf(2, (tw * s).toInt()), maxOf(2, (th * s).toInt()))
                            if (cap != null) {
                                val frame = com.adam.photoframe.airplay.cropVideoFrameToContent(cap, castVideoAspect)
                                cast.sendVideoFrame(frame)
                                frame.recycle(); if (frame !== cap) cap.recycle()
                            }
                        }
                    } catch (_: Throwable) {}
                    delay(90)
                }
            }
        }
        try {
            var position = player.currentPosition
            var lastProgress = android.os.SystemClock.elapsedRealtime()
            while (player.playbackState != Player.STATE_ENDED && player.playbackState != Player.STATE_IDLE) {
                delay(100)
                val now = android.os.SystemClock.elapsedRealtime()
                if (!player.playWhenReady || position != player.currentPosition) lastProgress = now
                else if (now - lastProgress > 15_000L) return false
                position = player.currentPosition
            }
            return player.playerError == null
        } finally {
            videoPump?.cancel()
            player.pause()
            if (cast.casting) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Default) {
                videoPump?.join()
                cast.endVideo()
            }
        }
    }

    /** Dispatch the configured transition between two stage layers. [kenCell] (and [kenCellB] for a
     *  2-up) get the Ken Burns move when that transition is selected; both photos of a 2-up pan. */
    private fun runTransition(target: View, outgoing: View, kenCell: View, kenCellB: View?, vw: Int, face: PointF?, cut: Boolean) {
        // reset any leftover transform on the incoming stage + its cell(s)
        target.animate().cancel()
        target.scaleX = 1f; target.scaleY = 1f; target.translationX = 0f; target.translationY = 0f
        for (c in listOfNotNull(kenCell, kenCellB)) {
            c.animate().cancel(); c.scaleX = 1f; c.scaleY = 1f; c.translationX = 0f; c.translationY = 0f
        }
        when {
            cut -> {
                target.visibility = View.VISIBLE
                target.alpha = 1f
                outgoing.alpha = 0f
                if (prefs.transition == 0) { kenBurns(kenCell, face); kenCellB?.let { kenBurns(it) } }
            }
            prefs.transition == 0 -> {
                kenBurns(kenCell, face)
                kenCellB?.let { kenBurns(it) }
                crossfade(target, outgoing, 1100)
            }
            prefs.transition == 1 -> crossfade(target, outgoing, 1100)      // Crossfade
            prefs.transition == 2 -> crossfade(target, outgoing, 420)       // Dissolve
            prefs.transition == 3 -> slide(target, outgoing, vw)            // Slide
            else -> {                                                       // None
                target.alpha = 1f; target.visibility = View.VISIBLE
                outgoing.alpha = 0f
            }
        }
    }

    private fun kenBurns(v: View, face: PointF? = null) {
        v.animate().cancel()
        val w = v.width.coerceAtLeast(1); val h = v.height.coerceAtLeast(1)
        // With a 1.12x zoom there is ~6% of slack each side to pan into. If a face was found, pan
        // so the face drifts toward center; otherwise a gentle random drift (the original behavior).
        val dx: Float; val dy: Float
        if (face != null) {
            dx = -(face.x - 0.5f) * 0.12f * w
            dy = -(face.y - 0.5f) * 0.12f * h
        } else {
            dx = (Random.nextFloat() - 0.5f) * 40f
            dy = (Random.nextFloat() - 0.5f) * 30f
        }
        v.scaleX = 1.0f; v.scaleY = 1.0f; v.translationX = 0f; v.translationY = 0f
        v.animate().scaleX(1.12f).scaleY(1.12f).translationX(dx).translationY(dy)
            .setDuration((prefs.slideSeconds + 2) * 1000L)
            .setInterpolator(AccelerateDecelerateInterpolator()).start()
    }

    private fun crossfade(incoming: View, outgoing: View, dur: Long) {
        incoming.visibility = View.VISIBLE
        if (incoming === b.stageFront) {
            incoming.alpha = 0f
            incoming.animate().alpha(1f).setDuration(dur).setInterpolator(DecelerateInterpolator())
                .withEndAction { outgoing.alpha = 0f }.start()
        } else {
            incoming.alpha = 1f
            outgoing.animate().alpha(0f).setDuration(dur).setInterpolator(DecelerateInterpolator()).start()
        }
    }

    private fun slide(incoming: View, outgoing: View, vw: Int) {
        incoming.alpha = 1f; incoming.visibility = View.VISIBLE
        incoming.translationX = vw.toFloat()
        incoming.animate().translationX(0f).setDuration(620).setInterpolator(DecelerateInterpolator()).start()
        outgoing.animate().translationX(-vw.toFloat()).setDuration(620).setInterpolator(DecelerateInterpolator())
            .withEndAction { outgoing.alpha = 0f; outgoing.translationX = 0f }.start()
    }

    /** Memories-style caption (from iCloud), bottom-left. Date is shown by the clock. */
    private fun applyInfo(photo: Photo) {
        val cap = photo.caption?.trim().takeUnless { it.isNullOrBlank() }
        val date = if (photo.dateTaken > 0L) Date(photo.dateTaken) else null
        if (cap == null) {
            b.infoBox.visibility = View.GONE; b.bottomScrim.visibility = View.GONE
        } else {
            b.infoBox.visibility = View.VISIBLE; b.bottomScrim.visibility = View.VISIBLE
            b.title.text = cap
            val sub = date?.let { longDate.format(it) }
            if (sub.isNullOrBlank()) b.subtitle.visibility = View.GONE
            else { b.subtitle.text = sub; b.subtitle.visibility = View.VISIBLE }
        }
    }

    private suspend fun loadBitmap(photo: Photo, vw: Int, vh: Int): Bitmap? = withContext(Dispatchers.IO) {
        // Cache by STABLE photo id (+ target size), NOT the URL. CloudKit derivative URLs carry a
        // token that changes on every 15-min refresh, so a URL-keyed cache missed after each refresh
        // and the frame re-downloaded everything — and "couldn't reach" a photo whenever the network
        // hiccupped or the token had expired, even though the bytes were already on disk. Keyed by id,
        // the 1 GB disk cache keeps working across refreshes and offline. The size suffix keeps the
        // full slide and the small banner/2-up thumbs from colliding on one key.
        val key = photo.cacheId + "@${vw}x${vh}"
        val offline = OfflinePhotos.local(applicationContext, photo)
        val bmp = offline?.let { decodeUri(android.net.Uri.fromFile(it).toString(), vw, vh, "card:$key") ?: run { OfflinePhotos.reject(it); null } }
            ?: decodeUri(photo.uri, vw, vh, key)
            ?: photo.fallbackUri?.let { decodeUri(it, vw, vh, key) }
        // Save a persistent local thumbnail so the Library/Albums grids can show this photo without
        // ever re-fetching it (even if its URL token has since expired). Writes once per id.
        if (bmp != null && !photo.isVideo) ThumbStore.write(applicationContext, photo.id, bmp)
        // An offline rotation can miss the size-specific disk cache. Only reuse the
        // thumbnail of this exact, currently selected photo.
        bmp ?: if (!photo.isVideo) android.graphics.BitmapFactory.decodeFile(
            ThumbStore.file(applicationContext, photo.id).absolutePath) else null
    }

    /** Decode a single URI with one retry (transient network hiccups shouldn't drop a photo). */
    private suspend fun decodeUri(uri: String, vw: Int, vh: Int, cacheKey: String): Bitmap? {
        repeat(2) { attempt ->
            try {
                val req = ImageRequest.Builder(this@SlideshowActivity).data(uri)
                    .size(vw, vh).scale(Scale.FIT).allowHardware(false)
                    .memoryCacheKey(cacheKey).diskCacheKey(cacheKey).build()
                val bmp = (loader.execute(req).drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                if (bmp != null) return bmp
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) { Log.w("Slideshow", "Image load failed (try ${attempt + 1})") }
            if (attempt == 0) delay(400)
        }
        return null
    }

    // ---------------- Reactions & comments overlay ----------------

    private data class ActivityItem(val author: String?, val body: String, val isEmoji: Boolean)

    /** During a long-enough slide, drift a few of THIS photo's reactions in over it (random
     *  selection). Owner reactions are named; others are unlabeled. Disabled under 10s/slide.
     *  Only reactions appear: iCloud ties a reaction to its photo (associatedAssetRef) but a
     *  comment to the album only, so a comment would land over an unrelated photo. */
    private fun startActivityOverlay(slidePhotos: List<Photo>) {
        activityJob?.cancel()
        b.activityOverlay.visibility = View.GONE
        if (!prefs.showActivity || prefs.slideSeconds <= 10) return
        val pool = ArrayList<ActivityItem>()
        for (p in slidePhotos) for (r in p.reactions) pool.add(ActivityItem(r.authorName, r.emoji, true))
        if (pool.isEmpty()) return
        activityJob = lifecycleScope.launch {
            val total = prefs.slideSeconds * 1000L
            val count = (prefs.slideSeconds / 12).coerceIn(1, minOf(pool.size, 3))
            val chosen = pool.shuffled().take(count)
            val per = total / count
            val hold = (per - 1800).coerceIn(1800, 5000)
            delay(900)   // let the photo settle first
            for (item in chosen) { if (!isActive) break; showOneActivity(item, hold) }
        }
    }

    private suspend fun showOneActivity(item: ActivityItem, holdMs: Long) {
        withContext(Dispatchers.Main) {
            b.activityName.text = item.author ?: ""
            b.activityName.visibility = if (item.author.isNullOrBlank()) View.GONE else View.VISIBLE
            b.activityBody.text = item.body
            b.activityBody.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, if (item.isEmoji) 40f else 24f)
            val ov = b.activityOverlay
            ov.animate().cancel()
            ov.visibility = View.VISIBLE
            ov.alpha = 0f; ov.translationY = dp(60).toFloat()
            ov.animate().alpha(1f).translationY(0f).setDuration(550)
                .setInterpolator(DecelerateInterpolator()).start()
        }
        delay(550 + holdMs)
        withContext(Dispatchers.Main) {
            b.activityOverlay.animate().alpha(0f).translationY(-dp(30).toFloat()).setDuration(500)
                .withEndAction { b.activityOverlay.visibility = View.GONE }.start()
        }
        delay(600)
    }

    // ---------------- Overlays ----------------

    private fun startClock() {
        clockJob?.cancel()
        clockJob = lifecycleScope.launch {
            val timeFmt = frameClockFormat(prefs.clock24Hour)
            val dateFmt = SimpleDateFormat("EEEE, MMMM d", Locale.getDefault())
            while (isActive) {
                // Honor the in-app time-zone override so the shown clock matches the night-dim window.
                val tz = prefs.timeZone
                timeFmt.timeZone = tz; dateFmt.timeZone = tz
                val now = Date()
                b.clock.text = timeFmt.format(now)
                b.lockDate.text = dateFmt.format(now)
                refreshClock()
                delay(10_000)
            }
        }
    }

    private fun startWeatherLoop() {
        weatherJob?.cancel()
        if (!prefs.showWeather) { b.weather.visibility = View.GONE; return }
        weatherJob = lifecycleScope.launch {
            while (isActive) {
                val w = withContext(Dispatchers.IO) { WeatherService.fetch(prefs.weatherLat, prefs.weatherLon) }
                weather = w
                if (w != null) {
                    val place = prefs.weatherPlace.substringBefore(",").trim()
                    val temp = "${w.glyph()} ${w.tempDisplay(prefs.useFahrenheit)}"
                    b.weather.text = if (place.isNotEmpty()) "$place      $temp" else temp
                    b.weather.visibility = View.VISIBLE
                } else b.weather.visibility = View.GONE
                delay(30 * 60_000L)
            }
        }
    }

    /** True when the clock is inside the user's configured night-dim window. */
    private fun inNightWindow(): Boolean {
        if (!prefs.nightDimEnabled) return false
        val now = Calendar.getInstance(prefs.timeZone)
        val cur = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val start = prefs.nightStartHour * 60 + prefs.nightStartMinute
        val end = prefs.nightEndHour * 60 + prefs.nightEndMinute
        return if (start == end) false else if (start < end) cur in start until end else cur >= start || cur < end
    }

    /**
     * The single source of truth for how bright the frame is right now. Awake (daytime, dimming off,
     * or within 3 min of a tap) uses the brightness the control panel set; otherwise it dims to a low
     * fraction of that same value (so night brightness tracks the control panel) plus a soft overlay.
     */
    private fun applyBrightness() {
        if (!::b.isInitialized) return
        val tapAwake = System.currentTimeMillis() - lastInteraction < wakeMs
        val dim = inNightWindow() && !tapAwake
        val level = if (dim) (prefs.brightness * 0.15f) else prefs.brightness
        Brightness.apply(this, level)
        b.nightDim.animate().alpha(if (dim) 0.2f else 0f).setDuration(if (dim) 2000 else 350).start()
    }

    private fun startNightDimLoop() {
        lifecycleScope.launch {
            while (isActive) {
                applyBrightness()
                delay(60_000)
            }
        }
    }

    private fun showHint(text: String, sub: String?) {
        b.hintBox.visibility = View.VISIBLE
        b.hint.text = text
        if (sub.isNullOrBlank()) b.hintSub.visibility = View.GONE else { b.hintSub.text = sub; b.hintSub.visibility = View.VISIBLE }
    }

    private fun showEmptyHint() {
        b.infoBox.visibility = View.GONE; b.bottomScrim.visibility = View.GONE
        showHint("No photos yet", "Tap \u201CAdd Shared Album\u201D to enter an album code, or copy photos to the PhotoFrame folder.")
        b.hintAdd.visibility = View.VISIBLE
    }

    companion object {
        private val longDate = SimpleDateFormat("MMMM d, yyyy", Locale.getDefault())
        /** How long an AirPlay'd still stays up with no further activity before the slideshow resumes. */
        private const val RECEIVED_PHOTO_HOLD_MS = 2 * 60_000L
    }
}


// The frame has its own display preference, independent of Android's system clock.
internal fun frameClockFormat(use24Hour: Boolean) =
    SimpleDateFormat(if (use24Hour) "HH:mm" else "h:mm", Locale.getDefault())
