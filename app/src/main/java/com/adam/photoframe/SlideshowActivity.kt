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
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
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
    private var photosSinceMemory = 0

    private var barHideJob: Job? = null
    private var menuPopup: android.widget.PopupWindow? = null
    private var clockHideJob: Job? = null
    private var weatherJob: Job? = null
    private var player: ExoPlayer? = null

    // Manual navigation: a swipe sends +1 (next) / -1 (prev); the slideshow wait resumes on it.
    private var slideIndex = 0
    private val navChannel = Channel<Int>(Channel.CONFLATED)
    private val gestureDetector by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (prefs.clockHideUntilTap) revealClock() else showTopBar(); return true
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

    private val tfSemi by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold) }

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
        prefs = Prefs(this)
        repo = PhotoRepository(this)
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
        ensureStorageAccess()

        b.root.silenceTapSounds()
        @Suppress("ClickableViewAccessibility")
        b.root.setOnTouchListener { _, e -> gestureDetector.onTouchEvent(e) }
        b.btnSettings.setOnClickListener { openSettings() }
        // Shared condensed→fan-out tab bar. On the Frame screen, picking Frame just hides chrome.
        b.frameTabs.bind(FrameTabsView.Tab.FRAME) { tab ->
            when (tab) {
                FrameTabsView.Tab.FRAME -> hideTopBar()
                FrameTabsView.Tab.LIBRARY -> openGallery(false)
                FrameTabsView.Tab.ALBUMS -> openGallery(true)
            }
        }
        b.btnDuration.setOnClickListener { showDurationMenu() }
        b.btnTransition.setOnClickListener { showTransitionMenu() }
        b.hintAdd.setOnClickListener { openAddAlbum() }
        clipRound(b.newBannerThumb, dp(12))
        b.newBanner.setOnClickListener { it.visibility = View.GONE; openGallery(false) }

        startClock()
        startNightDimLoop()
    }

    override fun onResume() {
        super.onResume()
        goImmersive()
        applyClockPosition()
        refreshClock()
        startSlideshow()
        startWeatherLoop()
        maybeCheckForUpdate()
    }

    /** Once a day, see if a newer release is published; if so, download it and offer to install. */
    private fun maybeCheckForUpdate() {
        val now = System.currentTimeMillis()
        if (now - prefs.lastUpdateCheck < 24 * 60 * 60_000L) return
        prefs.lastUpdateCheck = now
        lifecycleScope.launch {
            try {
                val current = try { packageManager.getPackageInfo(packageName, 0).versionName ?: "0" } catch (_: Exception) { "0" }
                val update = UpdateChecker.check(current) ?: return@launch
                val apk = UpdateChecker.download(this@SlideshowActivity, update.apkUrl) ?: return@launch
                if (isFinishing || isDestroyed) return@launch
                androidx.appcompat.app.AlertDialog.Builder(this@SlideshowActivity)
                    .setTitle("Update available")
                    .setMessage("Cloudy Photos ${update.version} is ready to install.")
                    .setPositiveButton("Install") { _, _ ->
                        try { UpdateChecker.install(this@SlideshowActivity, apk) } catch (_: Exception) {}
                    }
                    .setNegativeButton("Later", null)
                    .show()
            } catch (t: Throwable) { Log.w("Update", "check failed", t) }
        }
    }

    override fun onPause() {
        super.onPause()
        slideshowJob?.cancel()
        player?.pause()
        try { menuPopup?.dismiss() } catch (_: Exception) {}; menuPopup = null
    }
    override fun onDestroy() { super.onDestroy(); releaseLocks(); player?.release(); player = null }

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
            1 -> { lp.gravity = Gravity.TOP or Gravity.START; lp.topMargin = px(34); lp.leftMargin = px(40); inner = Gravity.START }
            2 -> { lp.gravity = Gravity.TOP or Gravity.END; lp.topMargin = px(34); lp.rightMargin = px(40); inner = Gravity.END }
            3 -> { lp.gravity = Gravity.CENTER; inner = Gravity.CENTER_HORIZONTAL }
            4 -> { lp.gravity = Gravity.BOTTOM or Gravity.START; lp.bottomMargin = px(44); lp.leftMargin = px(40); inner = Gravity.START }
            5 -> { lp.gravity = Gravity.BOTTOM or Gravity.END; lp.bottomMargin = px(44); lp.rightMargin = px(40); inner = Gravity.END }
            else -> { lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL; lp.topMargin = px(34); inner = Gravity.CENTER_HORIZONTAL }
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
        applyChromeGlass()
        barHideJob?.cancel()
        barHideJob = lifecycleScope.launch { delay(45_000); hideTopBar() }
    }

    private fun hideTopBar() {
        barHideJob?.cancel()
        topBarUp = false
        b.frameTabs.collapse()
        b.chrome.animate().alpha(1f).alpha(0f).setDuration(220).withEndAction { b.chrome.visibility = View.INVISIBLE }.start()
    }

    /** Refract the blurred backdrop through the three chrome pills (Apple liquid glass). */
    private fun applyChromeGlass() {
        // Settings is a fixed 56dp circle: half-height radius = full circle.
        Glass.apply(b.settingsGlass, glassBackdrop, dp(28).toFloat())
        // The pills are wrap_content, so a match_parent glass layer measures to 0 there:
        // size each glass layer to its content and use a half-height radius for a TRUE pill.
        glassOverContent(b.quickGlass, b.quickBar)
        // The tab bar is now the self-contained FrameTabsView with its own capsule background.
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

    private fun showDurationMenu() {
        showMenuCard(b.btnDuration, durLabels, durSecs.indexOf(prefs.slideSeconds)) { i ->
            prefs.slideSeconds = durSecs[i]
        }
    }

    private fun showTransitionMenu() {
        showMenuCard(b.btnTransition, transitionNames, prefs.transition) { i ->
            prefs.transition = i
        }
    }

    /** Dark rounded card that drops from the top-right toolbar (iOS-style expanding menu). */
    private fun showMenuCard(anchor: android.view.View, labels: List<String>, selected: Int, onPick: (Int) -> Unit) {
        val card = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.menu_card)
            val p = dp(6); setPadding(p, p, p, p)
            elevation = dp(14).toFloat()
        }
        val pw = android.widget.PopupWindow(card,
            dp(220), android.view.ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            elevation = dp(14).toFloat()
            isOutsideTouchable = true
        }
        labels.forEachIndexed { i, label ->
            val row = android.widget.TextView(this).apply {
                text = label
                setTextColor(android.graphics.Color.WHITE)
                typeface = tfSemi
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(13), dp(14), dp(13))
                background = androidx.core.content.ContextCompat.getDrawable(context, R.drawable.menu_row)
                isSoundEffectsEnabled = false
                if (i == selected) {
                    setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_check, 0)
                    compoundDrawablePadding = dp(10)
                }
                setOnClickListener { onPick(i); pw.dismiss(); showTopBar() }
            }
            card.addView(row, android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        barHideJob?.cancel()   // keep chrome up while the menu is open
        try { menuPopup?.dismiss() } catch (_: Exception) {}
        menuPopup = pw
        pw.setOnDismissListener { if (topBarUp) showTopBar() }  // restart auto-hide timer
        pw.showAsDropDown(anchor, 0, dp(8), Gravity.END)
    }

    private fun openGallery(albums: Boolean) {
        b.frameTabs.setBadge(FrameTabsView.Tab.LIBRARY, 0)   // new-photo badge cleared once viewed
        startActivity(Intent(this, GalleryActivity::class.java).putExtra(GalleryActivity.EXTRA_ALBUMS, albums))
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
            if (list.isEmpty()) {
                showHint("Loading\u2026", null); b.hintAdd.visibility = View.GONE
                list = repo.reload(); checkNewPhotos(list)
            }
            if (list.isEmpty()) { showEmptyHint(); return@launch }
            b.hintBox.visibility = View.GONE

            var lastReload = System.currentTimeMillis()
            var consecutiveFails = 0
            while (isActive) {
                val n = list.size
                val photo = list[((slideIndex % n) + n) % n]   // wraps for forward and backward swipes
                var step = 1
                // catch Throwable (OOM on a low-RAM frame is an Error, not an Exception) so one bad
                // frame can never kill the loop; every branch waits (and honors a swipe) so we never spin.
                try {
                    if (photo.isVideo && photo.videoUrl != null) {
                        showVideo(photo)                       // blocks during playback
                        consecutiveFails = 0
                        step = waitStep(1200)                  // floor so an instant-fail clip can't spin
                    } else if (showPhoto(photo)) {
                        consecutiveFails = 0
                        if (b.hintBox.visibility == View.VISIBLE) b.hintBox.visibility = View.GONE
                        step = waitStep(prefs.slideSeconds * 1000L)
                    } else {
                        consecutiveFails++
                        if (consecutiveFails >= 3) showHint("Can\u2019t reach your photos \u2014 retrying\u2026", null)
                        step = waitStep(4000)                  // don't tight-loop on load failures
                    }
                } catch (t: Throwable) { Log.w("Slideshow", "show failed", t); step = waitStep(3000) }

                slideIndex += step; photosSinceMemory++
                if (prefs.showMemories && photosSinceMemory >= 12 && Random.nextFloat() < 0.5f) {
                    try { repo.buildMemory()?.let { showMemory(it); photosSinceMemory = 0 } }
                    catch (t: Throwable) { Log.w("Slideshow", "memory failed", t) }
                }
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

    private suspend fun showPhoto(photo: Photo): Boolean {
        val target = if (showingFront) b.imgBack else b.imgFront
        val outgoing = if (showingFront) b.imgFront else b.imgBack
        val vw = b.root.width.coerceAtLeast(640)
        val vh = b.root.height.coerceAtLeast(400)
        val bmp = loadBitmap(photo, vw, vh) ?: return false
        // Defense-in-depth: if a cancelled video left the player up, make sure a photo isn't hidden under it.
        if (b.playerView.visibility != View.GONE) b.playerView.visibility = View.GONE

        val fills = bmp.width.toFloat() / bmp.height >= vw.toFloat() / vh
        // Compute both blurs BEFORE the transition so the glass pills update in lockstep with
        // the incoming photo instead of lagging a frame behind it.
        val letterboxBlur = if (prefs.blurredFill && !fills)
            withContext(Dispatchers.Default) { BlurUtil.blurredFill(bmp, vw / 2, vh / 2) } else null
        val gb = withContext(Dispatchers.Default) { BlurUtil.blurredFill(bmp, vw, vh) }
        // Aim the Ken Burns pan at a face (offline, cached). Only for the Ken Burns transition.
        val face = if (prefs.faceKenBurns && prefs.transition == 0)
            FaceFinder.center(photo.id, bmp) else null

        withContext(Dispatchers.Main) {
            b.bgImage.setImageBitmap(letterboxBlur ?: bmp)
            b.bgScrim.alpha = 1f
            glassBackdrop = gb

            target.setImageBitmap(bmp)
            runTransition(target, outgoing, vw, face)
            showingFront = !showingFront
            applyInfo(photo)
            if (topBarUp) applyChromeGlass()
        }
        return true
    }

    private fun ensurePlayer(): ExoPlayer =
        player ?: ExoPlayer.Builder(this).build().also { it.volume = 0f; player = it }

    /** Play a video item muted; suspends until it ends (capped) or errors, then tidies up. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private suspend fun showVideo(photo: Photo) {
        val vw = b.root.width.coerceAtLeast(640)
        val vh = b.root.height.coerceAtLeast(400)
        // Poster still: blurred fill behind the (letterboxed) video + the glass backdrop.
        val poster = loadBitmap(photo, vw, vh)
        if (poster != null) {
            val blurBg = withContext(Dispatchers.Default) { BlurUtil.blurredFill(poster, vw / 2, vh / 2) }
            withContext(Dispatchers.Main) {
                b.bgImage.setImageBitmap(blurBg); b.bgScrim.alpha = 1f
                glassBackdrop = blurBg
            }
        }
        withContext(Dispatchers.Main) {
            // Transition INTO the clip: dissolve the current photo to the poster still, then
            // the player sits on top of that poster (its shutter is transparent, so the poster
            // shows until the first video frame renders — no black pop, no "load over" the prev).
            if (poster != null) {
                val target = if (showingFront) b.imgBack else b.imgFront
                val outgoing = if (showingFront) b.imgFront else b.imgBack
                target.setImageBitmap(poster)
                crossfade(target, outgoing, 700)
                showingFront = !showingFront
            }
            applyInfo(photo)
            if (topBarUp) applyChromeGlass()

            val p = ensurePlayer()
            b.playerView.player = p
            b.playerView.alpha = 1f
            b.playerView.visibility = View.VISIBLE
            p.volume = 0f
            p.repeatMode = Player.REPEAT_MODE_OFF
            p.setMediaItem(MediaItem.fromUri(photo.videoUrl!!))
            p.prepare()
            p.playWhenReady = true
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
                            if (state == Player.STATE_ENDED) { p.removeListener(listener); if (cont.isActive) cont.resume(Unit) }
                        }
                        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                            p.removeListener(listener); if (cont.isActive) cont.resume(Unit)
                        }
                    }
                    p.addListener(listener)
                    cont.invokeOnCancellation { p.removeListener(listener) }
                    // A clip that already ended or errored in the gap before the listener attached
                    // would otherwise be missed and freeze the frame for the full 90s cap.
                    if (p.playbackState == Player.STATE_ENDED || p.playerError != null) {
                        p.removeListener(listener); if (cont.isActive) cont.resume(Unit)
                    }
                }
            }
        } finally {
            // Always tidy up, even if the slideshow was cancelled mid-clip (onPause / reload). If
            // this is skipped the PlayerView stays VISIBLE above the photo layers and covers the
            // next photo with a frozen frame. NonCancellable so it still runs during cancellation.
            withContext(NonCancellable + Dispatchers.Main) {
                // Park the poster on the layer the next showPhoto will crossfade OUT of, so the
                // next photo dissolves smoothly over the last frame instead of flashing to black.
                val outgoingNext = if (showingFront) b.imgFront else b.imgBack
                val targetNext = if (showingFront) b.imgBack else b.imgFront
                poster?.let { outgoingNext.setImageBitmap(it) }
                outgoingNext.alpha = 1f
                targetNext.alpha = 0f
                // Hide the player beneath the poster (identical frame) — no visible pop.
                b.playerView.animate().cancel()
                b.playerView.alpha = 0f
                b.playerView.visibility = View.GONE
                player?.let { it.playWhenReady = false; it.stop(); it.clearMediaItems() }
            }
        }
    }

    /** Dispatch the configured transition. */
    private fun runTransition(target: ImageView, outgoing: ImageView, vw: Int, face: PointF? = null) {
        // reset any leftover transform on the incoming view
        target.animate().cancel()
        target.scaleX = 1f; target.scaleY = 1f; target.translationX = 0f; target.translationY = 0f
        when (prefs.transition) {
            0 -> { kenBurns(target, face); crossfade(target, outgoing, 1100) }   // Ken Burns + crossfade
            1 -> crossfade(target, outgoing, 1100)                          // Crossfade
            2 -> crossfade(target, outgoing, 420)                           // Dissolve
            3 -> slide(target, outgoing, vw)                                // Slide
            else -> {                                                       // None
                target.alpha = 1f; target.visibility = View.VISIBLE
                outgoing.alpha = 0f
            }
        }
    }

    private fun kenBurns(v: ImageView, face: PointF? = null) {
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

    private fun slide(incoming: ImageView, outgoing: ImageView, vw: Int) {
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
        // Reactions left on this photo in the shared album (grouped: "❤️ 3  👍").
        val rx = photo.reactions
        if (rx.isEmpty()) b.reactionBar.visibility = View.GONE
        else {
            val grouped = rx.groupingBy { it }.eachCount()
            b.reactionBar.text = grouped.entries.joinToString("   ") { (e, c) -> if (c > 1) "$e $c" else e }
            b.reactionBar.visibility = View.VISIBLE
        }
    }

    private suspend fun loadBitmap(photo: Photo, vw: Int, vh: Int): Bitmap? = withContext(Dispatchers.IO) {
        decodeUri(photo.uri, vw, vh) ?: photo.fallbackUri?.let { decodeUri(it, vw, vh) }
    }

    /** Decode a single URI with one retry (transient network hiccups shouldn't drop a photo). */
    private suspend fun decodeUri(uri: String, vw: Int, vh: Int): Bitmap? {
        repeat(2) { attempt ->
            try {
                val req = ImageRequest.Builder(this@SlideshowActivity).data(uri)
                    .size(vw, vh).scale(Scale.FIT).allowHardware(false).build()
                val bmp = (loader.execute(req).drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap
                if (bmp != null) return bmp
            } catch (e: Exception) { Log.w("Slideshow", "load failed $uri (try ${attempt + 1})", e) }
            if (attempt == 0) delay(400)
        }
        return null
    }

    // ---------------- Memories ----------------

    private fun showMemory(card: MemoryCard) {
        lifecycleScope.launch {
            card.backdrop?.let { p ->
                val bmp = loadBitmap(p, b.root.width.coerceAtLeast(640), b.root.height.coerceAtLeast(400))
                if (bmp != null) {
                    val blurred = withContext(Dispatchers.Default) { BlurUtil.blurredFill(bmp, b.root.width / 2, b.root.height / 2) }
                    b.bgImage.setImageBitmap(blurred)
                }
            }
            b.infoBox.visibility = View.GONE
            b.memoryTitle.text = card.title
            b.memorySubtitle.text = card.subtitle ?: ""
            b.memoryCard.alpha = 0f; b.memoryCard.visibility = View.VISIBLE
            b.memoryCard.animate().alpha(1f).setDuration(900).start()
            delay(5000)
            b.memoryCard.animate().alpha(0f).setDuration(900).withEndAction { b.memoryCard.visibility = View.GONE }.start()
        }
    }

    // ---------------- Overlays ----------------

    private fun startClock() {
        lifecycleScope.launch {
            val timeFmt = SimpleDateFormat(if (android.text.format.DateFormat.is24HourFormat(this@SlideshowActivity)) "HH:mm" else "h:mm", Locale.getDefault())
            val dateFmt = SimpleDateFormat("EEEE, MMMM d", Locale.getDefault())
            while (isActive) {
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

    private fun startNightDimLoop() {
        lifecycleScope.launch {
            while (isActive) {
                val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
                val start = prefs.nightStartHour; val end = prefs.nightEndHour
                val night = if (start == end) false else if (start < end) hour in start until end else hour >= start || hour < end
                b.nightDim.animate().alpha(if (night) 0.6f else 0f).setDuration(2000).start()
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
