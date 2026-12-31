package com.adam.photoframe

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.animation.AnimatorListenerAdapter
import android.animation.Animator
import android.animation.ValueAnimator
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import coil.load
import coil.imageLoader
import coil.request.ImageRequest
import com.adam.photoframe.databinding.ActivityGalleryBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Tap-to-open gallery for the frame: a Library tab (every photo across all shared albums)
 * and a Shared Albums tab (album cards + Add tile). Replaces the album list that used to
 * live inside Settings.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class GalleryActivity : AppCompatActivity() {

    private lateinit var b: ActivityGalleryBinding
    private lateinit var prefs: Prefs

    private val repo by lazy { (application as CloudyApp).repository }
    private var allPhotos: List<Photo> = emptyList()
    private var visiblePhotos: List<Photo> = emptyList()   // allPhotos after the photos/videos filter
    private var mediaFilter = MediaFilter.ALL
    private lateinit var photoAdapter: PhotoAdapter
    private lateinit var albumAdapter: AlbumAdapter
    private var showingAlbums = false
    private var currentMode = ViewSwitcherBar.Mode.ALL
    private var pendingOpenPhotoId: String? = null   // deep-link: open this photo full-screen once loaded
    private var directToViewer = false               // launched straight into the viewer (from a Frame double-tap)

    private fun applyFilter() {
        // If the viewer is open, remember which photo is showing so a background reload (which
        // re-sorts/adds items) can't silently slide the pager onto a different photo.
        val anchorId = if (b.viewer.visibility == View.VISIBLE)
            visiblePhotos.getOrNull(b.pager.currentItem)?.id else null
        val base = when (mediaFilter) {
            MediaFilter.ALL -> allPhotos
            MediaFilter.PHOTOS -> allPhotos.filter { !it.isVideo }
            MediaFilter.VIDEOS -> allPhotos.filter { it.isVideo }
        }
        // Chronological, newest first; photos with an unknown date (0) fall to the end.
        visiblePhotos = base.sortedWith(
            compareByDescending<Photo> { if (it.dateTaken > 0L) it.dateTaken else Long.MIN_VALUE }
                .thenBy { it.id })
        updateEmpty()
        photoAdapter.notifyDataSetChanged()
        viewerAdapter.notifyDataSetChanged()
        if (currentMode != ViewSwitcherBar.Mode.ALL) rebuildGroupRows()
        updateLibraryHeader()
        if (anchorId != null) {
            val idx = visiblePhotos.indexOfFirst { it.id == anchorId }
            if (idx >= 0 && idx != b.pager.currentItem) b.pager.setCurrentItem(idx, false)
        }
        maybeOpenPendingPhoto()
    }

    /** Deep-link from the Frame (double-tap a slide): open that photo full-screen once it's in the list. */
    private fun maybeOpenPendingPhoto() {
        val id = pendingOpenPhotoId ?: return
        val idx = visiblePhotos.indexOfFirst { it.id == id }
        if (idx < 0) return   // not in the loaded set yet; a later refresh may still bring it in
        pendingOpenPhotoId = null
        b.libraryGrid.post {
            (b.libraryGrid.layoutManager as? GridLayoutManager)?.scrollToPositionWithOffset(idx, 0)
            openViewer(idx)
        }
    }

    private val monthYearFmt by lazy { java.text.SimpleDateFormat("LLLL yyyy", java.util.Locale.getDefault()) }

    private fun libraryCountText(): String {
        val n = visiblePhotos.size
        val noun = when (mediaFilter) {
            MediaFilter.PHOTOS -> if (n == 1) "Photo" else "Photos"
            MediaFilter.VIDEOS -> if (n == 1) "Video" else "Videos"
            MediaFilter.ALL -> if (n == 1) "Item" else "Items"
        }
        return "$n $noun"
    }

    /** Subheading under the title: the total count at the top of the grid, switching to the month/year
     *  of the top-most visible photo as the user scrolls (Apple Photos style). */
    private fun updateLibraryHeader() {
        if (showingAlbums) { b.galleryCount.visibility = View.GONE; return }
        b.galleryCount.visibility = View.VISIBLE
        val lm = b.libraryGrid.layoutManager as? GridLayoutManager
        val first = lm?.findFirstVisibleItemPosition() ?: 0
        b.galleryCount.text = if (first >= 1) {
            val d = visiblePhotos.getOrNull(first)?.dateTaken ?: 0L
            if (d > 0L) monthYearFmt.format(java.util.Date(d)) else libraryCountText()
        } else libraryCountText()
    }

    private val tfSemi by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold) }
    private val tfDispSemi by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_display_semibold) }
    private val tfDispBold by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_display_bold) }
    private val tfReg by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_regular) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun coverDir() = File(cacheDir, "albumcovers")

    /** Load a grid thumbnail: prefer the persistent local thumbnail (no network, survives URL expiry);
     *  otherwise fetch the derivative once and save a local thumbnail from it for next time. */
    private fun bindThumb(img: ImageView, p: Photo) {
        val tf = ThumbStore.file(this, p.id)
        if (tf.exists() && tf.length() > 0) {
            img.load(tf) { crossfade(false); memoryCacheKey(p.id) }
        } else {
            img.load(p.fallbackUri ?: p.uri) {
                crossfade(true); memoryCacheKey(p.id); diskCacheKey(p.id)
                listener(onSuccess = { _, result ->
                    // onSuccess fires on the main thread; the scale+encode+disk write must not run there
                    // (it stutters grid scrolling). Coil 2.x doesn't recycle the bitmap, so it's safe to
                    // hand off to IO.
                    (result.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { bmp ->
                        lifecycleScope.launch(Dispatchers.IO) { ThumbStore.write(applicationContext, p.id, bmp) }
                    }
                })
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)   // no animation switching screens
        b = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        goImmersive()
        Brightness.apply(this, prefs)
        b.root.silenceTapSounds()

        // Set the bold display face programmatically — android:fontFamily in XML doesn't reliably
        // render our .otf bold face, so the title came out at the system default (not bold).
        b.galleryTitle.typeface = tfDispBold
        b.galleryCount.typeface = tfSemi   // bold subheading (XML fontFamily won't load the .otf)
        // Light/dark: the Library, Albums grid and the viewer's letterbox backdrop follow the manual
        // toggle (the slideshow stays dark). Viewer controls stay glass/white — they sit over photos.
        val light = prefs.lightMode
        b.root.setBackgroundColor(Theme.bg(light))
        b.galleryTitle.setTextColor(Theme.label(light))
        b.galleryCount.setTextColor(Theme.label(light))
        b.viewer.setBackgroundColor(Color.BLACK)   // full-screen letterbox stays black in both themes
        if (light) {
            // A dark top scrim would fight the now-black title; use a light one so the title stays
            // legible as photos scroll beneath it.
            b.headerScrim.background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Theme.bg(true), 0x00F2F2F7))
        }
        photoAdapter = PhotoAdapter()
        b.libraryGrid.layoutManager = GridLayoutManager(this, prefs.libraryColumns)
        b.libraryGrid.addItemDecoration(SpacingDecoration(dp(3)))
        b.libraryGrid.adapter = photoAdapter
        b.libraryGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            private var userScroll = false
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) userScroll = true
                else if (state == RecyclerView.SCROLL_STATE_IDLE) userScroll = false
            }
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                updateLibraryHeader()
                // Only collapse on a real user drag — a programmatic grid swap (switching tabs) must
                // NOT collapse the bar, or it jumps closed then re-opens.
                if (userScroll && (dx != 0 || dy != 0)) {
                    b.frameTabs.collapseIfExpanded()
                    if (!showingAlbums) showSwitcher()
                }
            }
        })

        albumAdapter = AlbumAdapter()
        b.albumsGrid.layoutManager = GridLayoutManager(this, 3)
        b.albumsGrid.addItemDecoration(SpacingDecoration(dp(10)))
        b.albumsGrid.adapter = albumAdapter
        b.albumsGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            private var userScroll = false
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) userScroll = true
                else if (state == RecyclerView.SCROLL_STATE_IDLE) userScroll = false
            }
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (userScroll && (dx != 0 || dy != 0)) {
                    b.frameTabs.collapseIfExpanded()
                    if (!showingAlbums) showSwitcher()
                }
            }
        })

        setupViewer()
        b.filterChip.setOnClickListener { showFilterMenu() }
        // Light/dark for the browse chrome (filter chip, tab bar, Years/Months/All switcher). The chip
        // uses the shared round-button glass (fill + rim glow + lift) so it matches every other round
        // button in both themes, instead of a hand-set background.
        Glass.glassCircle(b.filterChip, prefs.lightMode)
        if (prefs.lightMode) b.filterChip.imageTintList = android.content.res.ColorStateList.valueOf(Theme.icon(true))
        b.frameTabs.setLight(prefs.lightMode)
        b.viewSwitcher.setLight(prefs.lightMode)
        pendingOpenPhotoId = intent.getStringExtra(EXTRA_OPEN_PHOTO_ID)
        directToViewer = pendingOpenPhotoId != null
        // Jump straight to full-screen (from a Frame double-tap): show the viewer immediately so the
        // Library grid never flashes. It fills in as soon as the photo is found (instant from cache).
        if (directToViewer) { b.viewer.visibility = View.VISIBLE; b.viewer.alpha = 1f }
        selectTab(intent.getBooleanExtra(EXTRA_ALBUMS, false) && pendingOpenPhotoId == null)
        // Shared condensed→fan-out tab bar: Frame returns to the slideshow; Library/Albums switch here.
        b.frameTabs.bind(if (showingAlbums) FrameTabsView.Tab.ALBUMS else FrameTabsView.Tab.LIBRARY) { tab ->
            when (tab) {
                FrameTabsView.Tab.FRAME -> {
                    // Carry the open tab group back to the Frame, which plays the close animation + fade.
                    FrameTabsView.closeOnNextArrival = true
                    finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0)
                }
                // In-place grid switch: keep the bar at the fanned end state, differing only in focus
                // (no collapse/re-open jump).
                FrameTabsView.Tab.LIBRARY -> { selectTab(false); b.frameTabs.setExpandedInstant(FrameTabsView.Tab.LIBRARY) }
                FrameTabsView.Tab.ALBUMS -> { selectTab(true); b.frameTabs.setExpandedInstant(FrameTabsView.Tab.ALBUMS) }
                FrameTabsView.Tab.WIDGETS -> {
                    startActivity(Intent(this@GalleryActivity, WidgetsActivity::class.java))
                    @Suppress("DEPRECATION") overridePendingTransition(0, 0); finish()
                }
            }
        }
        // Years/Months/All switcher: centered on the Library, shown while the main bar is condensed.
        setupGrouped()
        b.viewSwitcher.bind(ViewSwitcherBar.Mode.ALL,
            setOf(ViewSwitcherBar.Mode.ALL, ViewSwitcherBar.Mode.MONTHS, ViewSwitcherBar.Mode.YEARS)) { mode ->
            setMode(mode)
        }
        b.frameTabs.onExpandChanged = { updateSwitcherVisibility() }
        // Switching to this screen from another tab? Arrive at the fanned END STATE instantly (no
        // open animation) — only the focused tab differs. It stays open until the user interacts
        // elsewhere (scroll / tap outside).
        if (FrameTabsView.openOnNextArrival) {
            FrameTabsView.openOnNextArrival = false
            b.frameTabs.setExpandedInstant(if (showingAlbums) FrameTabsView.Tab.ALBUMS else FrameTabsView.Tab.LIBRARY)
        }
        updateSwitcherVisibility()
    }

    private val idle by lazy { IdleReturn(this) { CastState.isCasting } }   // don't return to the frame while ANY screen is casting
    override fun onUserInteraction() { super.onUserInteraction(); idle.reset() }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        // Collapse the fanned-out tab bar when the user touches anywhere else (grid, a photo).
        if (ev.actionMasked == android.view.MotionEvent.ACTION_DOWN && ::b.isInitialized
            && b.frameTabs.isExpanded()) {
            val r = android.graphics.Rect()
            b.frameTabs.getGlobalVisibleRect(r)
            if (!r.contains(ev.rawX.toInt(), ev.rawY.toInt())) b.frameTabs.collapseIfExpanded()
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        (b.libraryGrid.layoutManager as? GridLayoutManager)?.spanCount = prefs.libraryColumns
        albumAdapter.notifyDataSetChanged()
        updateEmpty()
        if (loadedRevision != prefs.sourceVersion) loadPhotos()
        refreshMeta()
        idle.reset()
        if (currentVideoVH != null) { seekHandler.removeCallbacks(seekTick); seekHandler.post(seekTick) }
    }

    override fun onPause() {
        super.onPause()
        idle.cancel()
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
        if (viewerCast.onBackPressed()) return
        if (b.viewer.visibility == View.VISIBLE) closeViewer()
        else { @Suppress("DEPRECATION") super.onBackPressed(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
    }

    private fun selectTab(albums: Boolean) {
        showingAlbums = albums
        b.galleryTitle.text = if (albums) "Shared Albums" else "Library"
        b.albumsGrid.visibility = if (albums) View.VISIBLE else View.GONE
        b.filterChip.visibility = if (albums) View.GONE else View.VISIBLE   // filter is Library-only
        if (albums) {
            b.libraryGrid.visibility = View.GONE
            b.groupedGrid.visibility = View.GONE
            b.galleryCount.visibility = View.GONE
        } else {
            applyModeVisibility()
            updateLibraryHeader()
        }
        updateSwitcherVisibility()
    }

    /** Show the grid matching the current Years/Months/All mode (Library only). */
    private fun applyModeVisibility() {
        val grouped = currentMode != ViewSwitcherBar.Mode.ALL
        b.libraryGrid.visibility = if (grouped) View.GONE else View.VISIBLE
        b.groupedGrid.visibility = if (grouped) View.VISIBLE else View.GONE
    }

    /** The centered Years/Months/All switcher shows only on the Library, with the main bar condensed
     *  and no photo open. */
    private var scrolling = false
    private val hideModes = Runnable {
        scrolling = false
        updateSwitcherVisibility()
    }
    private fun showSwitcher() {
        scrolling = true
        updateSwitcherVisibility()
        b.viewSwitcher.removeCallbacks(hideModes)
        b.viewSwitcher.postDelayed(hideModes, 1800)
    }

    private var loading = true
    private fun updateEmpty() {
        val filtered = !showingAlbums && allPhotos.isNotEmpty() && visiblePhotos.isEmpty()
        val empty = if (showingAlbums) prefs.icloudAlbums.isEmpty() else visiblePhotos.isEmpty()
        b.emptyPanel.visibility = if (empty) View.VISIBLE else View.GONE
        if (showingAlbums && empty) b.albumsGrid.visibility = View.GONE
        if (showingAlbums && !empty) b.albumsGrid.visibility = View.VISIBLE
        if (!empty) return
        val waiting = !showingAlbums && loading && !filtered
        val retry = !showingAlbums && prefs.icloudAlbums.isNotEmpty()
        val color = Theme.label(prefs.lightMode)
        b.emptyIcon.setImageResource(if (showingAlbums) R.drawable.ic_albums else R.drawable.ic_library)
        b.emptyIcon.setColorFilter(color)
        b.emptyTitle.setTextColor(color)
        b.emptyTitle.text = when {
            waiting -> "Loading photos…"
            filtered -> "No matching items"
            showingAlbums -> "Add your first album"
            else -> "No photos yet"
        }
        b.emptyBody.setTextColor(color)
        b.emptyBody.text = when {
            waiting -> ""
            filtered -> "Show all photos and videos to see your library."
            retry -> "Check your connection and the album’s Public Website setting."
            else -> "Add a shared iCloud album to start your slideshow."
        }
        b.emptyAction.visibility = if (waiting) View.GONE else View.VISIBLE
        b.emptyAction.text = if (filtered) "Clear Filter" else if (retry) "Try Again" else "Add Album"
        b.emptyAction.setOnClickListener {
            when {
                filtered -> { mediaFilter = MediaFilter.ALL; b.filterChip.clearColorFilter(); applyFilter() }
                retry -> loadPhotos()
                else -> AddAlbumSheet.show(this, prefs, MenuCard.captureBackdrop(this)) {
                    albumAdapter.notifyDataSetChanged()
                    refreshMeta()
                    loadPhotos()
                    updateEmpty()
                }
            }
        }
    }

    private fun updateSwitcherVisibility() {
        updateEmpty()
        b.viewSwitcher.visibility =
            if (scrolling && !showingAlbums && !b.frameTabs.isExpanded() && b.viewer.visibility != View.VISIBLE)
                View.VISIBLE else View.GONE
    }

    private fun showFilterMenu() {
        val filters = MediaFilter.values()
        MenuCard.show(b.filterChip, filters.map { it.label }, filters.indexOf(mediaFilter), light = prefs.lightMode, backdrop = MenuCard.captureBackdrop(this@GalleryActivity)) { i ->
            mediaFilter = filters[i]
            b.filterChip.setColorFilter(
                if (mediaFilter == MediaFilter.ALL) Theme.icon(prefs.lightMode)
                else android.graphics.Color.parseColor("#0091FF"))
            applyFilter()
        }
    }

    // ---------------- Library (all photos) ----------------

    private var loadedRevision = -1L
    private var libraryJob: kotlinx.coroutines.Job? = null
    private var metaJob: kotlinx.coroutines.Job? = null
    private var metaRevision = -1L

    private fun loadPhotos() {
        loading = true
        libraryJob?.cancel()
        loadedRevision = prefs.sourceVersion
        libraryJob = lifecycleScope.launch {
            val cached = repo.loadCache(library = true)
            if (loadedRevision != prefs.sourceVersion) return@launch
            allPhotos = cached
            applyFilter()
            val fresh = repo.reload(library = true)
            if (loadedRevision != prefs.sourceVersion) return@launch
            loading = false
            if (fresh == cached) updateEmpty() else {
                allPhotos = fresh
                applyFilter()
            }
        }
    }

    private inner class PhotoAdapter : RecyclerView.Adapter<PhotoAdapter.VH>() {
        inner class VH(val v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val dim: View = v.findViewById(R.id.dim)
            val hiddenIcon: ImageView = v.findViewById(R.id.hiddenIcon)
            val videoBadge: ImageView = v.findViewById(R.id.videoBadge)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_photo, parent, false).apply { silenceTapSounds() })
        override fun getItemCount() = visiblePhotos.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val p = visiblePhotos[position]
            bindThumb(h.thumb, p)
            val hidden = prefs.isHidden(p.id)
            h.hiddenIcon.visibility = if (hidden) View.VISIBLE else View.GONE
            h.dim.visibility = if (hidden) View.VISIBLE else View.GONE
            h.videoBadge.visibility = if (p.isVideo) View.VISIBLE else View.GONE
            h.v.setOnClickListener { openViewer(position, h.thumb) }
        }
    }

    private class SpacingDecoration(private val gap: Int) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(o: Rect, view: View, parent: RecyclerView, s: RecyclerView.State) =
            o.set(gap, gap, gap, gap)
    }

    // ---------------- Years / Months grouped views ----------------

    private sealed class GRow {
        class Header(val label: String) : GRow()
        class Pic(val photo: Photo, val colSpan: Int, val rowSpan: Int, val allIndex: Int, val overlay: String? = null) : GRow()
    }

    private val bentoColumns = 4

    private var groupRows: List<GRow> = emptyList()
    private lateinit var groupedAdapter: GroupedAdapter
    private val monthHdrFmt by lazy { java.text.SimpleDateFormat("LLL yyyy", java.util.Locale.getDefault()) }

    private fun setupGrouped() {
        groupedAdapter = GroupedAdapter()
        // True bento mosaic: square base cells, each photo claiming a tile sized by its aspect, a
        // section header spanning the full width (rowSpan 0). Gap is baked into the layout manager.
        b.groupedGrid.layoutManager = bentoLayoutManager()
        b.groupedGrid.adapter = groupedAdapter
        b.groupedGrid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            private var userScroll = false
            override fun onScrollStateChanged(rv: RecyclerView, state: Int) {
                if (state == RecyclerView.SCROLL_STATE_DRAGGING) userScroll = true
                else if (state == RecyclerView.SCROLL_STATE_IDLE) userScroll = false
            }
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (userScroll && (dx != 0 || dy != 0)) {
                    b.frameTabs.collapseIfExpanded()
                    if (!showingAlbums) showSwitcher()
                }
            }
        })
    }

    /** Months use a tight gutter; Years use a larger one between the full-width year heroes. */
    private fun bentoLayoutManager() = BentoLayoutManager(
        bentoColumns,
        if (currentMode == ViewSwitcherBar.Mode.YEARS) dp(16) else dp(8),
        dp(54)
    ) { pos ->
        when (val r = groupRows.getOrNull(pos)) {
            is GRow.Pic -> intArrayOf(r.colSpan, r.rowSpan)
            else -> intArrayOf(bentoColumns, 0)
        }
    }

    private fun setMode(mode: ViewSwitcherBar.Mode) {
        currentMode = mode
        if (showingAlbums) return
        if (mode != ViewSwitcherBar.Mode.ALL) b.groupedGrid.layoutManager = bentoLayoutManager()
        rebuildGroupRows()
        applyModeVisibility()
        if (mode != ViewSwitcherBar.Mode.ALL) b.groupedGrid.scrollToPosition(0)
        updateLibraryHeader()
    }

    private fun rebuildGroupRows() {
        groupRows = when (currentMode) {
            ViewSwitcherBar.Mode.MONTHS -> buildMonthRows()
            ViewSwitcherBar.Mode.YEARS -> buildYearRows()
            else -> emptyList()
        }
        if (::groupedAdapter.isInitialized) groupedAdapter.notifyDataSetChanged()
    }

    /** A tile size (cols × rows) for a photo from its aspect: portrait → tall (1×2), wide → wide
     *  (2×1), near-square → 1×1, with an occasional 2×2 feature for rhythm. */
    private fun tileFor(p: Photo, nth: Int): IntArray {
        val w = p.width.toFloat(); val h = p.height.toFloat()
        val ratio = if (w > 0 && h > 0) w / h else 1f
        return when {
            ratio >= 1.5f -> intArrayOf(2, 1)          // wide landscape
            ratio <= 0.72f -> intArrayOf(1, 2)         // portrait → two rows tall
            nth % 9 == 0 -> intArrayOf(2, 2)           // periodic feature
            else -> intArrayOf(1, 1)
        }
    }

    /** One section per month: a header ("Dec 2026") then the month's photos as a bento mosaic. */
    private fun buildMonthRows(): List<GRow> {
        val rows = ArrayList<GRow>()
        val cal = java.util.Calendar.getInstance()
        var curKey = ""; var curLabel = ""
        val group = ArrayList<Pair<Photo, Int>>()
        fun flush() {
            if (group.isEmpty()) return
            rows.add(GRow.Header(curLabel))
            emitBento(rows, group)
            group.clear()
        }
        visiblePhotos.forEachIndexed { idx, p ->
            val key: String; val label: String
            if (p.dateTaken > 0L) {
                cal.timeInMillis = p.dateTaken
                key = "${cal.get(java.util.Calendar.YEAR)}-${cal.get(java.util.Calendar.MONTH)}"
                label = monthHdrFmt.format(cal.time)
            } else { key = "undated"; label = "Undated" }
            if (key != curKey) { flush(); curKey = key; curLabel = label }
            group.add(p to idx)
        }
        flush()
        return rows
    }

    private fun aspect(p: Photo) = if (p.width > 0 && p.height > 0) p.width.toFloat() / p.height else 1f
    private fun isLandscape(p: Photo) = aspect(p) >= 1.3f
    private fun isPortrait(p: Photo) = aspect(p) <= 0.78f

    /**
     * Emit a month's photos as a stack of full-width (4-column) blocks that each tile their rectangle
     * completely. Because every block fills the whole width and leaves all columns level, stacking
     * them can never leave a gap — and the section always ends on a flush row. Blocks: a periodic 2×2
     * feature + 4 singles, a band of 4 tall portraits, or an aspect-filled single row (2-wide for
     * landscape, 1-wide otherwise) that always sums to exactly 4 columns.
     */
    private fun emitBento(rows: ArrayList<GRow>, items: List<Pair<Photo, Int>>) {
        var i = 0; val n = items.size; var block = 0
        fun pic(j: Int, w: Int, h: Int) = rows.add(GRow.Pic(items[j].first, w, h, items[j].second))
        while (i < n) {
            val rem = n - i
            when {
                // Tall-portrait band: four portraits side by side, each two rows tall.
                rem >= 4 && (0..3).all { isPortrait(items[i + it].first) } -> {
                    repeat(4) { pic(i, 1, 2); i++ }
                }
                // Periodic 2×2 feature, then four singles fill the right half (two rows).
                rem >= 5 && block > 0 && block % 3 == 0 && !isLandscape(items[i].first) -> {
                    pic(i, 2, 2); i++
                    repeat(4) { pic(i, 1, 1); i++ }
                }
                // Default: a single row filling exactly 4 columns, sized by aspect.
                else -> {
                    var cols = 4
                    while (cols > 0 && i < n) {
                        val w = if (cols >= 2 && isLandscape(items[i].first)) 2 else 1
                        pic(i, w, 1); cols -= w; i++
                    }
                }
            }
            block++
        }
    }

    /** One section per year: a header ("2026") then a single large representative photo. */
    private fun buildYearRows(): List<GRow> {
        val rows = ArrayList<GRow>()
        val cal = java.util.Calendar.getInstance()
        var curYear = Int.MIN_VALUE
        visiblePhotos.forEachIndexed { idx, p ->
            if (p.dateTaken <= 0L) return@forEachIndexed
            cal.timeInMillis = p.dateTaken
            val y = cal.get(java.util.Calendar.YEAR)
            if (y != curYear) {
                rows.add(GRow.Pic(p, bentoColumns, 2, idx, y.toString()))   // full-width hero, year overlaid
                curYear = y
            }
        }
        return rows
    }

    private inner class GroupedAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        override fun getItemViewType(position: Int) = if (groupRows[position] is GRow.Header) 0 else 1
        override fun getItemCount() = groupRows.size
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            if (viewType == 0) {
                val tv = TextView(parent.context).apply {
                    typeface = tfDispBold
                    setTextColor(Theme.label(prefs.lightMode))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                    includeFontPadding = false
                    setPadding(dp(4), dp(18), dp(4), dp(10))
                    layoutParams = RecyclerView.LayoutParams(MATCH, WRAP)
                }
                return object : RecyclerView.ViewHolder(tv) {}
            }
            val v = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_grouped_photo, parent, false).apply { silenceTapSounds() }
            return object : RecyclerView.ViewHolder(v) {}
        }
        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            when (val r = groupRows[position]) {
                is GRow.Header -> (h.itemView as TextView).text = r.label
                is GRow.Pic -> {
                    // Tile size is set by BentoLayoutManager; just bind content.
                    bindThumb(h.itemView.findViewById(R.id.thumb), r.photo)
                    val dl = h.itemView.findViewById<TextView>(R.id.dateLabel)
                    if (r.overlay != null) {
                        dl.visibility = View.VISIBLE
                        dl.text = r.overlay
                        dl.typeface = tfDispBold
                        dl.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (currentMode == ViewSwitcherBar.Mode.YEARS) 30f else 15f)
                    } else dl.visibility = View.GONE
                    val hidden = prefs.isHidden(r.photo.id)
                    h.itemView.findViewById<View>(R.id.hiddenIcon).visibility = if (hidden) View.VISIBLE else View.GONE
                    h.itemView.findViewById<View>(R.id.dim).visibility = if (hidden) View.VISIBLE else View.GONE
                    h.itemView.findViewById<View>(R.id.videoBadge).visibility = if (r.photo.isVideo) View.VISIBLE else View.GONE
                    h.itemView.setOnClickListener {
                        if (currentMode == ViewSwitcherBar.Mode.YEARS) {
                            // Drill into the full All view at this year (zoom comes in Phase 3).
                            b.viewSwitcher.select(ViewSwitcherBar.Mode.ALL, true)
                            b.libraryGrid.post {
                                (b.libraryGrid.layoutManager as? GridLayoutManager)
                                    ?.scrollToPositionWithOffset(r.allIndex, 0)
                            }
                        } else openViewer(r.allIndex, h.itemView.findViewById(R.id.thumb))
                    }
                }
            }
        }
    }

    // ---------------- Shared Albums ----------------

    private fun refreshMeta() {
        if (metaJob?.isActive == true && metaRevision == prefs.sourceVersion) return
        metaJob?.cancel()
        metaRevision = prefs.sourceVersion
        metaJob = lifecycleScope.launch {
            val links = prefs.icloudAlbums
            val have = prefs.cachedAlbumMeta().associateBy { it.token }.toMutableMap()
            for (link in links) {
                val tok = ICloudSharedAlbum.extractToken(link) ?: continue
                val existing = have[tok]
                if (existing?.coverPath != null && File(existing.coverPath).exists()) continue
                val m = withContext(Dispatchers.IO) { ICloudSharedAlbum.fetchMeta(link, coverDir()) }
                    ?: existing ?: AlbumMeta(tok, "Shared Album", "", null)
                if (metaRevision != prefs.sourceVersion) return@launch
                have[tok] = m
                prefs.cacheAlbumMeta(links.mapNotNull { l -> ICloudSharedAlbum.extractToken(l)?.let { have[it] } })
                albumAdapter.notifyDataSetChanged()
            }
        }
    }

    private inner class AlbumAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
        private val TYPE_ALBUM = 0
        private val TYPE_ADD = 1
        private fun links() = prefs.icloudAlbums
        override fun getItemCount() = links().size + 1
        override fun getItemViewType(position: Int) = if (position < links().size) TYPE_ALBUM else TYPE_ADD

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val cover = SquareFrameLayout(parent.context).apply {
                layoutParams = RecyclerView.LayoutParams(RecyclerView.LayoutParams.MATCH_PARENT, RecyclerView.LayoutParams.WRAP_CONTENT)
                background = GradientDrawable().apply { setColor(Theme.card(prefs.lightMode)); cornerRadius = dp(20).toFloat() }
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) = o.setRoundRect(0, 0, v.width, v.height, dp(20).toFloat())
                }
                silenceTapSounds()
            }
            cover.addView(ImageView(parent.context).apply {       // 0 image
                scaleType = ImageView.ScaleType.CENTER_CROP
            }, FrameLayout.LayoutParams(MATCH, MATCH))
            cover.addView(View(parent.context).apply {            // 1 scrim
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0x00000000, 0xC2000000.toInt()))
            }, FrameLayout.LayoutParams(MATCH, dp(90), Gravity.BOTTOM))
            cover.addView(TextView(parent.context).apply {        // 2 badge
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); typeface = tfSemi
                background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0x99000000.toInt()); setStroke(dp(1), 0x66FFFFFF) }
            }, FrameLayout.LayoutParams(dp(30), dp(30), Gravity.TOP or Gravity.END).apply { setMargins(0, dp(10), dp(10), 0) })
            cover.addView(ImageView(parent.context).apply {       // 3 plus
                setImageResource(R.drawable.ic_add)
            }, FrameLayout.LayoutParams(dp(46), dp(46), Gravity.CENTER))
            cover.addView(TextView(parent.context).apply {        // 4 name
                setTextColor(Color.WHITE); typeface = tfDispSemi
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f); maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
                setShadowLayer(6f, 0f, 1f, 0x99000000.toInt())
            }, FrameLayout.LayoutParams(dp(180), WRAP, Gravity.BOTTOM or Gravity.START).apply { setMargins(dp(12), 0, dp(10), dp(12)) })
            return object : RecyclerView.ViewHolder(cover) {}
        }

        override fun onBindViewHolder(h: RecyclerView.ViewHolder, position: Int) {
            val cover = h.itemView as FrameLayout
            val img = cover.getChildAt(0) as ImageView
            val scrim = cover.getChildAt(1)
            val badge = cover.getChildAt(2) as TextView
            val plus = cover.getChildAt(3) as ImageView
            val name = cover.getChildAt(4) as TextView
            if (getItemViewType(position) == TYPE_ADD) {
                img.setImageDrawable(null); scrim.visibility = View.GONE
                badge.visibility = View.GONE; plus.visibility = View.VISIBLE
                name.text = "Add Album"; name.gravity = Gravity.CENTER
                (name.layoutParams as FrameLayout.LayoutParams).gravity = Gravity.CENTER
                // Separate the + and the label: lift the icon, drop the label (was ~3px apart).
                plus.translationY = -dp(24).toFloat()
                name.translationY = dp(32).toFloat()
                h.itemView.setOnClickListener { AddAlbumSheet.show(this@GalleryActivity, prefs, null) { refreshMeta(); loadPhotos() } }
                h.itemView.setOnLongClickListener(null)
                return
            }
            val link = links()[position]
            val tok = ICloudSharedAlbum.extractToken(link) ?: link
            val meta = prefs.cachedAlbumMeta().firstOrNull { it.token == tok }
            scrim.visibility = View.VISIBLE; plus.visibility = View.GONE
            name.gravity = Gravity.START; name.translationY = 0f
            (name.layoutParams as FrameLayout.LayoutParams).gravity = Gravity.BOTTOM or Gravity.START
            name.text = meta?.name ?: "Loading\u2026"
            // Load the cached cover via Coil with a stable key so it's memory-cached and doesn't
            // blank-then-redecode on every rebind (the "Shared Albums reload" flicker).
            val coverFile = meta?.coverPath?.let { File(it) }?.takeIf { it.exists() }
            if (coverFile != null) img.load(coverFile) { memoryCacheKey("cover:$tok"); diskCacheKey("cover:$tok"); crossfade(false) }
            else img.setImageDrawable(null)
            if (!meta?.initials.isNullOrBlank()) { badge.visibility = View.VISIBLE; badge.text = meta?.initials }
            else badge.visibility = View.GONE
            h.itemView.setOnClickListener {
                val loc = IntArray(2); img.getLocationOnScreen(loc)
                startActivity(Intent(this@GalleryActivity, AlbumDetailActivity::class.java).apply {
                    putExtra(AlbumDetailActivity.EXTRA_LINK, link)
                    putExtra(AlbumDetailActivity.EXTRA_NAME, meta?.name)
                    // Zoom the album open from its cover (Apple-style): pass the cover's screen rect + file.
                    putExtra(AlbumDetailActivity.EXTRA_ZOOM_RECT, intArrayOf(loc[0], loc[1], loc[0] + img.width, loc[1] + img.height))
                    coverFile?.let { putExtra(AlbumDetailActivity.EXTRA_COVER, it.absolutePath) }
                })
                @Suppress("DEPRECATION") overridePendingTransition(0, 0)
            }
            h.itemView.setOnLongClickListener { confirmRemove(link, meta?.name ?: "this album"); true }
        }
    }

    private fun confirmRemove(link: String, title: String) {
        IosAlert.confirm(this, "Remove $title?",
            "Its photos will stop showing on the frame. You can add it back any time.", "Remove") {
            val tok = ICloudSharedAlbum.extractToken(link)
            prefs.icloudAlbums = prefs.icloudAlbums.filter { ICloudSharedAlbum.extractToken(it) != tok }
            albumAdapter.notifyDataSetChanged(); loadPhotos()
        }
    }

    // ---------------- Full-screen viewer ----------------

    private lateinit var viewerAdapter: ViewerAdapter

    // ---- AirPlay: browse-and-cast from the viewer (the TV follows what you're viewing; no cover) ----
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

    /** Attach the player to [position]'s page. Right after a swipe the ViewHolder may not be bound yet,
     *  so retry on the next frames until it is — otherwise the clip never plays and a cast shows the
     *  stale poster. Stops retrying once the user swipes away. */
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
        // Letterbox bars match the photo pages' background (white at rest in light mode; black while
        // zoomed or in immersive mode).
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
        // Dark-always chrome via the shared system: back circle (Glass.glassCircle) + the GlassToolbar
        // capsule (viewerActions, auto-glass).
        Glass.glassCircle(b.viewerBack, false)
        b.viewerScrim.visibility = View.VISIBLE
        b.viewerBack.setOnClickListener { closeViewer() }
        b.viewerHide.setOnClickListener {
            val p = visiblePhotos.getOrNull(b.pager.currentItem) ?: return@setOnClickListener
            prefs.setHidden(p.id, !prefs.isHidden(p.id))
            updateViewerHideLabel()
            photoAdapter.notifyItemChanged(b.pager.currentItem)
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

    // ---------------- Zoom transition (thumbnail ⇄ full-screen, Apple-style) ----------------

    private var zoomDrawable: android.graphics.drawable.Drawable? = null
    private val zoomEase = android.view.animation.PathInterpolator(0.22f, 1f, 0.36f, 1f)

    /** A view's bounds in b.root's coordinate space (so a hero added to b.root lines up with it). */
    private fun rectInRoot(v: View): Rect {
        val vl = IntArray(2); v.getLocationOnScreen(vl)
        val rl = IntArray(2); b.root.getLocationOnScreen(rl)
        val l = vl[0] - rl[0]; val t = vl[1] - rl[1]
        return Rect(l, t, l + v.width, t + v.height)
    }

    /** The thumbnail currently on screen for [allIndex], in the active grid, or null if not visible. */
    private fun findThumbRect(allIndex: Int): Rect? {
        val rv: RecyclerView; val pos: Int
        if (currentMode == ViewSwitcherBar.Mode.ALL) { rv = b.libraryGrid; pos = allIndex }
        else {
            rv = b.groupedGrid
            pos = groupRows.indexOfFirst { it is GRow.Pic && it.allIndex == allIndex }
            if (pos < 0) return null
        }
        val vh = rv.findViewHolderForAdapterPosition(pos) ?: return null
        val thumb = vh.itemView.findViewById<View>(R.id.thumb) ?: return null
        if (!thumb.isShown) return null
        return rectInRoot(thumb)
    }

    /** The rect the full photo actually occupies on screen (FIT_CENTER, letter/pillar-boxed by its
     *  aspect) — the zoom endpoint, so the hero lands exactly where the viewer shows the photo (no pop). */
    private fun photoFitRect(index: Int): Rect {
        // The photo rests in the band between the top toolbar and the bottom filmstrip (matches
        // ZoomableImageView's inset fit), so the open/close zoom hero lands exactly on it.
        val W = b.root.width; val H = b.root.height
        val top = dp(72); val avail = (H - top - dp(96)).coerceAtLeast(1)
        val p = visiblePhotos.getOrNull(index)
        val pw = p?.width ?: 0; val ph = p?.height ?: 0
        if (pw <= 0 || ph <= 0) return Rect(0, top, W, top + avail)
        val ar = pw.toFloat() / ph; val sar = W.toFloat() / avail
        return if (sar > ar) { val w = (avail * ar).toInt(); val l = (W - w) / 2; Rect(l, top, l + w, top + avail) }
        else { val h = (W / ar).toInt(); val t = top + (avail - h) / 2; Rect(0, t, W, t + h) }
    }

    private fun currentViewerImage(): android.graphics.drawable.Drawable? {
        val rv = b.pager.getChildAt(0) as? RecyclerView ?: return null
        val vh = rv.findViewHolderForAdapterPosition(b.pager.currentItem) as? ViewerAdapter.VH ?: return null
        return vh.img.drawable
    }


    /** Apple-style mask-reveal zoom between a square grid [thumb] and the photo's [fit] rect (both in
     *  root coords). A clipping container is the animating MASK (square → photo-aspect); the photo
     *  inside is shown at its true proportions the whole time (FIT_XY into an aspect-correct view) and
     *  only uniformly scaled, so it never distorts. [opening] true grows thumb→fit, false shrinks
     *  fit→thumb. The container returns to [onEnd] so the caller can remove it. */
    private var clipZoomAnim: ValueAnimator? = null
    private var clipZoomHero: View? = null

    /** Tear down any in-flight open/close zoom (cancel its animator without firing onEnd, drop its
     *  hero) so an immediate opposite transition can't leave a leftover hero or the viewer stuck. */
    private fun cancelClipZoom() {
        clipZoomAnim?.let { it.removeAllListeners(); it.cancel() }; clipZoomAnim = null
        clipZoomHero?.let { b.root.removeView(it) }; clipZoomHero = null
    }

    private fun runClipZoom(dr: android.graphics.drawable.Drawable, thumb: Rect, fit: Rect, opening: Boolean, onEnd: (View) -> Unit) {
        cancelClipZoom()
        val hero = FrameLayout(this).apply { clipChildren = true }
        val img = ImageView(this).apply {
            // CENTER_CROP (not FIT_XY) so the image is never stretched to the rect's aspect; and use the
            // BITMAP, never the live Drawable instance — sharing it rewrites the grid thumb's / viewer's
            // drawable bounds, which broke the MATRIX-scaled viewer (2× on reopen) and the zoom-out.
            scaleType = ImageView.ScaleType.CENTER_CROP
            val bmp = (dr as? android.graphics.drawable.BitmapDrawable)?.bitmap
            if (bmp != null) setImageBitmap(bmp) else setImageDrawable(dr.constantState?.newDrawable()?.mutate() ?: dr)
        }
        // The photo view is always full (fit) size and centred; the hero's smaller bounds mask it to a
        // centred square at the start — exactly the grid thumbnail's centre-crop.
        hero.addView(img, FrameLayout.LayoutParams(fit.width(), fit.height(), Gravity.CENTER))
        b.root.addView(hero, FrameLayout.LayoutParams(fit.width(), fit.height()))
        clipZoomHero = hero
        val lp = hero.layoutParams as FrameLayout.LayoutParams
        // At the thumb end the photo's shorter side must span the square window → centre-crop match.
        val imgScaleThumb = thumb.width().toFloat() / minOf(fit.width(), fit.height()).coerceAtLeast(1)
        fun frame(p: Float) {  // p: 0 = thumb, 1 = fit
            lp.width = lerpI(thumb.width(), fit.width(), p)
            lp.height = lerpI(thumb.height(), fit.height(), p)
            lp.leftMargin = lerpI(thumb.left, fit.left, p)
            lp.topMargin = lerpI(thumb.top, fit.top, p)
            hero.layoutParams = lp
            val s = imgScaleThumb + (1f - imgScaleThumb) * p
            img.scaleX = s; img.scaleY = s
        }
        val start = if (opening) 0f else 1f; val end = if (opening) 1f else 0f
        frame(start)
        clipZoomAnim = ValueAnimator.ofFloat(start, end).apply {
            duration = 300; interpolator = zoomEase
            addUpdateListener { frame(it.animatedValue as Float) }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(a: Animator) {
                    if (clipZoomHero === hero) clipZoomHero = null   // onEnd owns the hero from here
                    clipZoomAnim = null
                    onEnd(hero)
                }
            })
            start()
        }
    }

    private fun lerpI(a: Int, b: Int, p: Float) = (a + (b - a) * p).toInt()

    private fun openViewer(index: Int, source: ImageView? = null) {
        b.viewer.visibility = View.VISIBLE
        // Grid chrome that floats above the page (the filter chip is elevation-lifted, so a plain
        // z-order overlay doesn't cover it). Hide it while the full-screen viewer owns the screen.
        b.filterChip.visibility = View.GONE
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
        updateSwitcherVisibility()
        // setCurrentItem to the already-current page won't fire onPageSelected, so kick off video here.
        b.pager.post { syncVideoForPage(index) }
        val dr = source?.drawable
        val from = source?.let { rectInRoot(it) }
        zoomDrawable = dr
        if (dr != null && from != null && b.root.width > 0) {
            // Grid lifts off into full-screen: hide the real viewer, grow a hero from the thumbnail,
            // then crossfade the viewer in over the hero at the end.
            b.viewer.alpha = 0f
            runClipZoom(dr, from, photoFitRect(index), opening = true) { hero ->
                b.viewer.animate().alpha(1f).setDuration(120).withEndAction { b.root.removeView(hero) }.start()
            }
        } else {
            b.viewer.alpha = 1f
        }
    }

    private fun closeViewer() {
        hideInfoCard()
        bgAnim?.cancel(); viewerZoomed = false; viewerImmersive = false
        detachVideo()
        viewerCast.teardown()   // leaving the browse context ends the cast
        // Launched straight into the viewer from a Frame double-tap: closing returns to the slideshow
        // (the quick "see it → hide it → back to the frame" loop), rather than revealing the Library.
        if (directToViewer) { finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0); return }
        val cur = b.pager.currentItem
        val dr = currentViewerImage() ?: zoomDrawable
        val target = findThumbRect(cur)
        if (dr != null && target != null && b.root.width > 0) {
            runClipZoom(dr, target, photoFitRect(cur), opening = false) { hero ->
                b.viewer.visibility = View.GONE
                b.viewer.alpha = 1f
                b.root.removeView(hero)
                restoreGridChrome()
                updateSwitcherVisibility()
            }
            b.viewer.alpha = 0f   // hero (added above) now covers the frame; hide the real viewer under it
        } else {
            b.viewer.visibility = View.GONE; b.viewer.alpha = 1f; restoreGridChrome(); updateSwitcherVisibility()
        }
    }

    /** Restore the grid-level chrome hidden by openViewer (filter is Library-only). */
    private fun restoreGridChrome() {
        b.filterChip.visibility = if (showingAlbums) View.GONE else View.VISIBLE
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
            val tf = ThumbStore.file(this@GalleryActivity, p.id)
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

    /** Either pinch-zoom or the immersive tap drops the viewer to a black, chrome-dark state. */
    private fun viewerDark() = viewerZoomed || viewerImmersive

    /** Chrome follows the theme at rest, but turns dark once the viewer is zoomed or immersive. */
    private fun viewerChromeLight() = prefs.lightMode && !viewerDark()
    private fun viewerRestBg() = if (prefs.lightMode) Color.WHITE else Color.BLACK
    private fun viewerBgTarget() = if (viewerDark()) Color.BLACK else viewerRestBg()

    /** Apply the glass/tint/text colours for the current theme+zoom state (no show/hide here). */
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

    /** Fade the whole chrome (top bar + scrim + filmstrip + video pill) in or out together. The
     *  filmstrip and the top scrim never show while zoomed; the scrim is dropped in light mode. */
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

    /** Small square thumbnail for the filmstrip (local thumb if present, else the remote derivative). */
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

    private fun goImmersive() {
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
    }

    companion object {
        const val EXTRA_ALBUMS = "albums"
        /** Launch the Library and open this photo id full-screen (e.g. double-tapping a Frame slide). */
        const val EXTRA_OPEN_PHOTO_ID = "open_photo_id"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
