package com.adam.photoframe

import android.graphics.Rect
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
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

    private val selected = linkedSetOf<Int>()
    private var selectMode = false

    private lateinit var gridAdapter: GridAdapter

    private fun applyFilter() {
        visiblePhotos = when (mediaFilter) {
            MediaFilter.ALL -> photos
            MediaFilter.PHOTOS -> photos.filter { !it.isVideo }
            MediaFilter.VIDEOS -> photos.filter { it.isVideo }
        }
        gridAdapter.notifyDataSetChanged()
        viewerAdapter.notifyDataSetChanged()
    }

    private fun showFilterMenu() {
        val filters = MediaFilter.values()
        MenuCard.show(b.filterChip, filters.map { it.label }, filters.indexOf(mediaFilter)) { i ->
            mediaFilter = filters[i]
            b.filterChip.setColorFilter(
                if (mediaFilter == MediaFilter.ALL) android.graphics.Color.WHITE
                else android.graphics.Color.parseColor("#0A84FF"))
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
                    (result.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap?.let { bmp ->
                        ThumbStore.write(applicationContext, p.id, bmp)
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

        link = intent.getStringExtra(EXTRA_LINK) ?: ""
        b.albumTitle.text = intent.getStringExtra(EXTRA_NAME) ?: "Album"
        // Bold display face set programmatically — XML fontFamily doesn't reliably render the .otf bold.
        b.albumTitle.typeface = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_display_bold)
        b.albumCount.typeface = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold)

        b.root.silenceTapSounds()
        b.back.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        b.moreBtn.setOnClickListener { showMore() }
        b.filterChip.setOnClickListener { showFilterMenu() }
        b.selectBtn.setOnClickListener { toggleSelectMode() }
        b.hideSelected.setOnClickListener { applyHidden(true) }
        b.showSelected.setOnClickListener { applyHidden(false) }

        gridAdapter = GridAdapter()
        b.grid.layoutManager = GridLayoutManager(this, 3)
        b.grid.addItemDecoration(SpacingDecoration(dp(3)))
        b.grid.adapter = gridAdapter

        setupViewer()
        loadPhotos()
    }

    private val idle by lazy { IdleReturn(this) }
    override fun onUserInteraction() { super.onUserInteraction(); idle.reset() }
    override fun onResume() { super.onResume(); idle.reset() }
    override fun onPause() { super.onPause(); idle.cancel() }

    override fun onBackPressed() {
        when {
            b.viewer.visibility == View.VISIBLE -> closeViewer()
            selectMode -> toggleSelectMode()
            else -> { @Suppress("DEPRECATION") super.onBackPressed(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }
        }
    }

    private fun loadPhotos() {
        b.albumCount.text = "Loading\u2026"
        lifecycleScope.launch {
            val (list, cm) = withContext(Dispatchers.IO) { ICloudSharedAlbum.fetchAlbum(link) }
            photos = list
            comments = cm
            applyFilter()
            if (list.isEmpty()) {
                // Distinguish a revoked/changed link from a transient outage so the screen isn't a mystery blank.
                b.albumCount.text = when (withContext(Dispatchers.IO) { ICloudSharedAlbum.resolveStatus(link) }) {
                    AlbumStatus.UNAVAILABLE -> "Album unavailable \u2014 the link was turned off or changed"
                    AlbumStatus.LOGIN_REQUIRED -> "This album isn\u2019t shared publicly"
                    AlbumStatus.NETWORK_ERROR -> "Couldn\u2019t load \u2014 check the connection"
                    AlbumStatus.OK -> "No photos yet"
                }
            } else {
                b.albumCount.text = if (list.size == 1) "1 Item" else "${list.size} Items"
            }
        }
    }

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
            val isSel = selected.contains(position)
            h.hiddenIcon.visibility = if (hidden && !selectMode) View.VISIBLE else View.GONE
            h.check.visibility = if (selectMode) View.VISIBLE else View.GONE
            h.check.setImageResource(if (isSel) R.drawable.ic_check_circle else R.drawable.ic_circle_empty)
            h.dim.visibility = if ((hidden && !selectMode) || (selectMode && isSel)) View.VISIBLE else View.GONE
            h.v.setOnClickListener {
                if (selectMode) toggleSel(position) else openViewer(position)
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

    private fun enterSelectMode() {
        selectMode = true
        selected.clear()
        b.selectBtn.text = "Done"
        b.selBar.visibility = View.VISIBLE
        gridAdapter.notifyDataSetChanged()
    }

    private fun exitSelectMode() {
        selectMode = false
        selected.clear()
        b.selectBtn.text = "Select"
        b.selBar.visibility = View.GONE
        gridAdapter.notifyDataSetChanged()
    }

    private fun toggleSel(pos: Int) {
        if (!selected.add(pos)) selected.remove(pos)
        gridAdapter.notifyItemChanged(pos)
    }

    private fun applyHidden(hidden: Boolean) {
        if (selected.isEmpty()) { exitSelectMode(); return }
        selected.forEach { i -> visiblePhotos.getOrNull(i)?.let { prefs.setHidden(it.id, hidden) } }
        exitSelectMode()
    }

    // ---------------- Full-screen viewer ----------------

    private lateinit var viewerAdapter: ViewerAdapter

    private fun setupViewer() {
        viewerAdapter = ViewerAdapter()
        b.pager.adapter = viewerAdapter
        b.viewerBack.setOnClickListener { closeViewer() }
        b.viewerHide.setOnClickListener {
            val p = visiblePhotos.getOrNull(b.pager.currentItem) ?: return@setOnClickListener
            val nowHidden = !prefs.isHidden(p.id)
            prefs.setHidden(p.id, nowHidden)
            updateViewerHideLabel()
            gridAdapter.notifyItemChanged(b.pager.currentItem)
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
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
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

    // ---------------- More menu ----------------

    private fun showMore() {
        val items = ArrayList<String>()
        if (comments.isNotEmpty()) items.add("View Comments (${comments.size})")
        items.add("Remove Album from Frame")
        MenuCard.show(b.moreBtn, items) { which ->
            when (items[which]) {
                "Remove Album from Frame" -> confirmRemoveAlbum()
                else -> showComments()
            }
        }
    }

    private fun showComments() {
        val fmt = java.text.SimpleDateFormat("MMM d, yyyy", java.util.Locale.getDefault())
        val text = comments.joinToString("\n\n") { c ->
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
    }
}
