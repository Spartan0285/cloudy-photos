package com.adam.photoframe

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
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
import com.adam.photoframe.airplay.AirPlay2Link
import com.adam.photoframe.airplay.AirPlayDevice
import com.adam.photoframe.airplay.AirPlayDiscovery
import com.adam.photoframe.airplay.AirPlaySender
import com.adam.photoframe.airplay.AirPlayStore
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import coil.ImageLoader
import coil.request.ImageRequest
import coil.size.Scale
import com.adam.photoframe.databinding.ActivitySlideshowBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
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
    private var castOverlay: View? = null         // dark "Playing on <TV>" cover shown while casting
    private var castOverlayLabel: android.widget.TextView? = null

    // AirPlay (beta): one cast session, kept fed with the current slide; a discovery that runs only
    // while the receiver card is open; the receiver tentatively picked in that card.
    private val caster by lazy { AirPlay2Caster(this, lifecycleScope) }
    private var apDiscovery: AirPlayDiscovery? = null
    private val apDevices = LinkedHashMap<String, AirPlayDevice>()
    private var apConnecting: String? = null      // name of the receiver mid-connect (row shows a spinner)

    // Night dimming: wake to full brightness on a tap, re-dim 3 min after the last interaction.
    private var lastInteraction = 0L
    private val wakeMs = 3 * 60_000L
    private val redimRun = Runnable { applyBrightness() }
    private var activeDialog: android.app.Dialog? = null   // open Wi-Fi password sheet, dismissed on destroy

    // Manual navigation: a swipe sends +1 (next) / -1 (prev); the slideshow wait resumes on it.
    private var slideIndex = 0
    private val navChannel = Channel<Int>(Channel.CONFLATED)
    /** A fresh (unexpired-URL) playlist produced by a background refresh, for the slide loop to pick up. */
    @Volatile private var pendingRefresh: List<Photo>? = null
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
        repo = PhotoRepository(this)
        // One-time cache reset after a thumbnail-handling change, so stale wrong-oriented local
        // thumbnails are purged and regenerated correctly on next view.
        if (prefs.thumbCacheVersion < Prefs.THUMB_CACHE_VERSION) {
            prefs.thumbCacheVersion = Prefs.THUMB_CACHE_VERSION
            lifecycleScope.launch(kotlinx.coroutines.Dispatchers.IO) {
                Storage.clearCache(applicationContext)
                // Photo-list caches stored the raw (wrong-orientation) dimensions; drop them so the
                // next fetch re-saves each photo with the medium derivative's correct dims.
                AlbumCache.clearAll(applicationContext)
                runCatching { java.io.File(applicationContext.filesDir, "playlist_cache.json").delete() }
            }
        }
        // Big persistent disk cache = full-size photos are downloaded once and kept locally
        // (offline-resilient, instant re-shows, smoother transitions). respectCacheHeaders(false)
        // keeps them regardless of iCloud's short cache lifetimes.
        loader = ImageLoader.Builder(this)
            .crossfade(false)
            .allowHardware(false)
            .respectCacheHeaders(false)
            .memoryCache { coil.memory.MemoryCache.Builder(this).maxSizePercent(0.25).build() }
            .diskCache {
                coil.disk.DiskCache.Builder()
                    .directory((externalCacheDir ?: cacheDir).resolve("photo_cache"))
                    .maxSizeBytes(1024L * 1024 * 1024)   // 1 GB
                    .build()
            }
            .build()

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

        startClock()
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
        refreshClock()
        startSlideshow()
        startWeatherLoop()
        refreshUpdateDot()
        b.wifiSignal.refresh()
    }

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
        slideshowJob?.cancel()
        activityJob?.cancel(); b.activityOverlay.visibility = View.GONE
        b.root.removeCallbacks(redimRun)   // don't let the 3-min re-dim fire while another screen is up
        player?.pause()
        apDiscovery?.stop(); apDiscovery = null
    }
    override fun onDestroy() { super.onDestroy(); updateJob?.cancel(); b.root.removeCallbacks(redimRun); try { activeDialog?.dismiss() } catch (_: Exception) {}; releaseLocks(); player?.release(); player = null }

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
    private fun applyChromeScale() {
        // The wraps are laid out at the MAX (open-state) 66dp so the vector + glass rasterize at full
        // resolution; we scale DOWN to the 48dp resting size and back toward 1.0 as the tabs open.
        // Down-scaling a raster stays crisp (the old code scaled a 48dp raster UP to 66dp → blurry).
        val rest = 48f / 66f
        val s = rest + (1f - rest) * tabProgress
        for (w in listOf(b.settingsWrap, b.playPauseWrap, b.muteWrap)) {
            if (w.width == 0) continue
            w.pivotX = w.width / 2f
            w.pivotY = w.height.toFloat()
            w.scaleX = s; w.scaleY = s
        }
    }

    private fun updatePlayPauseChrome() {
        val onVideo = b.playerView.visibility == View.VISIBLE && player?.currentMediaItem != null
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
        b.chrome.animate().alpha(1f).alpha(0f).setDuration(220).withEndAction { b.chrome.visibility = View.INVISIBLE }.start()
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
        val bg = android.graphics.drawable.GradientDrawable().apply {
            setColor(0xF21F1F22.toInt())
            cornerRadius = radiusPx.toFloat()
            setStroke(Math.max(1, dp(1)), 0x26FFFFFF)
        }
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
                labels.forEachIndexed { i, label ->
                    addView(choiceRow(label, i == selected) { onPick(i); dismissMorph() },
                        android.widget.LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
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
                topMargin = dp(6); bottomMargin = dp(2) })
        list.addView(android.widget.TextView(this).apply {
            text = "Slideshow Settings\u2026"; setTextColor(android.graphics.Color.WHITE); typeface = tfRegular
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f); includeFontPadding = false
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
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f)
                setPadding(dp(18), dp(14), dp(18), dp(6))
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
        lifecycleScope.launch {
            val rooted = withContext(Dispatchers.IO) { WifiController.available() }
            if (!rooted) { if (morphHost === host) fillWifiFallback(list); return@launch }
            val nets = withContext(Dispatchers.IO) { WifiController.scan() }
            val current = withContext(Dispatchers.IO) { WifiController.currentSsid() }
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
                topMargin = dp(6); bottomMargin = dp(2) })
        list.addView(android.widget.TextView(this).apply {
            text = "Wi\u2011Fi Settings\u2026"; setTextColor(android.graphics.Color.WHITE); typeface = tfRegular
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f); includeFontPadding = false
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
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f); includeFontPadding = false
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
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) { WifiController.connect(net, password) }
            b.wifiSignal.refresh()
            if (ok) { dismissMorph() }
            else {
                val nets = withContext(Dispatchers.IO) { WifiController.scan() }
                val cur = withContext(Dispatchers.IO) { WifiController.currentSsid() }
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
        morphHost = null
        morphGlass = null
        apDiscovery?.stop(); apDiscovery = null   // discovery runs only while a card (AirPlay) is open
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
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f)
                setPadding(dp(18), dp(14), dp(18), dp(6))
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
        apDevices.clear()
        apDiscovery = AirPlayDiscovery(this).also {
            it.start(object : AirPlayDiscovery.Listener {
                override fun onDeviceFound(device: AirPlayDevice) {
                    if (!device.isScreen) return   // screens only (Apple TV / Mac), not audio speakers
                    runOnUiThread { if (morphHost === host) { apDevices[device.name] = device; renderApList(list, morphGlass) } }
                }
                override fun onDeviceLost(device: AirPlayDevice) {
                    runOnUiThread { if (morphHost === host) { apDevices.remove(device.name); renderApList(list, morphGlass) } }
                }
            })
        }
    }

    private fun apStatusRow(text: String) = android.widget.TextView(this).apply {
        this.text = text; setTextColor(0xB3FFFFFF.toInt()); typeface = tfSemi
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(dp(18), dp(14), dp(18), dp(14)); isSoundEffectsEnabled = false
    }

    private fun renderApList(list: android.widget.LinearLayout, glass: ImageView?) {
        list.removeAllViews()
        if (apDevices.isEmpty()) list.addView(apStatusRow("Searching for receivers\u2026"))
        else for (device in apDevices.values) list.addView(apRow(device, list, glass))
        glass?.post { Glass.apply(glass, glassBackdrop, morphRadius) }
    }

    /** One receiver row: [check/spinner] [AirPlay glyph] [name]. Tap to connect (pairing if needed);
     *  tap the one you're casting to to stop. No separate Start/Stop footer. */
    private fun apRow(device: AirPlayDevice, list: android.widget.LinearLayout, glass: ImageView?): View {
        val castingThis = caster.casting && caster.device?.name == device.name
        val connectingThis = apConnecting == device.name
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
                if (castingThis) 0xFF0091FF.toInt() else android.graphics.Color.WHITE); alpha = 0.9f
        }, android.widget.LinearLayout.LayoutParams(dp(26), dp(26)).apply { marginStart = dp(6) })
        row.addView(android.widget.TextView(this).apply {
            text = device.name
            setTextColor(if (castingThis) 0xFF0091FF.toInt() else android.graphics.Color.WHITE); typeface = tfRegular
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 20f); includeFontPadding = false
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }, android.widget.LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(10) })
        row.isEnabled = device.isResolved
        row.setOnClickListener {
            if (!device.isResolved || apConnecting != null) return@setOnClickListener
            if (caster.casting && caster.device?.name == device.name) {
                caster.stop(); setCastOverlay(false); renderApList(list, glass)
            } else {
                castOrPair(device, list, glass)
            }
        }
        return row
    }

    /** Connect to a receiver: cast straight away if we hold its pairing, else run PIN pairing first.
     *  On success the picker closes and the cast overlay takes over. */
    private fun castOrPair(device: AirPlayDevice, list: android.widget.LinearLayout, glass: ImageView?) {
        val id = device.txt["deviceid"] ?: device.name
        if (AirPlayStore.pairing(this, id) == null) { beginPairing(device, id, list, glass); return }
        startCast(device, list, glass) { paired -> if (paired) beginPairing(device, id, list, glass) }
    }

    /** Start casting to a device we're already paired with. [onNeedsPairing] fires if the stored
     *  pairing turned out stale, so the caller can fall back to PIN pairing. */
    private fun startCast(device: AirPlayDevice, list: android.widget.LinearLayout, glass: ImageView?,
                          onNeedsPairing: (Boolean) -> Unit) {
        apConnecting = device.name; renderApList(list, glass)
        caster.start(device, currentCastJpeg(), prefs.slideSeconds) { result ->
            apConnecting = null
            when (result) {
                AirPlay2Caster.Result.OK -> {
                    setCastOverlay(true, device.name)
                    caster.sendSlide(castBmpA, castBmpB)   // start on the current full-res slide at once
                    dismissMorph()
                }
                AirPlay2Caster.Result.NEEDS_PAIRING -> onNeedsPairing(true)
                AirPlay2Caster.Result.UNREACHABLE -> {
                    toast("Couldn\u2019t reach ${device.name} \u2014 make sure it\u2019s awake on this Wi\u2011Fi")
                    renderApList(list, glass)
                }
                AirPlay2Caster.Result.FAILED -> {
                    toast("${device.name} didn\u2019t accept the stream \u2014 see logcat"); renderApList(list, glass)
                }
            }
        }
    }

    /** Ask the TV to show its code, prompt for the 4-digit PIN, run pair-setup, then cast. */
    private fun beginPairing(device: AirPlayDevice, id: String, list: android.widget.LinearLayout, glass: ImageView?) {
        apConnecting = device.name; renderApList(list, glass)
        lifecycleScope.launch {
            val link = AirPlay2Link(device.host ?: "", device.port)
            val started = withContext(Dispatchers.IO) {
                try { link.connect(); link.pairPinStart() }
                catch (t: Throwable) { Log.w("AirPlay2", "pin-start failed", t); false }
            }
            if (!started) {
                withContext(Dispatchers.IO) { try { link.close() } catch (_: Exception) {} }
                apConnecting = null; renderApList(list, glass)
                toast("Couldn\u2019t reach ${device.name}"); return@launch
            }
            promptPin(device, id, link, list, glass)
        }
    }

    private fun promptPin(device: AirPlayDevice, id: String, link: AirPlay2Link,
                          list: android.widget.LinearLayout, glass: ImageView?) {
        val field = android.widget.EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            hint = "0000"; setTextColor(android.graphics.Color.WHITE); setHintTextColor(0x66FFFFFF)
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 22f); letterSpacing = 0.3f
            filters = arrayOf(android.text.InputFilter.LengthFilter(4))
            setPadding(dp(24), dp(10), dp(24), dp(10))
        }
        val cancel = {
            lifecycleScope.launch { withContext(Dispatchers.IO) { try { link.close() } catch (_: Exception) {} } }
            apConnecting = null; renderApList(list, glass)
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Pair with ${device.name}")
            .setMessage("Enter the 4\u2011digit code shown on the TV.")
            .setView(field)
            .setCancelable(true)
            .setOnCancelListener { cancel() }
            .setNegativeButton("Cancel") { _, _ -> cancel() }
            .setPositiveButton("Pair") { _, _ ->
                val pin = field.text?.toString()?.trim().orEmpty()
                if (pin.length < 4) { cancel(); toast("Need the 4\u2011digit code") }
                else completePairing(device, id, pin, link, list, glass)
            }
            .show()
    }

    private fun completePairing(device: AirPlayDevice, id: String, pin: String, link: AirPlay2Link,
                                list: android.widget.LinearLayout, glass: ImageView?) {
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                val cid = AirPlayStore.clientId(this@SlideshowActivity)
                val ltsk = AirPlayStore.clientLtsk(this@SlideshowActivity)
                try {
                    val creds = link.pairSetupPin(pin, cid, ltsk) ?: return@withContext false
                    AirPlayStore.savePairing(this@SlideshowActivity, id, creds)
                    true
                } catch (t: Throwable) {
                    Log.w("AirPlay2", "pairing error", t); false
                } finally { try { link.close() } catch (_: Exception) {} }
            }
            apConnecting = null
            if (ok) startCast(device, list, glass) { }   // paired → go straight to casting
            else { AirPlayStore.forgetPairing(this@SlideshowActivity, id); renderApList(list, glass)
                toast("Pairing with ${device.name} failed \u2014 check the code and try again") }
        }
    }

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    /** iOS-style AirPlay cover on the frame while casting: the content is on the TV, not here. The
     *  slideshow keeps running behind it to feed the stream; a tap stops the cast. */
    private fun setCastOverlay(on: Boolean, name: String? = null) {
        if (on) {
            val ov = castOverlay ?: buildCastOverlay().also { castOverlay = it; b.root.addView(it) }
            castOverlayLabel?.text = "Playing on ${name?.takeUnless { it.isBlank() } ?: "Apple TV"}"
            ov.bringToFront()
            ov.visibility = View.VISIBLE
            ov.animate().cancel(); ov.alpha = 0f
            ov.animate().alpha(1f).setDuration(320).start()
        } else {
            val ov = castOverlay ?: return
            ov.animate().cancel()
            ov.animate().alpha(0f).setDuration(280).withEndAction { ov.visibility = View.GONE }.start()
        }
    }

    private fun buildCastOverlay(): View {
        fun centered(top: Int) = android.widget.LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(top)
        }
        val wrap = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(0xFF0B0B0C.toInt())   // fully opaque — the content is on the TV, not here
            isClickable = true; isFocusable = true    // swallow taps so the slideshow behind isn't poked
            clipChildren = false; clipToPadding = false
        }
        val col = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false; clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER)
        }
        col.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_airplay)
            setColorFilter(0xFFFFFFFF.toInt())
            layoutParams = centered(0).apply { width = dp(80); height = dp(80) }
        })
        castOverlayLabel = android.widget.TextView(this).apply {
            setTextColor(0xFFFFFFFF.toInt()); textSize = 22f; typeface = tfRegular
            gravity = Gravity.CENTER; layoutParams = centered(22)
        }
        col.addView(castOverlayLabel)
        col.addView(android.widget.TextView(this).apply {
            text = "Disconnect"; setTextColor(0xFFFFFFFF.toInt()); textSize = 16f
            typeface = tfSemi; gravity = Gravity.CENTER
            setPadding(dp(30), dp(12), dp(30), dp(13))
            layoutParams = centered(26)
            isClickable = true; isFocusable = true
            setOnClickListener { caster.stop(); setCastOverlay(false) }
            Glass.glassPill(this, false)          // liquid-glass pill over the dark cover
        })
        wrap.addView(col)
        return wrap
    }

    /** JPEG for the current slide to cast: the cached thumb for the shown photo (null when none yet). */
    private fun currentCastJpeg(): ByteArray? {
        val id = currentPhotoId ?: prefs.lastFrameId
        if (id.isBlank()) return null
        val f = ThumbStore.file(this, id)
        return try { if (f.exists() && f.length() > 0L) f.readBytes() else null } catch (_: Throwable) { null }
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
    private fun openSettings() { startActivity(Intent(this, SettingsActivity::class.java)) }

    private fun reloadSoon() {
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { repo.reload() }
            if (list.isNotEmpty()) { b.hintBox.visibility = View.GONE; checkNewPhotos(list); startSlideshow() }
        }
    }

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

    private fun startSlideshow() {
        slideshowJob?.cancel()
        slideshowJob = lifecycleScope.launch {
            var list = repo.photos
            var usedCache = false
            if (list.isEmpty()) {
                // Show last session's photos instantly from disk, then refresh in the background,
                // instead of making the frame sit on "Loading…" through the CloudKit cold fetch.
                val cached = withContext(Dispatchers.IO) { repo.loadCache() }
                if (cached.isNotEmpty()) { list = cached; usedCache = true }
            }
            if (list.isEmpty()) {
                showHint("Loading\u2026", null); b.hintAdd.visibility = View.GONE
                list = repo.reload(); checkNewPhotos(list)
            }
            if (list.isEmpty()) { showEmptyHint(); return@launch }
            b.hintBox.visibility = View.GONE

            var lastReload = System.currentTimeMillis()
            // Always kick a refresh IMMEDIATELY and in parallel (not after the first slide). Two
            // reasons: (1) when we started from the cache, its URL tokens may already have expired,
            // so this gets fresh URLs in a few seconds — what cut the cold-start "Can't reach your
            // photos" window; (2) it runs detectNewPhotos promptly, so the new-photo banner appears
            // soon after you add photos and whenever you return to the frame — not only on the
            // 15-min reload cycle. The loop picks up the result via pendingRefresh (which also runs
            // checkNewPhotos); photos already cached by id keep showing meanwhile.
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val r = repo.reload()
                    if (r.isNotEmpty() && !repo.showingDefaults) pendingRefresh = r
                } catch (_: Throwable) {}
            }
            var consecutiveFails = 0
            var slides: List<List<Photo>> = emptyList()
            var slidesPortrait = b.root.height > b.root.width
            var slidesSrc: List<Photo>? = null
            while (isActive) {
                // Pick up a background refresh (fresh URLs / new photos) the moment it's ready.
                pendingRefresh?.let { fresh ->
                    pendingRefresh = null
                    checkNewPhotos(fresh)
                    list = fresh
                    slidesSrc = null                 // force a regroup below
                    lastReload = System.currentTimeMillis()
                }
                // (Re)group the photos into slides whenever the source list or the screen orientation
                // changes: off-orientation (and square) photos are paired 2-up; the rest are singles.
                val portraitScreen = b.root.height > b.root.width
                if (slidesSrc !== list || slidesPortrait != portraitScreen || slides.isEmpty()) {
                    slides = buildSlides(list, portraitScreen)
                    slidesSrc = list; slidesPortrait = portraitScreen
                }
                if (slides.isEmpty()) { waitStep(2000); continue }
                val m = slides.size
                val slide = slides[((slideIndex % m) + m) % m]   // wraps for forward and backward swipes
                var step = 1
                // catch Throwable (OOM on a low-RAM frame is an Error, not an Exception) so one bad
                // frame can never kill the loop; every branch waits (and honors a swipe) so we never spin.
                try {
                    if (slide.size == 1 && slide[0].isVideo && slide[0].videoUrl != null) {
                        showVideo(slide[0])                    // video always plays full-screen
                        consecutiveFails = 0
                        step = waitStep(1200)                  // floor so an instant-fail clip can't spin
                    } else if (showSlide(slide)) {
                        consecutiveFails = 0
                        if (b.hintBox.visibility == View.VISIBLE) b.hintBox.visibility = View.GONE
                        step = waitStep(prefs.slideSeconds * 1000L)
                    } else {
                        consecutiveFails++
                        if (consecutiveFails >= 3) showHint("Can\u2019t reach your photos \u2014 retrying\u2026", null)
                        step = waitStep(4000)                  // don't tight-loop on load failures
                    }
                } catch (t: Throwable) { Log.w("Slideshow", "show failed", t); step = waitStep(3000) }

                slideIndex += step                             // one slide per step (pairing is pre-grouped)
                if (System.currentTimeMillis() - lastReload > 15 * 60_000L) {
                    try {
                        val refreshed = repo.reload()
                        // Only swap in refreshed photos if they're REAL (a transient outage that
                        // falls back to stock defaults must not replace the family photos).
                        if (refreshed.isNotEmpty() && !repo.showingDefaults) { checkNewPhotos(refreshed); list = refreshed; slideIndex = 0 }
                    } catch (t: Throwable) { Log.w("Slideshow", "reload failed", t) }
                    lastReload = System.currentTimeMillis()
                }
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

    /** Show one slide: a single full-screen photo, or two photos paired 2-up (each filling 50%). */
    private suspend fun showSlide(items: List<Photo>): Boolean {
        val two = items.size == 2
        val portraitScreen = b.root.height > b.root.width
        val vw = b.root.width.coerceAtLeast(640)
        val vh = b.root.height.coerceAtLeast(400)

        // Load each at the size of the cell it will occupy.
        val bmps = ArrayList<Bitmap>(items.size)
        for (it in items) {
            val cw = if (!two) vw else if (portraitScreen) vw else vw / 2
            val ch = if (!two) vh else if (portraitScreen) vh / 2 else vh
            bmps.add(loadBitmap(it, cw, ch) ?: return false)
        }
        val first = bmps[0]
        // A single photo that matches the screen orientation fills it (centerCrop, no bars). Only a
        // leftover unpaired off-orientation photo is letterboxed with a blurred fill behind.
        val matchSingle = !two && photoFits(items[0], portraitScreen)
        val letterboxBlur = if (!two && !matchSingle && prefs.blurredFill)
            withContext(Dispatchers.Default) { BlurUtil.blurredFill(first, vw / 2, vh / 2) } else null
        val gb = withContext(Dispatchers.Default) { BlurUtil.blurredFill(first, vw, vh) }
        // Face-aimed Ken Burns only for a single full photo with the Ken Burns transition.
        val face = if (!two && prefs.faceKenBurns && prefs.transition == 0)
            FaceFinder.center(items[0].id, first) else null

        withContext(Dispatchers.Main) {
            b.bgImage.setImageBitmap(letterboxBlur ?: gb)
            b.bgScrim.alpha = 1f
            glassBackdrop = gb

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
            runTransition(targetStage, outgoingStage, cellA, if (two) cellB else null, vw, if (two) null else face, two)
            showingFront = !showingFront
            // Coming out of a video? The clip's final frame is still showing beneath the stages;
            // once this photo has crossfaded over it, hide + clear the player.
            if (b.playerView.visibility == View.VISIBLE) {
                b.playerView.animate().cancel()
                b.playerView.animate().alpha(0f).setStartDelay(650).setDuration(350)
                    .withEndAction {
                        b.playerView.visibility = View.GONE; b.playerView.alpha = 1f
                        player?.let { it.stop(); it.clearMediaItems() }
                        if (topBarUp) updatePlayPauseChrome()   // video gone → drop the play/pause button
                    }.start()
            }
            applyInfo(items[0])   // caption comes from the primary photo
            prefs.lastFrameId = items[0].id   // Widgets screen uses the last shown photo as its backdrop
            currentPhotoId = items[0].id      // double-tap opens this exact photo in the Library
            castBmpA = bmps[0]; castBmpB = bmps.getOrNull(1)     // remember the live slide for a fresh cast
            if (caster.casting) {                                // keep the AirPlay receiver on the live slide
                Log.i("AirPlay2", "slide advance -> cast id=${items[0].id} two=${bmps.size == 2}")
                caster.sendSlide(bmps[0], bmps.getOrNull(1))
            } else if (castOverlay?.visibility == View.VISIBLE) {
                setCastOverlay(false)                            // cast ended elsewhere → drop the cover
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

    private fun ensurePlayer(): ExoPlayer =
        player ?: ExoPlayer.Builder(this).build().also { it.volume = 0f; player = it }

    /** Suspend until the player is ready to show its first frame (STATE_READY), or ends/errors, or
     *  the timeout elapses. A short settle follows so the frame is on the surface before we reveal it. */
    private suspend fun awaitVideoReady(timeoutMs: Long) {
        withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Unit> { cont ->
                val p = player
                // READY = first frame ready; ENDED/IDLE = finished or a swipe stopped it before it buffered.
                if (p == null || p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_ENDED || p.playbackState == Player.STATE_IDLE) {
                    if (cont.isActive) cont.resume(Unit); return@suspendCancellableCoroutine
                }
                lateinit var l: Player.Listener
                l = object : Player.Listener {
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_READY || state == Player.STATE_ENDED || state == Player.STATE_IDLE) {
                            p.removeListener(l); if (cont.isActive) cont.resume(Unit)
                        }
                    }
                    override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                        p.removeListener(l); if (cont.isActive) cont.resume(Unit)
                    }
                }
                p.addListener(l)
                cont.invokeOnCancellation { p.removeListener(l) }
            }
        }
        delay(120)   // let the first frame land on the surface before the photo dissolves away
    }

    /** Play a video item muted; suspends until it ends (capped) or errors, then tidies up. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun showVideo(photo: Photo) {
        val vw = b.root.width.coerceAtLeast(640)
        val vh = b.root.height.coerceAtLeast(400)
        // Poster still: blurred fill behind the (letterboxed) video + the glass backdrop.
        val poster = loadBitmap(photo, vw, vh)
        var videoGlass: Bitmap? = null
        if (poster != null) {
            val blurBg = withContext(Dispatchers.Default) { BlurUtil.blurredFill(poster, vw / 2, vh / 2) }
            videoGlass = blurBg
            withContext(Dispatchers.Main) {
                b.bgImage.setImageBitmap(blurBg); b.bgScrim.alpha = 1f
                // Don't touch glassBackdrop / the chrome yet: the video doesn't fade in until it has
                // buffered (below), so updating the controls now makes them change a second too early.
            }
        }
        withContext(Dispatchers.Main) {
            // Start the clip UNDER the current photo (the player sits below the stages). We leave the
            // outgoing photo fully visible for now so nothing blank/poster shows while the video is
            // still buffering — the dissolve happens only once the first frame is actually ready.
            val p = ensurePlayer()
            b.playerView.player = p
            b.playerView.animate().cancel()
            b.playerView.alpha = 1f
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
            p.setMediaItem(MediaItem.fromUri(photo.videoUrl!!))
            p.prepare()
            p.playWhenReady = true

            applyInfo(photo)
            currentPhotoId = photo.id   // double-tap opens this exact clip in the Library
            startActivityOverlay(listOf(photo))
        }
        // Hold the outgoing photo until the clip has actually buffered + drawn its first frame, then
        // dissolve the photo away to reveal the playing video. This avoids the blank/poster flash
        // that showed when we faded out before the video was ready.
        awaitVideoReady(6000)
        withContext(Dispatchers.Main) {
            if (player?.playbackState != Player.STATE_IDLE) {
                b.stageFront.animate().alpha(0f).setDuration(500).start()
                b.stageBack.animate().alpha(0f).setDuration(500).start()
                // Change the chrome WITH the video reveal (not a second early, while it was buffering):
                // now the glass refraction + the play/pause button match what is actually on screen.
                if (topBarUp) {
                    videoGlass?.let { glassBackdrop = it }
                    updatePlayPauseChrome()
                    applyChromeGlass(fade = true)
                }
            }
        }
        // While casting, pump the player's decoded frames into the live canvas so the clip plays on
        // the TV too (one continuous stream, no re-handshake). ~11fps, aspect-preserved, capped at 720.
        var videoPump: Job? = null
        if (caster.casting) {
            val texture = b.playerView.videoSurfaceView as? android.view.TextureView
            if (texture != null) videoPump = lifecycleScope.launch(Dispatchers.Default) {
                while (isActive && caster.casting) {
                    try {
                        val tw = texture.width; val th = texture.height
                        if (texture.isAvailable && tw > 0 && th > 0) {
                            val s = 720f / maxOf(tw, th)
                            val cap = texture.getBitmap(maxOf(2, (tw * s).toInt()), maxOf(2, (th * s).toInt()))
                            if (cap != null) { caster.sendVideoFrame(cap); cap.recycle() }
                        }
                    } catch (_: Throwable) {}
                    delay(90)
                }
            }
        }
        // Wait for playback to finish; cap so one very long clip can't stall the slideshow.
        try {
            withTimeoutOrNull(90_000L) {
                suspendCancellableCoroutine<Unit> { cont ->
                    val p = player
                    if (p == null) { if (cont.isActive) cont.resume(Unit); return@suspendCancellableCoroutine }
                    lateinit var listener: Player.Listener
                    listener = object : Player.Listener {
                        override fun onPlaybackStateChanged(state: Int) {
                            // ENDED = clip finished; IDLE = a swipe called stop() to skip it — both end the wait.
                            if (state == Player.STATE_ENDED || state == Player.STATE_IDLE) { p.removeListener(listener); if (cont.isActive) cont.resume(Unit) }
                        }
                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            p.removeListener(listener); if (cont.isActive) cont.resume(Unit)
                        }
                    }
                    p.addListener(listener)
                    cont.invokeOnCancellation { p.removeListener(listener) }
                    // A clip that already ended, was stopped, or errored in the gap before the listener
                    // attached would otherwise be missed and freeze the frame for the full 90s cap.
                    if (p.playbackState == Player.STATE_ENDED || p.playbackState == Player.STATE_IDLE || p.playerError != null) {
                        p.removeListener(listener); if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        } finally {
            videoPump?.cancel()
            if (caster.casting) caster.endVideo()   // TV returns to the slideshow; next sendSlide fills it
            // Pause at the FINAL frame and leave the player visible beneath the stages. The next
            // showSlide crossfades the next photo directly over that frame (a true dissolve) and
            // then hides + clears the player. NonCancellable so this runs even on cancellation.
            withContext(NonCancellable + Dispatchers.Main) {
                player?.playWhenReady = false   // hold the last frame; do not clear/snap to poster
            }
        }
    }

    /** Dispatch the configured transition between two stage layers. [kenCell] (and [kenCellB] for a
     *  2-up) get the Ken Burns move when that transition is selected; both photos of a 2-up pan. */
    private fun runTransition(target: View, outgoing: View, kenCell: View, kenCellB: View?, vw: Int, face: PointF?, two: Boolean) {
        // reset any leftover transform on the incoming stage + its cell(s)
        target.animate().cancel()
        target.scaleX = 1f; target.scaleY = 1f; target.translationX = 0f; target.translationY = 0f
        for (c in listOfNotNull(kenCell, kenCellB)) {
            c.animate().cancel(); c.scaleX = 1f; c.scaleY = 1f; c.translationX = 0f; c.translationY = 0f
        }
        when {
            // 2-up: gentle crossfade; both halves Ken Burns too when that transition is on.
            two -> { if (prefs.transition == 0) { kenBurns(kenCell); kenCellB?.let { kenBurns(it) } }; crossfade(target, outgoing, 900) }
            prefs.transition == 0 -> { kenBurns(kenCell, face); crossfade(target, outgoing, 1100) }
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
        incoming.alpha = 0f; incoming.visibility = View.VISIBLE
        incoming.animate().alpha(1f).setDuration(dur).setInterpolator(DecelerateInterpolator()).start()
        outgoing.animate().alpha(1f).alpha(0f).setDuration(dur).start()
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
        val key = "${photo.id}@${vw}x${vh}"
        val bmp = decodeUri(photo.uri, vw, vh, key) ?: photo.fallbackUri?.let { decodeUri(it, vw, vh, key) }
        // Save a persistent local thumbnail so the Library/Albums grids can show this photo without
        // ever re-fetching it (even if its URL token has since expired). Writes once per id.
        if (bmp != null && !photo.isVideo) ThumbStore.write(applicationContext, photo.id, bmp)
        bmp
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
            } catch (e: Exception) { Log.w("Slideshow", "load failed $uri (try ${attempt + 1})", e) }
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
        lifecycleScope.launch {
            val timeFmt = SimpleDateFormat(if (android.text.format.DateFormat.is24HourFormat(this@SlideshowActivity)) "HH:mm" else "h:mm", Locale.getDefault())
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
        showHint("No photos yet", "Tap \u201CAdd Shared Album\u201D to paste a public iCloud link, or copy photos to the PhotoFrame folder.")
        b.hintAdd.visibility = View.VISIBLE
    }

    companion object {
        private val longDate = SimpleDateFormat("MMMM d, yyyy", Locale.getDefault())
    }
}
