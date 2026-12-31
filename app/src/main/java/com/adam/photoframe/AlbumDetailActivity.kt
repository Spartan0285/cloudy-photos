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
import coil.imageLoader
import coil.request.ImageRequest
import android.content.res.ColorStateList
import com.adam.photoframe.databinding.ActivityAlbumDetailBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Apple Photos-style album screen: a rounded-thumbnail grid of every photo in one
 * shared album. Tap a photo to view it full-screen and swipe through; use Select to
 * hide photos from the slideshow rotation; or remove the whole album from the frame.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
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
        b.selBar.background = Glass.capsule(dp(22).toFloat(), light)   // match every other capsule's 22dp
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

    private val idle by lazy { IdleReturn(this) { CastState.isCasting } }   // don't return to the frame while ANY screen is casting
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
        lifecycleScope.launch {
            // 1) Show the last cached list immediately — the grid fills from local thumbnails with no wait.
            val cached = withContext(Dispatchers.IO) { AlbumCache.load(applicationContext, token) }
            if (cached.isNotEmpty()) {
                photos = cached
                applyFilter()
                b.albumCount.text = countText(cached.size)
            } else {
                b.albumCount.text = "Loading\u2026"
            }
            // 2) Refresh from iCloud in the background; update the grid, count, and cache when it returns.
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
            val videoBadge: ImageView = v.findViewById(R.id.videoBadge)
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
            h.videoBadge.visibility = if (p.isVideo && !selectMode) View.VISIBLE else View.GONE   // play glyph on clips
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
            videoAspect = { castVideoAspect },   // cached on the main thread; the pump can't touch the player
            chromeLight = { viewerChromeLight() })
    }

    // ---- Video playback in the viewer (shared ExoPlayer attached to the current video page) ----
    private var viewerPlayer: ExoPlayer? = null
    @Volatile private var castVideoAspect: Float? = null   // current clip w/h, read by the cast pump thread
    @Volatile private var currentVideoVH: ViewerAdapter.VH? = null   // also read by the off-main cast pump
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
        attachVideoToPage(position, p, 10)
    }

    /** Attach the player to [position]'s page, retrying across frames until the ViewHolder is bound
     *  (right after a swipe it often isn't) so a cast never sits on the stale poster. */
    private var videoLoad: kotlinx.coroutines.Job? = null
    private fun attachVideoToPage(position: Int, p: Photo, tries: Int) {
        if (b.pager.currentItem != position) return
        val rv = b.pager.getChildAt(0) as? RecyclerView
        val vh = rv?.findViewHolderForAdapterPosition(position) as? ViewerAdapter.VH
        if (vh == null) {
            if (tries > 0) b.pager.postDelayed({ attachVideoToPage(position, p, tries - 1) }, 32L)
            return
        }
        val pl = ensureViewerPlayer()
        vh.playerView.player = pl
        // Letterbox bars match the photo pages' themed background (white at rest in light mode).
        vh.playerView.setBackgroundColor(viewerBgTarget())
        vh.playerView.visibility = View.VISIBLE
        currentVideoVH = vh
        videoMuted = true
        pl.volume = 0f
        pl.repeatMode = Player.REPEAT_MODE_OFF
        val url = p.videoUrl ?: return
        videoLoad?.cancel()
        pl.stop()
        videoLoad = lifecycleScope.launch {
            val file = withContext(Dispatchers.IO) { OfflinePhotos.video(applicationContext, p) }
            if (currentVideoVH !== vh || !lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) return@launch
            pl.setMediaItem(MediaItem.fromUri(file?.let { android.net.Uri.fromFile(it).toString() } ?: url))
            pl.prepare()
            pl.playWhenReady = true
        }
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
            override fun onPageScrolled(position: Int, offset: Float, offsetPx: Int) {
                b.filmstrip.setPosition(position, offset)   // swiping the photo turns the dial
            }
            override fun onPageSelected(position: Int) {
                hideInfoCard()   // the card is about the photo we're leaving
                updateViewerChrome(); idle.reset()
                b.filmstrip.setCurrent(position)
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
        // Grow out of the unified toolbar capsule — the same morph as the Frame's Wi-Fi dropdown.
        card.post { MenuCard.growFromAnchor(card, cap) }
    }

    private fun hideInfoCard() {
        val card = b.viewerInfoCard
        if (card.visibility != View.VISIBLE) return
        b.viewerInfoScrim.visibility = View.GONE
        MenuCard.shrinkToAnchor(card, b.viewerActions) { card.visibility = View.GONE }
    }

    private fun buildInfoCard(p: Photo) {
        val light = false   // the full-screen viewer (and its info card) stays dark in both themes
        val card = b.viewerInfoCard
        card.removeAllViews()
        Glass.frostCard(card, light)   // canonical frosted card — same material as the morph it grows from
        // Heading, matching the Wi-Fi / duration dropdown's title treatment.
        card.addView(TextView(this).apply {
            text = "Info"; setTextColor(Theme.icon(light)); typeface = tfSemi
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); includeFontPadding = false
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
            text = value; setTextColor(Theme.icon(light)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 19f)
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
        // The photo rests in the band between the top toolbar and the bottom filmstrip (matches
        // ZoomableImageView's inset fit), so the open/close zoom hero lands exactly on it.
        val w = b.root.width; val h = b.root.height
        val top = dp(72); val avail = (h - top - dp(96)).coerceAtLeast(1)
        val p = visiblePhotos.getOrNull(index)
        val pw = p?.width ?: 0; val ph = p?.height ?: 0
        if (pw <= 0 || ph <= 0) return Rect(0, top, w, top + avail)
        val ar = pw.toFloat() / ph; val sar = w.toFloat() / avail
        return if (sar > ar) { val cw = (avail * ar).toInt(); val l = (w - cw) / 2; Rect(l, top, l + cw, top + avail) }
        else { val ch = (w / ar).toInt(); val t = top + (avail - ch) / 2; Rect(0, t, w, t + ch) }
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
        // The top toolbar's buttons are elevation-lifted glass, so the opaque viewer doesn't cover
        // them by z-order alone. Hide the whole toolbar row while the viewer owns the screen.
        b.gridToolbar.visibility = View.GONE
        // Fresh viewer: at-rest theme (white bg in light mode), chrome styled to match, strip bound.
        viewerZoomed = false; viewerImmersive = false
        setViewerBg(viewerRestBg())
        styleViewerChrome()
        b.viewerBar.visibility = View.VISIBLE; b.viewerBar.alpha = 1f
        b.viewerScrim.visibility = if (viewerChromeLight()) View.GONE else View.VISIBLE
        b.viewerScrim.alpha = if (viewerChromeLight()) 0f else 1f
        b.filmstrip.alpha = 1f; b.filmstrip.visibility = View.VISIBLE
        b.filmstrip.bind(
            count = visiblePhotos.size, current = index,
            loader = { i, size, cb -> loadFilmThumb(i, size, cb) },
            onSeek = { i -> b.pager.setCurrentItem(i, false) },
        )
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
        bgAnim?.cancel(); viewerZoomed = false; viewerImmersive = false
        detachVideo()
        viewerCast.teardown()   // leaving the browse context ends the cast
        val cur = b.pager.currentItem
        val dr = currentViewerImage() ?: zoomDrawable
        val target = findThumbRect(cur)
        if (dr != null && target != null && b.root.width > 0) {
            runClipZoom(dr, target, photoFitRect(cur), opening = false) { hero ->
                b.viewer.visibility = View.GONE; b.viewer.alpha = 1f; b.root.removeView(hero)
                b.gridToolbar.visibility = View.VISIBLE
            }
            b.viewer.alpha = 0f
        } else { b.viewer.visibility = View.GONE; b.viewer.alpha = 1f; b.gridToolbar.visibility = View.VISIBLE }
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
                       val playerView: PlayerView) : RecyclerView.ViewHolder(root) {
            // Show the wheel only if the image is still loading after a beat, so scrubbing fast through
            // cached pages doesn't flash a spinner on every page.
            var fullJob: kotlinx.coroutines.Job? = null
            val showSpinner = Runnable { spinner.visibility = View.VISIBLE }
        }
        private fun armSpinner(h: VH) { h.spinner.removeCallbacks(h.showSpinner); h.spinner.visibility = View.GONE; h.spinner.postDelayed(h.showSpinner, 260) }
        private fun clearSpinner(h: VH) { h.spinner.removeCallbacks(h.showSpinner); h.spinner.visibility = View.GONE }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val img = ZoomableImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
                // Rest the photo in the band between the top toolbar and the bottom filmstrip.
                insetTop = dp(72).toFloat(); insetBottom = dp(96).toFloat()
                onZoomChanged = { z -> onViewerZoomChanged(z) }
                setOnClickListener { onViewerTap() }
            }
            // Video surface, overlaid on the poster image; attached to the shared player only while
            // this page is the current one. No built-in controls — we use our own glass pill. Inflated
            // (not new PlayerView(ctx)) so it's a texture_view, which AirPlay can capture via getBitmap().
            val playerView = (LayoutInflater.from(ctx).inflate(R.layout.viewer_video, parent, false) as PlayerView).apply {
                layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
                setBackgroundColor(Color.BLACK)
                setShutterBackgroundColor(Color.TRANSPARENT)   // let the poster show until first frame
                visibility = View.GONE
                setOnClickListener { onViewerTap() }
            }
            // iOS-style loading wheel shown until the full photo arrives (so it's never a black screen).
            val spinner = SpinnerView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER)
            }
            val root = FrameLayout(ctx).apply {
                layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
                addView(img); addView(playerView); addView(spinner)
                silenceTapSounds()   // viewer page taps (incl. the immersive toggle) make no click tone
            }
            return VH(root, img, spinner, playerView)
        }
        override fun getItemCount() = visiblePhotos.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val p = visiblePhotos[position]
            h.fullJob?.cancel()
            h.img.resetZoom()
            // Recycled holder: detach any video surface; the image below shows the poster/photo.
            h.playerView.player = null
            h.playerView.visibility = View.GONE
            idle.reset()   // viewing/loading a photo keeps the frame from drifting back to the slideshow
            val tf = ThumbStore.file(this@AlbumDetailActivity, p.id)
            // The loading wheel stays up over the (blurry) thumb until the sharp image arrives.
            armSpinner(h)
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
            h.fullJob?.cancel()
            h.fullJob = lifecycleScope.launch {
                val file = withContext(Dispatchers.IO) { OfflinePhotos.local(applicationContext, p) }
                if (h.bindingAdapterPosition == RecyclerView.NO_POSITION) return@launch
                display(h, p, file)
            }
        }

        private fun display(h: VH, p: Photo, file: java.io.File?) {
            h.img.load(file ?: p.fallbackUri ?: p.uri) {
                // NO crossfade: Coil's CrossfadeDrawable reports a UNION of placeholder+result intrinsic
                // sizes, so a differently-oriented thumb placeholder would give the matrix a wrong aspect
                // that sticks (portrait photo displayed landscape). A clean drawable keeps orientation right.
                crossfade(false)
                memoryCacheKey("${p.cacheId}:disp"); diskCacheKey("${p.cacheId}:disp")
                placeholderMemoryCacheKey(p.id)   // keep the thumb on screen while the sharp one loads
                listener(
                    onSuccess = { _, _ -> clearSpinner(h); idle.reset() },
                    onError = { _, _ -> if (file != null) display(h, p, null) else clearSpinner(h) }
                )
            }
        }
    }

    /** A tap toggles distraction-free immersive viewing; while zoomed it just peeks the controls. */
    private fun onViewerTap() {
        if (viewerZoomed) {
            showViewerChrome(b.viewerBar.visibility != View.VISIBLE)
            return
        }
        viewerImmersive = !viewerImmersive
        styleViewerChrome()
        animateViewerBg(viewerBgTarget())
        showViewerChrome(!viewerImmersive)
        currentVideoVH?.playerView?.setBackgroundColor(viewerBgTarget())
    }

    // ---------------- Full-screen viewer: theme + zoom state ----------------
    // At rest the viewer follows the app theme (white in light mode); pinch-to-zoom drops the
    // background to black and fades the chrome away, and zooming back out restores the theme.
    private var viewerZoomed = false
    // Distraction-free mode: a tap drops the viewer to a black background with no chrome and HOLDS it
    // across swipes (tap again to restore), so photos can be browsed on black with nothing in the way.
    private var viewerImmersive = false
    private var viewerBgColor = Color.BLACK
    private var bgAnim: ValueAnimator? = null

    private fun viewerDark() = viewerZoomed || viewerImmersive
    private fun viewerChromeLight() = prefs.lightMode && !viewerDark()
    private fun viewerRestBg() = if (prefs.lightMode) Color.WHITE else Color.BLACK
    private fun viewerBgTarget() = if (viewerDark()) Color.BLACK else viewerRestBg()

    private fun styleViewerChrome() {
        val light = viewerChromeLight()
        Glass.glassCircle(b.viewerBack, light)
        b.viewerActions.light = light
        val tint = ColorStateList.valueOf(Theme.icon(light))
        b.viewerBack.imageTintList = tint
        b.viewerAirplay.imageTintList = tint
        b.viewerInfo.imageTintList = tint
        b.viewerHide.imageTintList = tint
        b.viewerCount.setTextColor(Theme.icon(light))
        viewerCast.updateButton()   // airplay button follows cast state over the plain theme tint
    }

    private fun setViewerBg(color: Int) { bgAnim?.cancel(); viewerBgColor = color; b.viewer.setBackgroundColor(color) }

    private fun animateViewerBg(to: Int) {
        if (viewerBgColor == to) return
        bgAnim?.cancel()
        bgAnim = ValueAnimator.ofObject(android.animation.ArgbEvaluator(), viewerBgColor, to).apply {
            duration = 220
            addUpdateListener { viewerBgColor = it.animatedValue as Int; b.viewer.setBackgroundColor(viewerBgColor) }
            start()
        }
    }

    private fun showViewerChrome(show: Boolean) {
        if (!show) hideInfoCard()
        val light = viewerChromeLight()
        val barA = if (show) 1f else 0f
        if (show) b.viewerBar.visibility = View.VISIBLE
        b.viewerBar.animate().alpha(barA).setDuration(180).withEndAction {
            if (!show) b.viewerBar.visibility = View.INVISIBLE
        }.start()

        val scrimShow = show && !light
        if (scrimShow) b.viewerScrim.visibility = View.VISIBLE
        b.viewerScrim.animate().alpha(if (scrimShow) 1f else 0f).setDuration(180).withEndAction {
            if (!scrimShow) b.viewerScrim.visibility = View.INVISIBLE
        }.start()

        val stripShow = show && !viewerZoomed
        if (stripShow) b.filmstrip.visibility = View.VISIBLE
        b.filmstrip.animate().alpha(if (stripShow) 1f else 0f).setDuration(180).withEndAction {
            if (!stripShow) b.filmstrip.visibility = View.INVISIBLE
        }.start()

        if (currentVideoVH != null) {
            if (show) b.videoControls.visibility = View.VISIBLE
            b.videoControls.animate().alpha(barA).setDuration(180).withEndAction {
                if (!show) b.videoControls.visibility = View.INVISIBLE
            }.start()
        }
    }

    private fun onViewerZoomChanged(zoomed: Boolean) {
        if (zoomed == viewerZoomed) return
        viewerZoomed = zoomed
        if (zoomed) hideInfoCard()
        // Zoom and immersive share the dark state, so zooming out returns to whichever immersive was.
        styleViewerChrome()
        animateViewerBg(viewerBgTarget())
        showViewerChrome(!viewerDark())
        currentVideoVH?.playerView?.setBackgroundColor(viewerBgTarget())
    }

    private fun loadFilmThumb(index: Int, sizePx: Int, cb: (android.graphics.Bitmap?) -> Unit) {
        val p = visiblePhotos.getOrNull(index) ?: return cb(null)
        val tf = ThumbStore.file(this, p.id)
        val data: Any = if (tf.exists() && tf.length() > 0) tf else (p.fallbackUri ?: p.uri)
        imageLoader.enqueue(
            ImageRequest.Builder(this).data(data).size(sizePx.coerceAtLeast(1)).allowHardware(false)
                .target(
                    onSuccess = { d -> cb((d as? android.graphics.drawable.BitmapDrawable)?.bitmap) },
                    onError = { _ -> cb(null) },
                ).build()
        )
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
        IosAlert.showMessage(this, "Comments", text)
    }

    private fun confirmRemoveAlbum() {
        IosAlert.confirm(this, "Remove ${b.albumTitle.text}?",
            "Its photos will stop showing on the frame. You can add it back any time.", "Remove") {
            val tok = ICloudSharedAlbum.extractToken(link)
            prefs.icloudAlbums = prefs.icloudAlbums.filter { ICloudSharedAlbum.extractToken(it) != tok }
            finish()
        }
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
