package com.adam.photoframe

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.doOnLayout
import java.io.File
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
        b.viewer.setBackgroundColor(Theme.bg(light))

        link = intent.getStringExtra(EXTRA_LINK) ?: ""
        b.albumTitle.text = intent.getStringExtra(EXTRA_NAME) ?: "Album"
        // Bold display face set programmatically — XML fontFamily doesn't reliably render the .otf bold.
        b.albumTitle.typeface = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_display_bold)
        b.albumCount.typeface = androidx.core.content.res.ResourcesCompat.getFont(this, R.font.sf_pro_text_semibold)

        b.root.silenceTapSounds()
        // Same 50% glass edge glow as the widget cards, on the round toolbar buttons.
        val glow = { GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f) }
        b.back.foreground = glow(); b.moreBtn.foreground = glow()
        b.filterChip.foreground = glow(); b.selectBtn.foreground = glow()
        b.back.setOnClickListener { onBackPressedDispatcher.onBackPressed() }
        b.moreBtn.setOnClickListener { showMore() }
        b.filterChip.setOnClickListener { showFilterMenu() }
        b.selectBtn.setOnClickListener { toggleSelectMode() }
        b.hideSelected.setOnClickListener { applyHidden(true) }
        b.showSelected.setOnClickListener { applyHidden(false) }
        // Light mode: swap the dark glass chrome for light glass + near-black glyphs (slideshow stays dark).
        if (light) {
            val tint = android.content.res.ColorStateList.valueOf(Theme.icon(true))
            listOf(b.back, b.moreBtn, b.filterChip).forEach {
                it.background = Glass.circle(true); it.foreground = null; it.imageTintList = tint
            }
            b.selectBtn.background = Glass.circle(true); b.selectBtn.foreground = null
            b.selectBtn.setTextColor(Theme.icon(true))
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
            b.root.doOnLayout { playCoverZoomIn(zr!!, cover!!) }
        }
    }

    // ---------------- Album-cover zoom ----------------

    private var canZoom = false
    private val zoomEase = PathInterpolator(0.22f, 1f, 0.36f, 1f)

    private fun finishNoAnim() { finish(); @Suppress("DEPRECATION") overridePendingTransition(0, 0) }

    private fun coverBitmap(path: String) = try { BitmapFactory.decodeFile(path) } catch (_: Exception) { null }

    /** Grow a hero cover from [r] (screen coords) to full screen, then reveal the album content. */
    private fun playCoverZoomIn(r: IntArray, coverPath: String) {
        val w = b.root.width; val h = b.root.height
        val bmp = coverBitmap(coverPath)
        if (w == 0 || h == 0 || bmp == null) { for (i in 0 until b.root.childCount) b.root.getChildAt(i).alpha = 1f; return }
        val rl = IntArray(2); b.root.getLocationOnScreen(rl)
        val from = Rect(r[0] - rl[0], r[1] - rl[1], r[2] - rl[0], r[3] - rl[1])
        val hero = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(bmp) }
        b.root.addView(hero, FrameLayout.LayoutParams(w, h))
        hero.pivotX = 0f; hero.pivotY = 0f
        hero.scaleX = from.width().toFloat() / w; hero.scaleY = from.height().toFloat() / h
        hero.translationX = from.left.toFloat(); hero.translationY = from.top.toFloat()
        hero.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f)
            .setDuration(320).setInterpolator(zoomEase)
            .withEndAction {
                for (i in 0 until b.root.childCount) { val c = b.root.getChildAt(i); if (c !== hero) c.animate().alpha(1f).setDuration(150).start() }
                hero.animate().alpha(0f).setStartDelay(60).setDuration(150).withEndAction { b.root.removeView(hero) }.start()
            }.start()
    }

    /** Reverse: shrink a hero cover back to the gallery's cover rect, then finish without a cut. */
    private fun playCoverZoomOutThenFinish() {
        val r = intent.getIntArrayExtra(EXTRA_ZOOM_RECT); val coverPath = intent.getStringExtra(EXTRA_COVER)
        val w = b.root.width; val h = b.root.height
        val bmp = coverPath?.let { coverBitmap(it) }
        if (r == null || bmp == null || w == 0 || h == 0) { finishNoAnim(); return }
        val rl = IntArray(2); b.root.getLocationOnScreen(rl)
        val to = Rect(r[0] - rl[0], r[1] - rl[1], r[2] - rl[0], r[3] - rl[1])
        val hero = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; setImageBitmap(bmp) }
        b.root.addView(hero, FrameLayout.LayoutParams(to.width(), to.height()).apply { leftMargin = to.left; topMargin = to.top })
        hero.pivotX = 0f; hero.pivotY = 0f
        hero.scaleX = w.toFloat() / to.width().coerceAtLeast(1); hero.scaleY = h.toFloat() / to.height().coerceAtLeast(1)
        hero.translationX = (-to.left).toFloat(); hero.translationY = (-to.top).toFloat()
        for (i in 0 until b.root.childCount) { val c = b.root.getChildAt(i); if (c !== hero) c.animate().alpha(0f).setDuration(140).start() }
        hero.animate().scaleX(1f).scaleY(1f).translationX(0f).translationY(0f)
            .setDuration(300).setInterpolator(zoomEase)
            .withEndAction { finishNoAnim() }.start()
    }

    private val idle by lazy { IdleReturn(this) }
    override fun onUserInteraction() { super.onUserInteraction(); idle.reset() }
    override fun onResume() { super.onResume(); idle.reset() }
    override fun onPause() { super.onPause(); idle.cancel() }

    override fun onBackPressed() {
        when {
            b.viewer.visibility == View.VISIBLE -> closeViewer()
            selectMode -> toggleSelectMode()
            canZoom -> playCoverZoomOutThenFinish()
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
            val isSel = selected.contains(position)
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
        // Match the Library viewer: round glass buttons carry the same rim glow as the toolbar.
        b.viewerBack.foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f)
        b.viewerHide.foreground = GlassEdgeDrawable(resources.displayMetrics.density, -1f, 0.5f)
        if (prefs.lightMode) {   // viewer chrome over photos: light glass + near-black glyphs, no top scrim
            val tint = android.content.res.ColorStateList.valueOf(Theme.icon(true))
            b.viewerBack.background = Glass.circle(true); b.viewerBack.foreground = null; b.viewerBack.imageTintList = tint
            b.viewerHide.background = Glass.circle(true); b.viewerHide.foreground = null; b.viewerHide.setTextColor(Theme.icon(true))
            b.viewerCount.setTextColor(Theme.icon(true))
            b.viewerScrim.visibility = View.GONE
        }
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
            // Medium derivative, not the full original: fast, cached, and correctly oriented
            // (the original's EXIF rotation is mis-applied on some portrait photos).
            h.img.load(p.fallbackUri ?: p.uri) {
                crossfade(true)
                memoryCacheKey("${p.id}:disp"); diskCacheKey("${p.id}:disp")
                placeholderMemoryCacheKey(p.id)   // show the local thumb instantly, no black frame
            }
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
        const val EXTRA_ZOOM_RECT = "zoom_rect"
        const val EXTRA_COVER = "cover_path"
    }
}
