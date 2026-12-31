package com.adam.photoframe

import android.graphics.Bitmap

/** A small, equally weighted sample from each photo. Never retain the source bitmaps. */
internal object PhotoTint {
    const val NEUTRAL = -0xc6c4c0 // opaque #393b40
    private const val GRID = 8

    fun sample(images: List<Bitmap>): Int {
        var red = 0
        var green = 0
        var blue = 0
        var count = 0
        for (image in images) {
            if (image.isRecycled) continue
            for (row in 0 until GRID) for (col in 0 until GRID) {
                val pixel = image.getPixel((2 * col + 1) * image.width / (2 * GRID),
                    (2 * row + 1) * image.height / (2 * GRID))
                if (pixel ushr 24 < 128) continue
                red += pixel ushr 16 and 255
                green += pixel ushr 8 and 255
                blue += pixel and 255
                count++
            }
        }
        return mix(red, green, blue, count)
    }

    // Even pure white yields at most #68696d, keeping white controls above 5:1.
    fun mix(red: Int, green: Int, blue: Int, count: Int): Int {
        if (count == 0) return NEUTRAL
        fun channel(base: Int, sum: Int) = (76 * base + 24 * sum / count) / 100
        return (255 shl 24) or (channel(57, red) shl 16) or
            (channel(59, green) shl 8) or channel(64, blue)
    }

    fun gradient(top: Int) = intArrayOf(top, top - 0x101010)
}
