package com.adam.photoframe

import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager2.widget.ViewPager2
import coil.load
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
class GalleryActivity : AppCompatActivity() {

    private lateinit var b: ActivityGalleryBinding
    private lateinit var prefs: Prefs

    private val repo by lazy { PhotoRepository(this) }
    private var allPhotos: List<Photo> = emptyList()
    private var visiblePhotos: List<Photo> = emptyList()   // allPhotos after the photos/videos filter
    private var mediaFilter = MediaFilter.ALL
    private lateinit var photoAdapter: PhotoAdapter
    private lateinit var albumAdapter: AlbumAdapter
    private var showingAlbums = false

    private fun applyFilter() {
        visiblePhotos = when (mediaFilter) {
            MediaFilter.ALL -> allPhotos
            MediaFilter.PHOTOS -> allPhotos.filter { !it.isVideo }
            MediaFilter.VIDEOS -> allPhotos.filter { it.isVideo }
        }
        photoAdapter.notifyDataSetChanged()
        viewerAdapter.notifyDataSetChanged()
    }

    private val tfSemi by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold) }
    private val tfDispSemi by lazy { androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_display_semibold) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun coverDir() = File(cacheDir, "albumcovers")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        @Suppress("DEPRECATION") overridePendingTransition(0, 0)   // no animation switching screens
        b = ActivityGalleryBinding.inflate(layoutInflater)
        setContentView(b.root)
        prefs = Prefs(this)
        goImmersive()
        Brightness.apply(this, prefs)
        b.root.silenceTapSounds()

        photoAdapter = PhotoAdapter()
        b.libraryGrid.layoutManager = GridLayoutManager(this, 5)
        b.libraryGrid.addItemDecoration(SpacingDecoration(dp(3)))
        b.libraryGrid.adapter = photoAdapter

        albumAdapter = AlbumAdapter()
        b.albumsGrid.layoutManager = GridLayoutManager(this, 3)
        b.albumsGrid.addItemDecoration(SpacingDecoration(dp(10)))
        b.albumsGrid.adapter = albumAdapter

        setupViewer()
        b.filterChip.setOnClickListener { showFilterMenu() }
        selectTab(intent.getBooleanExtra(EXTRA_ALBUMS, false))
        // Shared condensed→fan-out tab bar: Frame returns to the slideshow; Library/Albums switch here.
        b.frameTabs.bind(if (showingAlbums) FrameTabsView.Tab.ALBUMS else FrameTabsView.Tab.LIBRARY) { tab ->
            when (tab) {
                FrameTabsView.Tab.FRAME -> { finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
                // In-place grid switch: the host collapses the bar itself.
                FrameTabsView.Tab.LIBRARY -> { selectTab(false); b.frameTabs.setFocus(FrameTabsView.Tab.LIBRARY); b.frameTabs.collapse() }
                FrameTabsView.Tab.ALBUMS -> { selectTab(true); b.frameTabs.setFocus(FrameTabsView.Tab.ALBUMS); b.frameTabs.collapse() }
            }
        }
        // Arrive with the bar already fanned out (continuing the open bar from the Frame screen),
        // then collapse the whole bar to the focused tab.
        b.frameTabs.openExpandedThenCollapse()
        loadPhotos()
        refreshMeta()
    }

    private val idle by lazy { IdleReturn(this) }
    override fun onUserInteraction() { super.onUserInteraction(); idle.reset() }

    override fun onResume() {
        super.onResume()
        albumAdapter.notifyDataSetChanged()
        refreshMeta()
        idle.reset()
    }

    override fun onPause() {
        super.onPause()
        idle.cancel()
    }

    override fun onBackPressed() {
        if (b.viewer.visibility == View.VISIBLE) closeViewer()
        else { @Suppress("DEPRECATION") super.onBackPressed(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
    }

    private fun selectTab(albums: Boolean) {
        showingAlbums = albums
        b.galleryTitle.text = if (albums) "Shared Albums" else "Library"
        b.libraryGrid.visibility = if (albums) View.GONE else View.VISIBLE
        b.albumsGrid.visibility = if (albums) View.VISIBLE else View.GONE
        b.filterChip.visibility = if (albums) View.GONE else View.VISIBLE   // filter is Library-only
    }

    private fun showFilterMenu() {
        val filters = MediaFilter.values()
        MenuCard.show(b.filterChip, filters.map { it.label }, filters.indexOf(mediaFilter)) { i ->
            mediaFilter = filters[i]
            b.filterChip.setColorFilter(
                if (mediaFilter == MediaFilter.ALL) android.graphics.Color.WHITE
                else android.graphics.Color.parseColor("#0A84FF"))
            applyFilter()
        }
    }

    // ---------------- Library (all photos) ----------------

    private fun loadPhotos() {
        // Cache-first. The always-on slideshow keeps a persisted playlist fresh (every ~15 min), so
        // the Library opens INSTANTLY from that cache instead of re-fetching every shared album over
        // the network on each open — the old path took ~a minute and usually lost the race with the
        // idle-return, leaving the grid empty. Only cold-fetch when there's no cache yet.
        val cached = repo.loadCache()
        if (cached.isNotEmpty()) { allPhotos = cached; applyFilter(); return }
        lifecycleScope.launch {
            val list = withContext(Dispatchers.IO) { repo.reload() }
            allPhotos = list
            applyFilter()
        }
    }

    private inner class PhotoAdapter : RecyclerView.Adapter<PhotoAdapter.VH>() {
        inner class VH(val v: View) : RecyclerView.ViewHolder(v) {
            val thumb: ImageView = v.findViewById(R.id.thumb)
            val dim: View = v.findViewById(R.id.dim)
            val hiddenIcon: ImageView = v.findViewById(R.id.hiddenIcon)
        }
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            VH(LayoutInflater.from(parent.context).inflate(R.layout.item_photo, parent, false).apply { silenceTapSounds() })
        override fun getItemCount() = visiblePhotos.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val p = visiblePhotos[position]
            // Grid cells use the medium/thumb derivative (fallbackUri), not the full-res original —
            // downloading full-res for every one of hundreds of cells would churn memory on the frame.
            // Cache by the STABLE photo id, not the URL: CloudKit derivative URLs carry a token that
            // changes on every fetch, so a URL-keyed cache missed every open and re-downloaded all of
            // them (why some cells stayed blank). Keyed by id, a loaded thumbnail persists — only
            // genuinely new photos' cells are blank until they load.
            h.thumb.load(p.fallbackUri ?: p.uri) {
                crossfade(true)
                memoryCacheKey(p.id); diskCacheKey(p.id)
            }
            val hidden = prefs.isHidden(p.id)
            h.hiddenIcon.visibility = if (hidden) View.VISIBLE else View.GONE
            h.dim.visibility = if (hidden) View.VISIBLE else View.GONE
            h.v.setOnClickListener { openViewer(position) }
        }
    }

    private class SpacingDecoration(private val gap: Int) : RecyclerView.ItemDecoration() {
        override fun getItemOffsets(o: Rect, view: View, parent: RecyclerView, s: RecyclerView.State) =
            o.set(gap, gap, gap, gap)
    }

    // ---------------- Shared Albums ----------------

    private fun refreshMeta() {
        lifecycleScope.launch {
            val links = prefs.icloudAlbums
            val have = prefs.cachedAlbumMeta().associateBy { it.token }.toMutableMap()
            for (link in links) {
                val tok = ICloudSharedAlbum.extractToken(link) ?: continue
                val existing = have[tok]
                if (existing?.coverPath != null && File(existing.coverPath).exists()) continue
                val m = withContext(Dispatchers.IO) { ICloudSharedAlbum.fetchMeta(link, coverDir()) }
                    ?: existing ?: AlbumMeta(tok, "Shared Album", "", null)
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
                background = GradientDrawable().apply { setColor(0xFF1C1C1E.toInt()); cornerRadius = dp(20).toFloat() }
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
                name.translationY = dp(40).toFloat()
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
                startActivity(Intent(this@GalleryActivity, AlbumDetailActivity::class.java).apply {
                    putExtra(AlbumDetailActivity.EXTRA_LINK, link)
                    putExtra(AlbumDetailActivity.EXTRA_NAME, meta?.name)
                })
                @Suppress("DEPRECATION") overridePendingTransition(0, 0)
            }
            h.itemView.setOnLongClickListener { confirmRemove(link, meta?.name ?: "this album"); true }
        }
    }

    private fun confirmRemove(link: String, title: String) {
        AlertDialog.Builder(this)
            .setTitle("Remove $title?")
            .setMessage("Its photos will stop showing on the frame. You can add it back any time.")
            .setPositiveButton("Remove") { _, _ ->
                val tok = ICloudSharedAlbum.extractToken(link)
                prefs.icloudAlbums = prefs.icloudAlbums.filter { ICloudSharedAlbum.extractToken(it) != tok }
                albumAdapter.notifyDataSetChanged(); loadPhotos()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------- Full-screen viewer ----------------

    private lateinit var viewerAdapter: ViewerAdapter

    private fun setupViewer() {
        viewerAdapter = ViewerAdapter()
        b.pager.adapter = viewerAdapter
        b.viewerBack.setOnClickListener { closeViewer() }
        b.viewerHide.setOnClickListener {
            val p = visiblePhotos.getOrNull(b.pager.currentItem) ?: return@setOnClickListener
            prefs.setHidden(p.id, !prefs.isHidden(p.id))
            updateViewerHideLabel()
            photoAdapter.notifyItemChanged(b.pager.currentItem)
        }
        b.pager.registerOnPageChangeCallback(object : ViewPager2.OnPageChangeCallback() {
            override fun onPageSelected(position: Int) { updateViewerChrome() }
        })
    }

    private fun openViewer(index: Int) {
        b.viewer.visibility = View.VISIBLE
        b.pager.setCurrentItem(index, false)
        updateViewerChrome()
    }

    private fun closeViewer() { b.viewer.visibility = View.GONE }

    private fun updateViewerChrome() {
        b.viewerCount.text = "${b.pager.currentItem + 1} of ${visiblePhotos.size}"
        updateViewerHideLabel()
        showReactions(b.viewerReactions, visiblePhotos.getOrNull(b.pager.currentItem)?.reactions)
    }

    private fun updateViewerHideLabel() {
        val p = visiblePhotos.getOrNull(b.pager.currentItem) ?: return
        b.viewerHide.text = if (prefs.isHidden(p.id)) "Show" else "Hide"
    }

    private inner class ViewerAdapter : RecyclerView.Adapter<ViewerAdapter.VH>() {
        inner class VH(val img: ImageView) : RecyclerView.ViewHolder(img)
        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val img = ImageView(parent.context).apply {
                layoutParams = ViewGroup.LayoutParams(MATCH, MATCH)
                scaleType = ImageView.ScaleType.FIT_CENTER
                setOnClickListener { toggleViewerBars() }
            }
            return VH(img)
        }
        override fun getItemCount() = visiblePhotos.size
        override fun onBindViewHolder(h: VH, position: Int) {
            val p = visiblePhotos[position]
            h.img.load(p.uri) { crossfade(true); memoryCacheKey("${p.id}:full"); diskCacheKey("${p.id}:full") }
        }
    }

    private fun toggleViewerBars() {
        val show = b.viewerBar.visibility != View.VISIBLE
        val a = if (show) 1f else 0f
        if (show) { b.viewerBar.visibility = View.VISIBLE; b.viewerScrim.visibility = View.VISIBLE }
        b.viewerBar.animate().alpha(a).setDuration(180).withEndAction {
            if (!show) { b.viewerBar.visibility = View.INVISIBLE; b.viewerScrim.visibility = View.INVISIBLE }
        }.start()
        b.viewerScrim.animate().alpha(a).setDuration(180).start()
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
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
