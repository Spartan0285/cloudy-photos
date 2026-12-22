package com.adam.photoframe

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File

/**
 * Persistent local thumbnails, one small JPEG per photo id. The grid and album screens read these
 * instead of re-fetching a derivative from iCloud, so once a photo has been seen anywhere (grid or
 * slideshow) its thumbnail is local forever — it survives the ~20-min expiry of CloudKit's URL
 * tokens, works offline, and never touches the full-res original. Only a photo that has NEVER been
 * loaded still needs the network, and only until its first successful load.
 */
object ThumbStore {

    private const val MAX_PX = 600   // long edge; plenty for a 5-wide grid cell on these frames

    private fun dir(ctx: Context): File =
        File(ctx.filesDir, "thumbs").apply { if (!exists()) mkdirs() }

    /** A filesystem-safe name derived from the (stable) photo id. */
    private fun name(id: String) = id.replace(Regex("[^A-Za-z0-9]"), "_") + ".jpg"

    fun file(ctx: Context, id: String): File = File(dir(ctx), name(id))

    fun has(ctx: Context, id: String): Boolean = file(ctx, id).let { it.exists() && it.length() > 0 }

    /**
     * Save [bmp] as this id's thumbnail (downscaled to [MAX_PX] on the long edge) if we don't already
     * have one. Safe to call from any thread; never throws. [bmp] is only read, never recycled here.
     */
    fun write(ctx: Context, id: String, bmp: Bitmap) {
        try {
            if (bmp.isRecycled || bmp.width <= 0 || bmp.height <= 0) return
            val f = file(ctx, id)
            if (f.exists() && f.length() > 0) return
            if (Storage.lowOnSpace(ctx)) return   // frame is nearly full — stream instead of caching
            val longEdge = maxOf(bmp.width, bmp.height)
            val scaled = if (longEdge > MAX_PX) {
                val s = MAX_PX.toFloat() / longEdge
                Bitmap.createScaledBitmap(bmp,
                    (bmp.width * s).toInt().coerceAtLeast(1),
                    (bmp.height * s).toInt().coerceAtLeast(1), true)
            } else bmp
            // Unique temp per writer: two threads writing the same id must not share one .tmp and
            // interleave bytes (which would leave a corrupt JPEG that has()/the length guard then
            // trusts forever). Each writes its own temp, then atomically renames into place.
            val tmp = File(f.parentFile, "${f.name}.${Thread.currentThread().id}.${System.nanoTime()}.tmp")
            try {
                tmp.outputStream().use { scaled.compress(Bitmap.CompressFormat.JPEG, 82, it) }
                if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true) }
            } finally { tmp.delete() }
            if (scaled !== bmp && !scaled.isRecycled) scaled.recycle()
        } catch (_: Throwable) { /* best-effort cache; a miss just means one network load */ }
    }

    /** Total bytes currently used by the thumbnail store (for storage reporting). */
    fun sizeBytes(ctx: Context): Long =
        try { dir(ctx).listFiles()?.sumOf { it.length() } ?: 0L } catch (_: Throwable) { 0L }

    /** Delete every stored thumbnail (used by Settings → Clear cache). */
    fun clear(ctx: Context) {
        try { dir(ctx).listFiles()?.forEach { it.delete() } } catch (_: Throwable) {}
    }
}
