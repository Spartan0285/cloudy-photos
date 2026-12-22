package com.adam.photoframe

import android.graphics.Rect
import android.view.View
import androidx.recyclerview.widget.RecyclerView

/**
 * A true Apple-Photos "bento" mosaic: a grid of square base cells where each item claims a tile of
 * (colSpan × rowSpan) cells, so a portrait photo can be two rows tall, a wide one two columns, a
 * feature 2×2 — all sharing one base cell height. Section headers span the full width at their own
 * height. Tiles are skyline-packed (leftmost lowest slot), which fills gaps like the real mosaic.
 *
 * The whole layout is precomputed into pixel rects up front (sizes are known from the adapter), so
 * scrolling just renders the visible subset — simple and overlap-free (packing verified).
 */
class BentoLayoutManager(
    private val columns: Int,
    private val gap: Int,
    private val headerHeight: Int,
    /** position → [colSpan, rowSpan]; a rowSpan of 0 marks a full-width section header. */
    private val spanOf: (Int) -> IntArray,
) : RecyclerView.LayoutManager() {

    private var vScroll = 0
    private var totalHeight = 0
    private val rects = ArrayList<Rect>()

    override fun generateDefaultLayoutParams() =
        RecyclerView.LayoutParams(RecyclerView.LayoutParams.WRAP_CONTENT, RecyclerView.LayoutParams.WRAP_CONTENT)

    override fun canScrollVertically() = true

    // Per-rect base column + column span, so a section can be "sealed" (bottoms levelled) without gaps.
    private val rectCol = ArrayList<Int>()
    private val rectW = ArrayList<Int>()

    private fun computeLayout() {
        rects.clear(); rectCol.clear(); rectW.clear()
        val count = itemCount
        val availW = width - paddingLeft - paddingRight
        if (availW <= 0 || count == 0) { totalHeight = 0; return }
        val cell = (availW - gap * (columns - 1)) / columns.toFloat()
        val colY = FloatArray(columns) { paddingTop.toFloat() }
        val lastInCol = IntArray(columns) { -1 }

        // Extend each column's bottom-most tile down to the section's lowest point, so the section ends
        // on a flush row with no ragged bottom gap. Only tiles that are last in ALL columns they span
        // are stretched, which keeps the packing overlap-free.
        fun seal() {
            val maxY = colY.max()
            for (c in 0 until columns) {
                val ri = lastInCol[c]
                if (ri < 0) continue
                val c0 = rectCol[ri]; val w = rectW[ri]
                var safe = true
                for (k in 0 until w) if (lastInCol[c0 + k] != ri) { safe = false; break }
                if (safe) {
                    val target = (maxY - gap).toInt()
                    if (rects[ri].bottom < target) rects[ri].bottom = target
                }
            }
        }

        for (i in 0 until count) {
            val sp = spanOf(i)
            if (sp[1] == 0) {
                seal()                               // flush the section above this header
                val top = colY.max()
                rects.add(Rect(paddingLeft, top.toInt(), width - paddingRight, (top + headerHeight).toInt()))
                rectCol.add(0); rectW.add(columns)
                val nb = top + headerHeight + gap
                for (c in 0 until columns) { colY[c] = nb; lastInCol[c] = -1 }
            } else {
                val w = sp[0].coerceIn(1, columns)
                val h = sp[1]
                var bestCol = 0; var bestY = Float.MAX_VALUE
                for (c in 0..columns - w) {
                    var m = 0f
                    for (k in 0 until w) m = maxOf(m, colY[c + k])
                    if (m < bestY - 0.5f) { bestY = m; bestCol = c }
                }
                val left = paddingLeft + (cell + gap) * bestCol
                val top = bestY
                val right = left + cell * w + gap * (w - 1)
                val bottom = top + cell * h + gap * (h - 1)
                rects.add(Rect(left.toInt(), top.toInt(), right.toInt(), bottom.toInt()))
                rectCol.add(bestCol); rectW.add(w)
                val nb = bottom + gap
                val idx = rects.size - 1
                for (k in 0 until w) { colY[bestCol + k] = nb; lastInCol[bestCol + k] = idx }
            }
        }
        seal()                                       // flush the final section
        totalHeight = ((colY.maxOrNull() ?: 0f) + paddingBottom).toInt()
    }

    private fun maxScroll() = maxOf(0, totalHeight - height)

    override fun onLayoutChildren(recycler: RecyclerView.Recycler, state: RecyclerView.State) {
        computeLayout()
        vScroll = vScroll.coerceIn(0, maxScroll())
        detachAndScrapAttachedViews(recycler)
        fill(recycler)
    }

    private fun fill(recycler: RecyclerView.Recycler) {
        val top = vScroll; val bottom = vScroll + height
        for (i in rects.indices) {
            val r = rects[i]
            if (r.bottom < top || r.top > bottom) continue
            val v = recycler.getViewForPosition(i)
            addView(v)
            measureExact(v, r.width(), r.height())
            layoutDecorated(v, r.left, r.top - vScroll, r.right, r.bottom - vScroll)
        }
    }

    private fun measureExact(v: View, w: Int, h: Int) {
        val lp = v.layoutParams as RecyclerView.LayoutParams
        v.measure(
            View.MeasureSpec.makeMeasureSpec((w - lp.leftMargin - lp.rightMargin).coerceAtLeast(0), View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((h - lp.topMargin - lp.bottomMargin).coerceAtLeast(0), View.MeasureSpec.EXACTLY)
        )
    }

    override fun scrollVerticallyBy(dy: Int, recycler: RecyclerView.Recycler, state: RecyclerView.State): Int {
        val max = maxScroll()
        val want = (vScroll + dy).coerceIn(0, max)
        val delta = want - vScroll
        if (delta == 0) return 0
        vScroll = want
        detachAndScrapAttachedViews(recycler)
        fill(recycler)
        return delta
    }

    override fun scrollToPosition(position: Int) {
        if (position < 0 || position >= rects.size) return
        vScroll = rects[position].top.coerceIn(0, maxScroll())
        requestLayout()
    }
}
