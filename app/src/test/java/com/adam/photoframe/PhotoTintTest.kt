package com.adam.photoframe

import org.junit.Assert.*
import org.junit.Test

class PhotoTintTest {
    @Test fun transparentSamplesUseDefault() {
        assertArrayEquals(intArrayOf(0xff393b40.toInt(), 0xff292b30.toInt()),
            PhotoTint.gradient(PhotoTint.mix(0, 0, 0, 0)))
    }

    @Test fun pairedPhotosHaveEqualWeight() {
        val pair = PhotoTint.mix(255, 0, 255, 2)
        assertEquals(pair, PhotoTint.mix(255 * 64, 0, 255 * 64, 128))
        assertTrue((pair shr 16 and 255) > (pair shr 8 and 255))
        assertTrue((pair and 255) > (pair shr 8 and 255))
    }

    @Test fun bothStopsStayOpaqueAndDarkEnoughForWhiteLabels() {
        for (r in listOf(0, 255)) for (g in listOf(0, 255)) for (b in listOf(0, 255)) {
            val stops = PhotoTint.gradient(PhotoTint.mix(r, g, b, 1))
            for (color in stops) {
                assertEquals(255, color ushr 24)
                for (shift in listOf(0, 8, 16)) assertTrue((color ushr shift and 255) <= 110)
            }
            assertEquals(0x101010, stops[0] - stops[1])
        }
    }
}
