package com.adam.photoframe

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.Shader
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.tanh

/**
 * iOS Photos–style bottom filmstrip. The current photo sits as a rounded SQUARE at the screen's
 * horizontal centre with a gap on either side; its neighbours are thin rounded rectangles that
 * slide left/right like a dial as the pager scrolls. The two ends fade out under a horizontal
 * gradient mask so they look like they run off the edges of the screen.
 *
 * It is a follower + scrubber, not the source of truth: [setPosition] is driven by
 * ViewPager2.onPageScrolled (swiping the photo turns the dial); dragging or tapping the strip
 * seeks the pager through [onSeek]. Thumbnails are supplied by the host via [bind]'s loader so the
 * view stays free of any image-loading library.
 */
class FilmstripView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null)
    : View(context, attrs) {

    private val density = resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val stripH = dp(46f)      // thumb height (= centre square's side)
    private val sideW = dp(26f)       // a neighbour (rounded-rect) width — wide enough to read the image
    private val step = dp(29f)        // base slot spacing between neighbours (sideW + a hair of gap)
    private val bump = dp(34f)        // extra separation carved out either side of the centre square
    private val radius = dp(5f)

    private var count = 0
    private var current = 0
    private var scrollPos = 0f        // fractional dial position (page + offset)
    private var onSeek: ((Int) -> Unit)? = null
    private var loader: ((index: Int, sizePx: Int, cb: (Bitmap?) -> Unit) -> Unit)? = null

    private class Thumb(val bitmap: Bitmap) {
        val shader = BitmapShader(bitmap, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
    }
    private val bitmaps = android.util.LruCache<Int, Thumb>(64)
    private var generation = 0
    private val pending = HashSet<Int>()

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val placeholder = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x30FFFFFF }
    private val fadePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.DST_IN)
    }
    private var fadeShader: LinearGradient? = null
    private val tmp = RectF()
    private val shaderMatrix = Matrix()

    fun bind(
        count: Int,
        current: Int,
        loader: (index: Int, sizePx: Int, cb: (Bitmap?) -> Unit) -> Unit,
        onSeek: (Int) -> Unit,
    ) {
        this.count = count
        this.current = current.coerceIn(0, max(0, count - 1))
        this.scrollPos = this.current.toFloat()
        this.loader = loader
        this.onSeek = onSeek
        generation++
        bitmaps.evictAll(); pending.clear()
        requestLayout(); invalidate()
    }

    /** Drive the dial from ViewPager2.onPageScrolled. Ignored while the user is scrubbing the strip. */
    fun setPosition(page: Int, offset: Float) {
        if (dragging || scrollPos == page + offset) return
        scrollPos = page + offset
        invalidate()
    }

    /** Snap the dial to a settled page (ViewPager2.onPageSelected). */
    fun setCurrent(index: Int) {
        current = index.coerceIn(0, max(0, count - 1))
        if (!dragging) { scrollPos = current.toFloat(); invalidate() }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = (stripH + dp(18f)).roundToInt()   // strip + breathing room top/bottom
        setMeasuredDimension(w, h)
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        bitmaps.resize(max(64, ceil(w / step).toInt() * 2 + 8))
        fadeShader = LinearGradient(
            0f, 0f, w.toFloat(), 0f,
            intArrayOf(0x00FFFFFF, -0x1, -0x1, 0x00FFFFFF),
            floatArrayOf(0f, 0.14f, 0.86f, 1f), Shader.TileMode.CLAMP,
        )
    }

    /** Horizontal centre of item [i] relative to the view centre, for the given dial position. */
    private fun centerOf(i: Int): Float {
        val u = i - scrollPos
        // Linear slot spacing, plus a smooth bulge near the centre so the square has room each side.
        return u * step + bump * tanh(u * 1.1f)
    }

    private fun widthOf(i: Int): Float {
        val near = (1f - abs(i - scrollPos)).coerceIn(0f, 1f)
        return sideW + (stripH - sideW) * near
    }

    override fun onDraw(canvas: Canvas) {
        if (count <= 0) return
        val cx = width / 2f
        val cy = height / 2f
        val saved = canvas.saveLayer(0f, 0f, width.toFloat(), height.toFloat(), null)

        val span = ceil(width / (2f * step)).toInt() + 2
        val lo = max(0, (scrollPos.roundToInt() - span))
        val hi = min(count - 1, (scrollPos.roundToInt() + span))
        for (i in lo..hi) {
            val w = widthOf(i)
            val x = cx + centerOf(i)
            if (x + w < -stripH || x - w > width + stripH) continue
            tmp.set(x - w / 2f, cy - stripH / 2f, x + w / 2f, cy + stripH / 2f)
            val thumb = bitmaps[i]
            if (thumb != null && !thumb.bitmap.isRecycled) {
                fillPaint.shader = centerCropShader(thumb, tmp)
                canvas.drawRoundRect(tmp, radius, radius, fillPaint)
                fillPaint.shader = null
            } else {
                canvas.drawRoundRect(tmp, radius, radius, placeholder)
                requestThumb(i)
            }
        }
        // Fade both ends under a horizontal gradient so the strip runs off the screen edges.
        fadeShader?.let { fadePaint.shader = it; canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fadePaint); fadePaint.shader = null }
        canvas.restoreToCount(saved)
    }

    private fun centerCropShader(thumb: Thumb, dst: RectF): BitmapShader {
        val bmp = thumb.bitmap
        val sh = thumb.shader
        val bw = bmp.width.toFloat(); val bh = bmp.height.toFloat()
        val scale = max(dst.width() / bw, dst.height() / bh)
        shaderMatrix.reset()
        shaderMatrix.setScale(scale, scale)
        shaderMatrix.postTranslate(
            dst.left + (dst.width() - bw * scale) / 2f,
            dst.top + (dst.height() - bh * scale) / 2f,
        )
        sh.setLocalMatrix(shaderMatrix)
        return sh
    }

    private fun requestThumb(i: Int) {
        val l = loader ?: return
        if (i in pending) return
        val version = generation
        pending.add(i)
        l(i, stripH.roundToInt()) { bmp ->
            if (version != generation) return@l
            pending.remove(i)
            if (bmp != null && !bmp.isRecycled) { bitmaps.put(i, Thumb(bmp)); postInvalidateOnAnimation() }
        }
    }

    // ---- scrubbing ----
    private var dragging = false
    private var downX = 0f
    private var downPos = 0f
    private var liveTarget = -1
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (count <= 0) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { downX = event.x; downPos = scrollPos; dragging = false; liveTarget = current; return true }
            MotionEvent.ACTION_MOVE -> {
                val d = event.x - downX
                if (!dragging && abs(d) > touchSlop) { dragging = true; parent?.requestDisallowInterceptTouchEvent(true) }
                if (dragging) {
                    scrollPos = (downPos - d / step).coerceIn(0f, (count - 1).toFloat())
                    // Seek the pager LIVE as the nearest page changes, so the photo tracks the strip
                    // instead of waiting for release (no lag).
                    val t = scrollPos.roundToInt().coerceIn(0, count - 1)
                    if (t != liveTarget) { liveTarget = t; current = t; onSeek?.invoke(t) }
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    val target = scrollPos.roundToInt().coerceIn(0, count - 1)
                    dragging = false
                    scrollPos = target.toFloat(); current = target
                    if (target != liveTarget) onSeek?.invoke(target)
                    invalidate()
                } else {
                    // Tap: jump to whichever thumbnail was touched.
                    val target = (scrollPos + (event.x - width / 2f) / step).roundToInt().coerceIn(0, count - 1)
                    if (target != current) onSeek?.invoke(target)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> { dragging = false; scrollPos = current.toFloat(); invalidate(); return true }
        }
        return false
    }
}
