package com.adam.photoframe

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.Color
import android.graphics.Rect
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnLayout
import java.io.File
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import coil.load
import com.adam.photoframe.databinding.ActivityAlbumDetailBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Apple Photos-style album screen: a rounded-thumbnail grid of every photo in one
 * shared album. Tap a photo to view it full-screen and swipe through; use Select to
 * hide photos from the slideshow rotation; or remove the whole album from the frame.
 */
class AlbumDetailActivity : AppCompatActivity() {

    private lateinit var b: ActivityAlbumDetailBinding
    private lateinit var prefs: Prefs
    private var link = ""
    private var photos: List<Photo> = emptyList()
    private var visiblePhotos: List<Photo> = emptyList()   // photos after the photos/videos filter
    private var mediaFilter = MediaFilter.ALL
    private var comments: List<AlbumComment> = emptyList()

    // Keyed by stable Photo.id, NOT grid position: the album refreshes from the network in the
    // background and re-sorts/adds items, which would otherwise shift what each position points at and
    // hide the wrong photos.
    private val selected = linkedSetOf<String>()
    private var selectMode = false

    private lateinit var gridAdapter: GridAdapter

    private val tfSemi by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold) }
    private val tfReg by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_regular) }

    private fun applyFilter() {
        // If the viewer is open, remember which photo is showing so a background album refresh
        // (which re-sorts/adds items) can't silently slide the pager onto a different photo.
        val anchorId = if (b.viewer.visibility == View.VISIBLE)
            visiblePhotos.getOrNull(b.pager.currentItem)?.id else null
        visiblePhotos = when (mediaFilter) {
            MediaFilter.ALL -> photos
            MediaFilter.PHOTOS -> photos.filter { !it.isVideo }
            MediaFilter.VIDEOS -> photos.filter { it.isVideo }
        }
        gridAdapter.notifyDataSetChanged()
        viewerAdapter.notifyDataSetChanged()
        if (anchorId != null) {
            val idx = visiblePhotos.indexOfFirst { it.id == anchorId }
            if (idx >= 0 && idx != b.pager.currentItem) b.pager.setCurrentItem(idx, false)
        }
    }

    private fun showFilterMenu() {
        val filters = MediaFilter.values()
        MenuCard.show(b.filterMoreBar, filters.map { it.label }, filters.indexOf(mediaFilter), light = prefs.lightMode, backdrop = MenuCard.captureBackdrop(this@AlbumDetailActivity)) { i ->
            mediaFilter = filters[i]
            b.filterChip.setColorFilter(
                if (mediaFilter == MediaFilter.ALL) Theme.icon(prefs.lightMode)
                else android.graphics.Color.parseColor("#0091FF"))
            selected.clear(); if (selectMode) toggleSelectMode()
            applyFilter()
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    /** Prefer the persistent local thumbnail; otherwise fetch once and save one for next time
     *  (so the grid stops touching iCloud derivatives whose URL tokens expire). */
    private fun bindThumb(img: ImageView, p: Photo) {
        val tf = ThumbStore.file(this, p.id)
        if (tf.exists() && tf.length() > 0) {
            img.load(tf) { crossfade(false); memoryCacheKey(p.id) }
        } else {
            img.load(p.fallbackUri ?: p.uri) {
                crossfade(true); memoryCacheKey(p.id); diskCacheKey(p.id)
                listener(onSuccess = { _, result ->
                    // Move the scale+encode+disk write off the main thread (onSuccess runs there) so it
                    // can't stutter grid scrolling. Coil 2.x doesn't recycle the bitmap.
                    (result.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { bmp ->
                        lifecycleScope.launch(Dispatchers.IO) { ThumbStore.write(applicationContext, p.id, bmp) }
                    }
                })
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)   // no screen-switch animation
        b = ActivityAlbumDetailBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        goImmersive()

        // Light/dark: album grid + viewer letterbox follow the manual toggle; viewer controls stay
        // glass/white over photos. (The slideshow itself stays dark.)
        val light = prefs.lightMode
        b.root.setBackgroundColor(Theme.bg(light))
        b.albumTitle.setTextColor(Theme.label(light))
        b.albumCount.setTextColor(Theme.label(light))
        b.viewer.setBackgroundColor(android.graphics.Color.BLACK)   // full-screen letterbox stays black in both themes

        link = intent.getStringExtra(EXTRA_LINK) ?: ""
        b.albumTitle.text = intent.getStringExtra(EXTRA_NAME) ?: "Album"
        // Bold display face set programmatically — XML fontFamily doesn't reliably render the .otf bold.
        b.albumTitle.typeface = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_display_bold)
        b.albumCount.typeface = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold)

        b.root.silenceTapSounds()
        // Shared toolbar system: round buttons via Glass.glassCircle, the Filter/More capsule via the
        // GlassToolbar component, text buttons via Glass.glassPill — each owns its own glass treatment.
        Glass.glassCircle(b.back, light)
        b.filterMoreBar.light = light
        Glass.glassPill(b.selectBtn, light)
        b.selectBtn.setTextColor(Theme.icon(light))
        // Floating glass capsule for the Hide/Show selection actions (centered, bottom).
        b.selBar.background = Glass.capsule(dp(26).toFloat(), light)
        b.selDivider.setBackgroundColor(if (light) 0x1F000000 else 0x33FFFFFF)
        val actionBlue = if (light) 0xFF0088FF.toInt() else 0xFF0091FF.toInt()
        b.hideSelected.setTextColor(actionBlue); b.showSelected.setTextColor(actionBlue)
        b.back.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        b.moreBtn.setOnClickListener { showMore() }
        b.filterChip.setOnClickListener { showFilterMenu() }
        b.selectBtn.setOnClickListener { toggleSelectMode() }
        b.hideSelected.setOnClickListener { applyHidden(true) }
        b.showSelected.setOnClickListener { applyHidden(false) }
        // Light mode: the glass treatments above already themed; just tint the glyphs dark.
        if (light) {
            val tint = android.content.res.ColorStateList.valueOf(Theme.icon(true))
            b.back.imageTintList = tint
            b.filterChip.imageTintList = tint; b.moreBtn.imageTintList = tint
        }

        gridAdapter = GridAdapter()
        b.grid.layoutManager = GridLayoutManager(this, 3)
        b.grid.addItemDecoration(SpacingDecoration(dp(3)))
        b.grid.adapter = gridAdapter

        setupViewer()
        loadPhotos()

        // Zoom the album open from the cover thumbnail the gallery passed (Apple-style). Hide the album
        // content until the cover has grown to full screen, then crossfade it in.
        val zr = intent.getIntArrayExtra(EXTRA_ZOOM_RECT)
        val cover = intent.getStringExtra(EXTRA_COVER)
        canZoom = zr != null && cover != null && File(cover).exists()
        if (canZoom) {
            for (i in 0 until b.root.childCount) b.root.getChildAt(i).alpha = 0f
            b.root.doOnLayout { playFadeIn() }
        }
    }

    // ---------------- Album-cover zoom ----------------

    private var canZoom = false
    private val zoomEase = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private fun finishNoAnim() { finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }

    /** Crossfade the whole album interface in — the Library thumbnail behind dissolves into the full
     *  screen (no cover zoom), matching how the Library opens. */
    private fun playFadeIn() {
        for (i in 0 until b.root.childCount) b.root.getChildAt(i).animate().alpha(1f).setDuration(220).start()
    }

    /** Reverse: fade the album interface back out, then finish without a cut. */
    private fun playFadeOutThenFinish() {
        for (i in 0 until b.root.childCount) b.root.getChildAt(i).animate().alpha(0f).setDuration(170).start()
        b.root.postDelayed({ finishNoAnim() }, 170)
    }

    private val idle by lazy { IdleReturn(this) }
    override fun onUserInteraction() { super.onUserInteraction(); idle.reset() }
    override fun onResume() {
        super.onResume(); idle.reset()
        if (currentVideoVH != null) { seekHandler.removeCallbacks(seekTick); seekHandler.post(seekTick) }
    }
    override fun onPause() {
        super.onPause(); idle.cancel()
        viewerPlayer?.pause()
        seekHandler.removeCallbacks(seekTick)   // don't keep polling a paused player in the background
    }
    override fun onDestroy() {
        super.onDestroy()
        seekHandler.removeCallbacks(seekTick)
        viewerPlayer?.release()
        viewerPlayer = null
        viewerCast.teardown()
    }

    override fun onBackPressed() {
        when {
            viewerCast.onBackPressed() -> {}   // the receiver dropdown was open; just close it
            b.viewer.visibility == View.VISIBLE -> closeViewer()
            selectMode -> toggleSelectMode()
            canZoom -> playFadeOutThenFinish()
            else -> { @Suppress("DEPRECATION") super.onBackPressed(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
        }
    }

    private fun loadPhotos() {
        val token = ICloudSharedAlbum.extractToken(link) ?: link
        // 1) Show the last cached list immediately — the grid fills from local thumbnails with no wait.
        val cached = AlbumCache.load(applicationContext, token)
        if (cached.isNotEmpty()) {
            photos = cached
            applyFilter()
            b.albumCount.text = countText(cached.size)
        } else {
            b.albumCount.text = "Loading\u2026"
        }
        // 2) Refresh from iCloud in the background; update the grid, count, and cache when it returns.
        lifecycleScope.launch {
            val (list, cm) = withContext(Dispatchers.IO) { ICloudSharedAlbum.fetchAlbum(link) }
            comments = cm
            if (list.isNotEmpty()) {
                photos = list
                applyFilter()
                b.albumCount.text = countText(list.size)
                withContext(Dispatchers.IO) { AlbumCache.save(applicationContext, token, list) }
            } else if (cached.isEmpty()) {
                // No cache and nothing came back — explain why rather than leaving a mystery blank.
                b.albumCount.text = when (withContext(Dispatchers.IO) { ICloudSharedAlbum.resolveStatus(link) }) {
                    AlbumStatus.UNAVAILABLE -> "Album unavailable \u2014 the link was turned off or changed"
                    AlbumStatus.LOGIN_REQUIRED -> "This album isn\u2019t shared publicly"
                    AlbumStatus.NETWORK_ERROR -> "Couldn\u2019t load \u2014 check the connection"
                    AlbumStatus.OK -> "No photos yet"
                }
            }
            // cached non-empty but fetch empty (transient blip): keep the cached grid silently.
        }
    }

    private fun countText(n: Int) = if (n == 1) "1 Item" else "$n Items"

    // ---------------- Grid ----------------

    private inner class GridAdapter : RecyclerView.Adapter<GridAdapter.VH>() {
        inner class VH(val v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val dim: View = v.findViewById(R.id.dim)
            val hiddenIcon: ImageView = v.findViewById(R.id.hiddenIcon)
            val check: ImageView = v.findViewById(R.id.check)
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_photo, parent, false).apply { silenceTapSounds() })

        override fun getItemCount() = visiblePhotos.size

        override fun onBindViewHolder(h: VH, position: Int) {
            val p = visiblePhotos[position]
            bindThumb(h.thumb, p)
            val hidden = prefs.isHidden(p.id)
            val isSel = selected.contains(p.id)
            h.hiddenIcon.visibility = if (hidden && !selectMode) View.VISIBLE else View.GONE
            h.check.visibility = if (selectMode) View.VISIBLE else View.GONE
            h.check.setImageResource(if (isSel) R.drawable.ic_check_circle else R.drawable.ic_circle_empty)
            h.dim.visibility = if ((hidden && !selectMode) || (selectMode && isSel)) View.VISIBLE else View.GONE
            h.v.setOnClickListener {
                if (selectMode) toggleSel(position) else openViewer(position, h.thumb)
            }
            h.v.setOnLongClickListener {
                if (!selectMode) { enterSelectMode(); toggleSel(position) }
                true
            }
        }
    }

    private class SpacingDecoration(private val gap: Int) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, s: RecyclerView.State) {
            outRect.set(gap, gap, gap, gap)
        }
    }

    // ---------------- Select mode ----------------

    private fun toggleSelectMode() { if (selectMode) exitSelectMode() else enterSelectMode() }

    /** Natural width of the "Select" pill, captured once so the morph can return to it. */
    private var selectPillWidth = 0
    private var selectAnim: android.animation.ValueAnimator? = null

    private fun enterSelectMode() {
        selectMode = true
        selected.clear()
        morphSelectBtn(toClose = true)
        showSelBar(true)
        gridAdapter.notifyDataSetChanged()
    }

    private fun exitSelectMode() {
        selectMode = false
        selected.clear()
        morphSelectBtn(toClose = false)
        showSelBar(false)
        gridAdapter.notifyDataSetChanged()
    }

    /** Morph the Select pill ⇄ a round ✕ button: entering, it shrinks from the right into a 44dp
     *  circle; the filter/more toolbar to its left slides right to keep even spacing (automatic,
     *  since both sit in an end-anchored row). Exiting reverses it. */
    private fun morphSelectBtn(toClose: Boolean) {
        val btn = b.selectBtn
        if (selectPillWidth == 0) {
            selectPillWidth = btn.width.takeIf { it > 0 }
                ?: run { btn.measure(0, 0); btn.measuredWidth }
        }
        selectAnim?.cancel()   // don't let a prior morph's end-listener fight this one over the width
        val from = btn.width.takeIf { it > 0 } ?: selectPillWidth
        val to = if (toClose) dp(44) else selectPillWidth
        if (toClose) {
            btn.text = "\u2715"; btn.typeface = tfSemi; btn.setPadding(0, 0, 0, 0)
        } else {
            btn.text = "Select"; btn.typeface = tfReg; btn.setPadding(dp(18), 0, dp(18), 0)
        }
        selectAnim = android.animation.ValueAnimator.ofInt(from, to).apply {
            duration = 260
            interpolator = zoomEase
            addUpdateListener { va ->
                btn.layoutParams = btn.layoutParams.apply { width = va.animatedValue as Int }
            }
            addListener(object : android.animation.AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    if (!toClose) btn.layoutParams = btn.layoutParams.apply {
                        width = android.view.ViewGroup.LayoutParams.WRAP_CONTENT
                    }
                }
            })
            start()
        }
    }

    /** Fade + lift the selection capsule in and out. */
    private fun showSelBar(show: Boolean) {
        val bar = b.selBar
        if (show) {
            bar.visibility = View.VISIBLE
            bar.alpha = 0f; bar.translationY = dp(16).toFloat()
            bar.animate().alpha(1f).translationY(0f).setDuration(220).start()
        } else {
            bar.animate().alpha(0f).translationY(dp(16).toFloat()).setDuration(160)
                .withEndAction { bar.visibility = View.GONE }.start()
        }
    }

    private fun toggleSel(pos: Int) {
        val id = visiblePhotos.getOrNull(pos)?.id ?: return
        if (!selected.add(id)) selected.remove(id)
        gridAdapter.notifyItemChanged(pos)
    }

    private fun applyHidden(hidden: Boolean) {
        if (selected.isEmpty()) { exitSelectMode(); return }
        selected.forEach { id -> prefs.setHidden(id, hidden) }
        exitSelectMode()
    }

    // ---------------- Full-screen viewer ----------------

    private lateinit var viewerAdapter: ViewerAdapter

    // ---- AirPlay: browse-and-cast from the album viewer (the TV follows what you're viewing; no cover) ----
    private val viewerCast by lazy {
        ViewerCaster(this, b.root, b.viewerAirplay, prefs.slideSeconds,
            currentPhoto = { visiblePhotos.getOrNull(b.pager.currentItem) },
            currentTexture = { currentVideoVH?.playerView?.videoSurfaceView as? android.view.TextureView },
            videoAspect = { castVideoAspect })   // cached on the main thread; the pump can't touch the player
    }

    // ---- Video playback in the viewer (shared ExoPlayer attached to the current video page) ----
    private var viewerPlayer: ExoPlayer? = null
    @Volatile private var castVideoAspect: Float? = null   // current clip w/h, read by the cast pump thread
    private var currentVideoVH: ViewerAdapter.VH? = null
    private var videoMuted = true
    private var seekDragging = false
    private val seekHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val seekTick = object : Runnable {
        override fun run() {
            updateVideoProgress()
            seekHandler.postDelayed(this, 500)
        }
    }

    private fun ensureViewerPlayer(): ExoPlayer =
        viewerPlayer ?: CastAudio.buildPlayer(this).also { pl ->   // tees PCM so AirPlay can carry the audio
            pl.addListener(object : Player.Listener {
                override fun onIsPlayingChanged(isPlaying: Boolean) { updatePlayPauseIcon() }
                override fun onPlaybackStateChanged(state: Int) {
                    updatePlayPauseIcon()
                    // Keep the loading wheel up until the clip is ready (shared albums can be slow).
                    currentVideoVH?.spinner?.visibility = if (state == Player.STATE_BUFFERING) View.VISIBLE else View.GONE
                }
                override fun onRenderedFirstFrame() { currentVideoVH?.spinner?.visibility = View.GONE }
                override fun onVideoSizeChanged(vs: androidx.media3.common.VideoSize) {
                    castVideoAspect = if (vs.width > 0 && vs.height > 0) vs.width * vs.pixelWidthHeightRatio / vs.height else null
                }
            })
            viewerPlayer = pl
        }

    private fun setupVideoControls() {
        b.btnVideoPlay.setOnClickListener {
            val pl = viewerPlayer ?: return@setOnClickListener
            if (pl.isPlaying) pl.pause()
            else { if (pl.playbackState == Player.STATE_ENDED) pl.seekTo(0); pl.play() }
            idle.reset()
        }
        b.btnVideoMute.setOnClickListener {
            videoMuted = !videoMuted
            viewerPlayer?.volume = if (videoMuted) 0f else 1f
            updateMuteIcon()
            idle.reset()
        }
        b.videoSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar, progress: Int, fromUser: Boolean) {}
            override fun onStartTrackingTouch(sb: SeekBar) { seekDragging = true }
            override fun onStopTrackingTouch(sb: SeekBar) {
                seekDragging = false
                viewerPlayer?.seekTo(sb.progress.toLong()); idle.reset()
            }
        })
    }

    private fun updatePlayPauseIcon() {
        b.btnVideoPlay.setImageResource(
            if (viewerPlayer?.isPlaying == true) R.drawable.ic_pause else R.drawable.ic_play)
    }

    private fun updateMuteIcon() {
        b.btnVideoMute.setImageResource(
            if (videoMuted) R.drawable.ic_volume_off else R.drawable.ic_volume_high)
    }

    private fun updateVideoProgress() {
        val pl = viewerPlayer ?: return
        val dur = pl.duration
        if (dur > 0 && dur != androidx.media3.common.C.TIME_UNSET) b.videoSeek.max = dur.toInt()
        if (!seekDragging) b.videoSeek.progress = pl.currentPosition.toInt()
    }

    /** Attach the shared player to the current page if it's a video (autoplay, muted) and show the
     *  control pill; otherwise detach and hide. Called on open and on every page change. */
    private fun syncVideoForPage(position: Int) {
        detachVideo()
        val p = visiblePhotos.getOrNull(position) ?: return
        if (!p.isVideo || p.videoUrl == null) return
        val rv = b.pager.getChildAt(0) as? RecyclerView ?: return
        val vh = rv.findViewHolderForAdapterPosition(position) as? ViewerAdapter.VH ?: return
        val pl = ensureViewerPlayer()
        vh.playerView.player = pl
        vh.playerView.visibility = View.VISIBLE
        currentVideoVH = vh
        videoMuted = true
        pl.volume = 0f
        pl.repeatMode = Player.REPEAT_MODE_OFF
        pl.setMediaItem(MediaItem.fromUri(p.videoUrl))
        pl.prepare()
        pl.playWhenReady = true
        b.videoControls.visibility = View.VISIBLE
        b.videoControls.alpha = 1f
        b.videoSeek.progress = 0
        updateMuteIcon(); updatePlayPauseIcon()
        seekHandler.removeCallbacks(seekTick); seekHandler.post(seekTick)
    }

    private fun detachVideo() {
        seekHandler.removeCallbacks(seekTick)
        viewerPlayer?.let { it.playWhenReady = false; it.stop() }
        currentVideoVH?.let { it.playerView.player = null; it.playerView.visibility = View.GONE }
        currentVideoVH = null
        b.videoControls.visibility = View.GONE
    }

    private fun setupViewer() {
        viewerAdapter = ViewerAdapter()
        b.pager.adapter = viewerAdapter
        b.pager.offscreenPageLimit = 1   // preload the neighbours so swiping is instant, not black
        setupVideoControls()
        // The full-screen viewer stays DARK in both themes — photos read best on dark chrome, and only
        // the browse screens follow the light/dark toggle. Back is its own circle; info + hide share
        // one glass capsule (the "unified toolbar") that morphs into the info card.
        // Viewer is dark-always: the back circle (Glass.glassCircle) and the GlassToolbar capsule
        // (viewerActions, auto-glass) own their own treatment.
        Glass.glassCircle(b.viewerBack, false)
        b.viewerScrim.visibility = View.VISIBLE
        b.viewerBack.setOnClickListener { closeViewer() }
        b.viewerHide.setOnClickListener {
            val p = visiblePhotos.getOrNull(b.pager.currentItem) ?: return@setOnClickListener
            prefs.setHidden(p.id, !prefs.isHidden(p.id))
            updateViewerHideLabel()
            gridAdapter.notifyItemChanged(b.pager.currentItem)
        }
        b.viewerInfo.setOnClickListener { toggleInfoCard() }
        b.viewerInfoScrim.setOnClickListener { hideInfoCard() }
        b.viewerAirplay.setOnClickListener { viewerCast.onAirplayClick() }
        viewerCast.updateButton()
        b.pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) {
                hideInfoCard()   // the card is about the photo we're leaving
                updateViewerChrome(); idle.reset()
                // Views may not be laid out yet right after setCurrentItem; post so the VH exists.
                b.pager.post { syncVideoForPage(position); viewerCast.onPageChanged() }
            }
        })
    }

    // ---------------- Photo-info card (i button) ----------------

    private val infoDateFmt by lazy { java.text.SimpleDateFormat("MMM d, yyyy 'at' h:mm a", java.util.Locale.getDefault()) }

    private fun toggleInfoCard() {
        if (b.viewerInfoCard.visibility == View.VISIBLE) hideInfoCard() else showInfoCard()
    }

    private fun showInfoCard() {
        val p = visiblePhotos.getOrNull(b.pager.currentItem) ?: return
        buildInfoCard(p)
        b.viewerInfoScrim.visibility = View.VISIBLE
        val card = b.viewerInfoCard
        val cap = b.viewerActions
        card.visibility = View.VISIBLE
        card.alpha = 0f
        // Grow out of the unified toolbar: scale up from the capsule's footprint, pivoting top-right so
        // it unfolds from under the i/hide buttons — the same motion as the Frame's Wi-Fi dropdown.
        card.post {
            card.pivotX = card.width.toFloat(); card.pivotY = 0f
            card.scaleX = cap.width.coerceAtLeast(1).toFloat() / card.width.coerceAtLeast(1)
            card.scaleY = cap.height.coerceAtLeast(1).toFloat() / card.height.coerceAtLeast(1)
            card.animate().scaleX(1f).scaleY(1f).alpha(1f)
                .setDuration(280).setInterpolator(android.view.animation.DecelerateInterpolator(1.4f)).start()
            cap.animate().alpha(0f).setDuration(160).start()
        }
    }

    private fun hideInfoCard() {
        val card = b.viewerInfoCard
        if (card.visibility != View.VISIBLE) return
        b.viewerInfoScrim.visibility = View.GONE
        val cap = b.viewerActions
        card.pivotX = card.width.toFloat(); card.pivotY = 0f
        card.animate()
            .scaleX(cap.width.coerceAtLeast(1).toFloat() / card.width.coerceAtLeast(1))
            .scaleY(cap.height.coerceAtLeast(1).toFloat() / card.height.coerceAtLeast(1))
            .alpha(0f).setDuration(180).setInterpolator(zoomEase)
            .withEndAction { card.visibility = View.GONE }.start()
        cap.animate().alpha(1f).setDuration(200).start()
    }

    private fun buildInfoCard(p: Photo) {
        val light = false   // the full-screen viewer (and its info card) stays dark in both themes
        val card = b.viewerInfoCard
        card.removeAllViews()
        card.background = Glass.glow(dp(20).toFloat(), light)
        // Heading, matching the Wi-Fi / duration dropdown's title treatment.
        card.addView(TextView(this).apply {
            text = "Info"; setTextColor(Theme.icon(light)); typeface = tfSemi
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f); includeFontPadding = false
            setPadding(0, 0, 0, dp(10))
        })
        var any = false
        if (p.dateTaken > 0L) { addInfoRow(card, "Date Taken", infoDateFmt.format(java.util.Date(p.dateTaken)), light); any = true }
        tryExifModel(p)?.let { addInfoRow(card, "Camera", it, light); any = true }
        p.source.takeIf { it.isNotBlank() && !it.equals("Default", true) }
            ?.let { addInfoRow(card, "Shared Album", it, light); any = true }
        if (!any) addInfoRow(card, "", "No details available", light)
    }

    private fun addInfoRow(card: ViewGroup, label: String, value: String, light: Boolean) {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(12) }
        }
        if (label.isNotEmpty()) col.addView(TextView(this).apply {
            text = label; setTextColor(Theme.subtle(light)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = tfSemi; includeFontPadding = false
        })
        col.addView(TextView(this).apply {
            text = value; setTextColor(Theme.icon(light)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = tfReg; includeFontPadding = false
            setPadding(0, if (label.isEmpty()) 0 else dp(1), 0, 0)
        })
        card.addView(col)
    }

    /** Best-effort camera make/model from EXIF. Only local (content:/file:) URIs are read; remote
     *  iCloud photos usually have EXIF stripped, so this returns null and the row is omitted. */
    private fun tryExifModel(p: Photo): String? {
        val uriStr = p.fallbackUri ?: p.uri
        if (!uriStr.startsWith("content:") && !uriStr.startsWith("file:")) return null
        return try {
            contentResolver.openInputStream(android.net.Uri.parse(uriStr))?.use { ins ->
                val exif = android.media.ExifInterface(ins)
                val make = exif.getAttribute(android.media.ExifInterface.TAG_MAKE)?.trim()
                val model = exif.getAttribute(android.media.ExifInterface.TAG_MODEL)?.trim()
                when {
                    !model.isNullOrEmpty() && !make.isNullOrEmpty() && !model.startsWith(make, true) -> "$make $model"
                    !model.isNullOrEmpty() -> model
                    !make.isNullOrEmpty() -> make
                    else -> null
                }
            }
        } catch (t: Throwable) { null }
    }

    // ---- thumbnail ⇄ full-screen mask-reveal zoom (same as the Library) ----

    private var zoomDrawable: android.graphics.drawable.Drawable? = null

    private fun lerpI(a: Int, c: Int, p: Float) = (a + (c - a) * p).toInt()

    private fun rectInRoot(v: View): Rect {
        val vl = IntArray(2); v.getLocationOnScreen(vl)
        val rl = IntArray(2); b.root.getLocationOnScreen(rl)
        val l = vl[0] - rl[0]; val t = vl[1] - rl[1]
        return Rect(l, t, l + v.width, t + v.height)
    }

    private fun findThumbRect(index: Int): Rect? {
        val vh = b.grid.findViewHolderForAdapterPosition(index) ?: return null
        val thumb = vh.itemView.findViewById<View>(R.id.thumb) ?: return null
        if (!thumb.isShown) return null
        return rectInRoot(thumb)
    }

    private fun photoFitRect(index: Int): Rect {
        val w = b.root.width; val h = b.root.height
        val p = visiblePhotos.getOrNull(index)
        val pw = p?.width ?: 0; val ph = p?.height ?: 0
        if (pw <= 0 || ph <= 0) return Rect(0, 0, w, h)
        val ar = pw.toFloat() / ph; val sar = w.toFloat() / h
        return if (sar > ar) { val cw = (h * ar).toInt(); val l = (w - cw) / 2; Rect(l, 0, l + cw, h) }
        else { val ch = (w / ar).toInt(); val t = (h - ch) / 2; Rect(0, t, w, t + ch) }
    }

    private fun currentViewerImage(): android.graphics.drawable.Drawable? {
        val rv = b.pager.getChildAt(0) as? RecyclerView ?: return null
        val vh = rv.findViewHolderForAdapterPosition(b.pager.currentItem) as? ViewerAdapter.VH ?: return null
        return vh.img.drawable
    }

    private fun runClipZoom(dr: android.graphics.drawable.Drawable, thumb: Rect, fit: Rect, opening: Boolean, onEnd: (View) -> Unit) {
        val hero = FrameLayout(this).apply { clipChildren = true }
        val img = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP   // never stretch to the rect's aspect
            val bmp = (dr as? android.graphics.drawable.BitmapDrawable)?.bitmap   // bitmap, not the shared Drawable
            if (bmp != null) setImageBitmap(bmp) else setImageDrawable(dr.constantState?.newDrawable()?.mutate() ?: dr)
        }
        hero.addView(img, FrameLayout.LayoutParams(fit.width(), fit.height(), Gravity.CENTER))
        b.root.addView(hero, FrameLayout.LayoutParams(fit.width(), fit.height()))
        val lp = hero.layoutParams as FrameLayout.LayoutParams
        val imgScaleThumb = thumb.width().toFloat() / minOf(fit.width(), fit.height()).coerceAtLeast(1)
        fun frame(p: Float) {
            lp.width = lerpI(thumb.width(), fit.width(), p); lp.height = lerpI(thumb.height(), fit.height(), p)
            lp.leftMargin = lerpI(thumb.left, fit.left, p); lp.topMargin = lerpI(thumb.top, fit.top, p)
            hero.layoutParams = lp
            val s = imgScaleThumb + (1f - imgScaleThumb) * p
            img.scaleX = s; img.scaleY = s
        }
        val start = if (opening) 0f else 1f; val end = if (opening) 1f else 0f
        frame(start)
        ValueAnimator.ofFloat(start, end).apply {
            duration = 300; interpolator = zoomEase
            addUpdateListener { frame(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() { override fun onAnimationEnd(a: Animator) { onEnd(hero) } })
            start()
        }
    }

    private fun openViewer(index: Int, source: ImageView? = null) {
        b.viewer.visibility = View.VISIBLE
        b.pager.setCurrentItem(index, false)
        updateViewerChrome()
        // setCurrentItem to the already-current page won't fire onPageSelected, so kick off video here.
        b.pager.post { syncVideoForPage(index) }
        val dr = source?.drawable; val from = source?.let { rectInRoot(it) }
        zoomDrawable = dr
        if (dr != null && from != null && b.root.width > 0) {
            b.viewer.alpha = 0f
            runClipZoom(dr, from, photoFitRect(index), opening = true) { hero ->
                b.viewer.animate().alpha(1f).setDuration(120).withEndAction { b.root.removeView(hero) }.start()
            }
        } else b.viewer.alpha = 1f
    }

    private fun closeViewer() {
        hideInfoCard()
        detachVideo()
        viewerCast.teardown()   // leaving the browse context ends the cast
        val cur = b.pager.currentItem
        val dr = currentViewerImage() ?: zoomDrawable
        val target = findThumbRect(cur)
        if (dr != null && target != null && b.root.width > 0) {
            runClipZoom(dr, target, photoFitRect(cur), opening = false) { hero ->
                b.viewer.visibility = View.GONE; b.viewer.alpha = 1f; b.root.removeView(hero)
            }
            b.viewer.alpha = 0f
        } else { b.viewer.visibility = View.GONE; b.viewer.alpha = 1f }
    }

    private fun updateViewerChrome() {
        b.viewerCount.text = "${b.pager.currentItem + 1} of ${visiblePhotos.size}"
        updateViewerHideLabel()
        showReactions(b.viewerReactions, visiblePhotos.getOrNull(b.pager.currentItem)?.reactions)
    }

    private fun updateViewerHideLabel() {
        val p = visiblePhotos.getOrNull(b.pager.currentItem) ?: return
        // Hidden → eye (tap to show); visible → eye-slash (tap to hide).
        b.viewerHide.setImageResource(if (prefs.isHidden(p.id)) R.drawable.ic_eye else R.drawable.ic_eye_slash)
    }

    private inner class ViewerAdapter : RecyclerView.Adapter<ViewerAdapter.VH>() {
        inner class VH(val root: FrameLayout, val img: ZoomableImageView, val spinner: SpinnerView,
                       val playerView: PlayerView) : RecyclerView.ViewHolder(root)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val img = ZoomableImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
                setOnClickListener { toggleViewerBars() }
            }
            // Video surface, overlaid on the poster image; attached to the shared player only while
            // this page is the current one. No built-in controls — we use our own glass pill. Inflated
            // (not new PlayerView(ctx)) so it's a texture_view, which AirPlay can capture via getBitmap().
            val playerView = (LayoutInflater.from(ctx).inflate(R.layout.viewer_video, parent, false) as PlayerView).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
                setBackgroundColor(Color.BLACK)
                setShutterBackgroundColor(Color.TRANSPARENT)   // let the poster show until first frame
                visibility = View.GONE
                setOnClickListener { toggleViewerBars() }
            }
            // iOS-style loading wheel shown until the full photo arrives (so it's never a black screen).
            val spinner = SpinnerView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER)
            }
            val root = FrameLayout(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
                addView(img); addView(playerView); addView(spinner)
            }
            return VH(root, img, spinner, playerView)
        }
        override fun getItemCount() = visiblePhotos.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val p = visiblePhotos[position]
            h.img.resetZoom()
            // Recycled holder: detach any video surface; the image below shows the poster/photo.
            h.playerView.player = null
            h.playerView.visibility = View.GONE
            idle.reset()   // viewing/loading a photo keeps the frame from drifting back to the slideshow
            val tf = ThumbStore.file(this@AlbumDetailActivity, p.id)
            // The loading wheel stays up over the (blurry) thumb until the sharp image arrives.
            h.spinner.visibility = View.VISIBLE
            if (tf.exists() && tf.length() > 0) {
                // Never a black screen: show the local grid thumbnail INSTANTLY, then sharpen on top.
                h.img.load(tf) {
                    crossfade(false); memoryCacheKey(p.id)
                    listener(onSuccess = { _, _ -> loadFull(h, p) }, onError = { _, _ -> loadFull(h, p) })
                }
            } else {
                loadFull(h, p)
            }
        }
        private fun loadFull(h: VH, p: Photo) {
            // Display the MEDIUM derivative, not the full original: it's screen-resolution (so it
            // arrives in well under a second and stays cached), and it's a standard oriented JPEG —
            // which also avoids the full original's occasional wrong rotation (portrait as landscape)
            // on photos whose original carries EXIF the decoder mis-applies.
            val url = p.fallbackUri ?: p.uri
            h.img.load(url) {
                // NO crossfade: Coil's CrossfadeDrawable reports a UNION of placeholder+result intrinsic
                // sizes, so a differently-oriented thumb placeholder would give the matrix a wrong aspect
                // that sticks (portrait photo displayed landscape). A clean drawable keeps orientation right.
                crossfade(false)
                memoryCacheKey("${p.id}:disp"); diskCacheKey("${p.id}:disp")
                placeholderMemoryCacheKey(p.id)   // keep the thumb on screen while the sharp one loads
                listener(
                    onSuccess = { _, _ -> h.spinner.visibility = View.GONE; idle.reset() },
                    onError = { _, _ -> h.spinner.visibility = View.GONE }
                )
            }
        }
    }

    private fun toggleViewerBars() {
        val show = b.viewerBar.visibility != View.VISIBLE
        if (!show) hideInfoCard()   // hiding the chrome dismisses the info card too
        val a = if (show) 1f else 0f
        if (show) { b.viewerBar.visibility = View.VISIBLE; b.viewerScrim.visibility = View.VISIBLE }
        b.viewerBar.animate().alpha(a).setDuration(180).withEndAction {
            if (!show) { b.viewerBar.visibility = View.INVISIBLE; b.viewerScrim.visibility = View.INVISIBLE }
        }.start()
        b.viewerScrim.animate().alpha(a).setDuration(180).start()
        // Keep the video pill in step with the chrome (only when a video is actually showing).
        if (currentVideoVH != null) {
            if (show) b.videoControls.visibility = View.VISIBLE
            b.videoControls.animate().alpha(a).setDuration(180).withEndAction {
                if (!show) b.videoControls.visibility = View.INVISIBLE
            }.start()
        }
    }

    // ---------------- More menu ----------------

    private fun showMore() {
        val items = listOf("View Comments", "Remove Album")
        MenuCard.show(b.filterMoreBar, items, light = prefs.lightMode, backdrop = MenuCard.captureBackdrop(this@AlbumDetailActivity)) { which ->
            when (which) {
                0 -> showComments()
                else -> confirmRemoveAlbum()
            }
        }
    }

    private fun showComments() {
        val fmt = java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault())
        val text = if (comments.isEmpty()) "No comments yet." else comments.joinToString("\n\n") { c ->
            val d = if (c.time > 0) fmt.format(java.util.Date(c.time)) + "\n" else ""
            "$d${c.text}"
        }
        AlertDialog.Builder(this)
            .setTitle("Comments")
            .setMessage(text)
            .setPositiveButton("Close", null)
            .show()
    }

    private fun confirmRemoveAlbum() {
        AlertDialog.Builder(this)
            .setTitle("Remove ${b.albumTitle.text}?")
            .setMessage("Its photos will stop showing on the frame. You can add it back any time.")
            .setPositiveButton("Remove") { _, _ ->
                val tok = ICloudSharedAlbum.extractToken(link)
                prefs.icloudAlbums = prefs.icloudAlbums.filter { ICloudSharedAlbum.extractToken(it) != tok }
                finish()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun goImmersive() {
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
    }

    companion object {
        const val EXTRA_LINK = "link"
        const val EXTRA_NAME = "name"
        const val EXTRA_ZOOM_RECT = "zoom_rect"
        const val EXTRA_COVER = "cover_path"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
