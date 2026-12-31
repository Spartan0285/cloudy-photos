package com.adam.photoframe

import android.graphics.Bitmap
import androidx.core.graphics.scale

/**
 * Fast stack blur (Mario Klingemann's algorithm), run on a downscaled copy so it's
 * cheap even on a 1GB RK3326 frame. Used for the Apple-Photos-style blurred fill
 * behind letterboxed portrait photos.
 */
object BlurUtil {

    private const val RADIUS = 24
    private const val DIVISOR = (RADIUS + 1) * (RADIUS + 1)
    private val division = IntArray(256 * DIVISOR) { it / DIVISOR }

    fun blurredFill(src: Bitmap, targetW: Int, targetH: Int): Bitmap {
        // Downscale hard first; blur quality doesn't need resolution.
        val small = src.scale(80, (80f * src.height / src.width).toInt().coerceAtLeast(1), filter = true)
        val blurred = stackBlur(small.copy(Bitmap.Config.ARGB_8888, true))
        if (small !== src && blurred !== small) small.recycle()   // the mutable copy is what stackBlur returns
        // Scale up to the view; the GPU will smooth it.
        val out = blurred.scale(targetW.coerceAtLeast(1), targetH.coerceAtLeast(1), filter = true)
        if (out !== blurred) blurred.recycle()
        return out
    }

    /** Build a low-resolution copy of the actual crop, including both cells on paired slides. */
    fun backdrop(images: List<Bitmap>, width: Int, height: Int, fitCenter: Boolean = false): Bitmap {
        val scale = 144f / maxOf(width, height).coerceAtLeast(1)
        val w = (width * scale).toInt().coerceAtLeast(2)
        val h = (height * scale).toInt().coerceAtLeast(2)
        val output = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = android.graphics.Canvas(output)
        val paint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG)
        if (fitCenter) {
            // Blur the image first, then place it on black. Blurring after
            // positioning would leak bright colors far into the letterbox.
            val image = images.single()
            val zoom = minOf(width.toFloat() / image.width, height.toFloat() / image.height)
            val fw = (image.width * zoom * w / width).coerceIn(1f, w.toFloat())
            val fh = (image.height * zoom * h / height).coerceIn(1f, h.toFloat())
            val sample = Bitmap.createScaledBitmap(image, fw.toInt(), fh.toInt(), true)
            val blurred = stackBlur(if (sample === image || !sample.isMutable)
                sample.copy(Bitmap.Config.ARGB_8888, true) else sample)
            canvas.drawColor(android.graphics.Color.BLACK)
            canvas.drawBitmap(blurred, null, android.graphics.RectF(
                (w - fw) / 2, (h - fh) / 2, (w + fw) / 2, (h + fh) / 2), paint)
            return output
        }
        val cw = if (width >= height) w.toFloat() / images.size else w.toFloat()
        val ch = if (height > width) h.toFloat() / images.size else h.toFloat()
        images.forEachIndexed { i, image ->
            val x = if (width >= height) cw * i else 0f
            val y = if (height > width) ch * i else 0f
            val zoom = maxOf(cw / image.width, ch / image.height)
            canvas.save()
            canvas.clipRect(x, y, x + cw, y + ch)
            canvas.translate(x + (cw - image.width * zoom) / 2, y + (ch - image.height * zoom) / 2)
            canvas.scale(zoom, zoom)
            canvas.drawBitmap(image, 0f, 0f, paint)
            canvas.restore()
        }
        return stackBlur(output)
    }

    private fun stackBlur(bitmap: Bitmap): Bitmap {
        val radius = RADIUS
        val w = bitmap.width; val h = bitmap.height
        val pix = IntArray(w * h)
        bitmap.getPixels(pix, 0, w, 0, 0, w, h)

        val wm = w - 1; val hm = h - 1; val wh = w * h
        val div = radius + radius + 1
        val r = IntArray(wh); val g = IntArray(wh); val b = IntArray(wh)
        var rsum: Int; var gsum: Int; var bsum: Int; var x: Int; var y: Int; var i: Int
        var p: Int; var yp: Int; var yi: Int; var yw: Int
        val vmin = IntArray(maxOf(w, h))
        val dv = division
        yw = 0; yi = 0
        val stack = Array(div) { IntArray(3) }
        var stackpointer: Int; var stackstart: Int; var sir: IntArray
        var rbs: Int; val r1 = radius + 1
        var routsum: Int; var goutsum: Int; var boutsum: Int
        var rinsum: Int; var ginsum: Int; var binsum: Int

        y = 0
        while (y < h) {
            bsum = 0; gsum = 0; rsum = 0; boutsum = 0; goutsum = 0; routsum = 0
            binsum = 0; ginsum = 0; rinsum = 0
            i = -radius
            while (i <= radius) {
                p = pix[yi + minOf(wm, maxOf(i, 0))]
                sir = stack[i + radius]
                sir[0] = (p and 0xff0000) shr 16; sir[1] = (p and 0x00ff00) shr 8; sir[2] = p and 0x0000ff
                rbs = r1 - Math.abs(i)
                rsum += sir[0] * rbs; gsum += sir[1] * rbs; bsum += sir[2] * rbs
                if (i > 0) { rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2] }
                else { routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2] }
                i++
            }
            stackpointer = radius
            x = 0
            while (x < w) {
                r[yi] = dv[rsum]; g[yi] = dv[gsum]; b[yi] = dv[bsum]
                rsum -= routsum; gsum -= goutsum; bsum -= boutsum
                stackstart = stackpointer - radius + div
                sir = stack[stackstart % div]
                routsum -= sir[0]; goutsum -= sir[1]; boutsum -= sir[2]
                if (y == 0) vmin[x] = minOf(x + radius + 1, wm)
                p = pix[yw + vmin[x]]
                sir[0] = (p and 0xff0000) shr 16; sir[1] = (p and 0x00ff00) shr 8; sir[2] = p and 0x0000ff
                rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2]
                rsum += rinsum; gsum += ginsum; bsum += binsum
                stackpointer = (stackpointer + 1) % div
                sir = stack[stackpointer % div]
                routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2]
                rinsum -= sir[0]; ginsum -= sir[1]; binsum -= sir[2]
                yi++; x++
            }
            yw += w; y++
        }
        x = 0
        while (x < w) {
            bsum = 0; gsum = 0; rsum = 0; boutsum = 0; goutsum = 0; routsum = 0
            binsum = 0; ginsum = 0; rinsum = 0
            yp = -radius * w
            i = -radius
            while (i <= radius) {
                yi = maxOf(0, yp) + x
                sir = stack[i + radius]
                sir[0] = r[yi]; sir[1] = g[yi]; sir[2] = b[yi]
                rbs = r1 - Math.abs(i)
                rsum += r[yi] * rbs; gsum += g[yi] * rbs; bsum += b[yi] * rbs
                if (i > 0) { rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2] }
                else { routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2] }
                if (i < hm) yp += w
                i++
            }
            yi = x; stackpointer = radius
            y = 0
            while (y < h) {
                pix[yi] = (0xff shl 24) or (dv[rsum] shl 16) or (dv[gsum] shl 8) or dv[bsum]
                rsum -= routsum; gsum -= goutsum; bsum -= boutsum
                stackstart = stackpointer - radius + div
                sir = stack[stackstart % div]
                routsum -= sir[0]; goutsum -= sir[1]; boutsum -= sir[2]
                if (x == 0) vmin[y] = minOf(y + r1, hm) * w
                p = x + vmin[y]
                sir[0] = r[p]; sir[1] = g[p]; sir[2] = b[p]
                rinsum += sir[0]; ginsum += sir[1]; binsum += sir[2]
                rsum += rinsum; gsum += ginsum; bsum += binsum
                stackpointer = (stackpointer + 1) % div
                sir = stack[stackpointer]
                routsum += sir[0]; goutsum += sir[1]; boutsum += sir[2]
                rinsum -= sir[0]; ginsum -= sir[1]; binsum -= sir[2]
                yi += w; y++
            }
            x++
        }
        bitmap.setPixels(pix, 0, w, 0, 0, w, h)
        return bitmap
    }
}
