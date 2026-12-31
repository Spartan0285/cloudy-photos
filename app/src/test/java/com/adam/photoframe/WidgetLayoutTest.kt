package com.adam.photoframe

import org.junit.Assert.*
import org.junit.Test

class WidgetLayoutTest {
    @Test fun sevenInchLandscape() {
        val g = WidgetLayout(1024, 600)
        assertTrue(g.wide)
        assertEquals(2, g.rows)
        val portrait = WidgetLayout(600, 1024)
        assertEquals(249, g.topWidth)
        assertEquals(g.topWidth, g.newsWidth)
        assertEquals(125, g.edge)
        assertEquals(511, g.sportsWidth)
        assertTrue(g.rowHeight.toFloat() / portrait.rowHeight in 0.9f..1f)
        assertEquals(252, g.rowHeight)
        assertTrue(g.sportsWidth > g.newsWidth)
        assertTrue(16 * g.scale * g.typeScale >= 17f)
    }

    @Test fun rotationRestoresPortrait() {
        val portrait = WidgetLayout(600, 1024)
        assertFalse(portrait.wide)
        assertEquals(3, portrait.rows)
        assertEquals(portrait.content, portrait.sportsWidth)
        val wide = WidgetLayout(portrait.height, portrait.width)
        assertEquals(portrait, WidgetLayout(wide.height, wide.width))
    }

    @Test fun cardsAndSixWeekMonthsFit() {
        for ((w, h) in listOf(1024 to 600, 1280 to 720, 1280 to 800, 800 to 600, 1920 to 1080)) {
            val landscape = WidgetLayout(w, h)
            val portrait = WidgetLayout(h, w)
            val ratio = landscape.rowHeight.toDouble() / portrait.rowHeight
            assertEquals(portrait.topWidth * ratio, landscape.topWidth.toDouble(), 2.0)
            assertEquals(portrait.sportsWidth * ratio, landscape.sportsWidth.toDouble(), 3.0)
            for (g in listOf(landscape, portrait)) {
                val used = 2 * g.rowInset + g.header + g.footer + g.rows * g.rowHeight + (g.rows - 1) * g.gap
                assertTrue(g.height - used in 0 until g.rows)
                assertTrue(g.width - g.content - 2 * g.edge in 0..1)
                assertTrue(g.edge >= 0)
                val columns = if (g.wide) 3 else 2
                assertTrue(g.content - columns * g.topWidth - (columns - 1) * g.gap in 0 until columns)
                assertEquals(g.content, g.newsWidth + g.gap + if (g.wide) g.sportsWidth else g.topWidth)
                val pad = (17 * g.scale).toInt()
                val month = (42 * g.scale).toInt()
                val row = g.calendarRow(6, pad, month)
                assertTrue(row * 7 + 2 * pad + month <= g.rowHeight)
                assertTrue(g.todayDiameter <= row)
                assertTrue(g.todayDiameter <= (g.topWidth - 2 * pad) / 7)
                assertTrue(row >= 16 * g.scale * g.typeScale)
            }
        }
    }
}
