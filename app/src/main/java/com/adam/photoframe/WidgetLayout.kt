package com.adam.photoframe

import kotlin.math.roundToInt

/** Pixel budgets for a full-screen dashboard. Navigation shares the header in landscape. */
internal data class WidgetLayout(val width: Int, val height: Int) {
    val wide = width > height
    val compact = minOf(width, height) <= 640
    private val unit = minOf(width, height) / 600f
    private val margin = (18 * unit).roundToInt()
    private val portraitGap = (14 * unit).roundToInt()
    private val portraitHeader = (72 * unit).roundToInt()
    private val portraitFooter = (90 * unit).roundToInt()
    private val portraitWidth = minOf(width, height) - 2 * margin
    private val portraitColumn = (portraitWidth - portraitGap) / 2
    private val portraitRow = ((maxOf(width, height) - portraitHeader - portraitFooter - 2 * portraitGap) / 3).coerceAtLeast(1)
    val rows = if (wide) 2 else 3
    val header = if (wide) (68 * unit).roundToInt() else portraitHeader
    val footer = if (wide) portraitGap else portraitFooter

    // Fit the whole grid with one multiplier so the cards keep their portrait proportions.
    private val factor = if (!wide) 1f else minOf(
        ((height - header - footer - portraitGap) / 2).toFloat() / portraitRow,
        (width - 2 * margin).toFloat() / (3 * portraitColumn + 2 * portraitGap)
    )
    val gap = (portraitGap * factor).roundToInt()
    val rowHeight = if (wide) minOf((portraitRow * factor).roundToInt(), (height - header - footer - gap) / 2) else portraitRow
    val topWidth = (portraitColumn * factor).roundToInt()
    val content = if (wide) 3 * topWidth + 2 * gap else portraitWidth
    val edge = (width - content) / 2
    val rowInset = if (wide) (height - header - footer - gap - 2 * rowHeight) / 2 else 0
    val newsWidth = if (wide) topWidth else content - gap - topWidth
    val sportsWidth = if (wide) 2 * topWidth + gap else content

    val scale = minOf(topWidth / 360f, rowHeight / 350f, sportsWidth / 728f)
    val typeScale = if (compact) 1.62f else 1.46f
    val todayDiameter = (38.5f * scale).roundToInt()
    fun calendarRow(weeks: Int, padding: Int, month: Int) =
        ((rowHeight - 2 * padding - month) / (weeks + 1)).coerceAtLeast(1)
}
