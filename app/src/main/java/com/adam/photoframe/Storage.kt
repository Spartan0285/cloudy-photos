package com.adam.photoframe

import android.content.Context
import android.os.Environment
import android.text.format.Formatter
import java.io.File

/**
 * Where Cloudy keeps its on-device photo cache, and how it copes when the frame is short on space.
 *
 * The big Coil disk cache is kept on whichever app-private volume has the most free room, so a roomy
 * SD card (or USB stick) is used automatically with no setup. Local thumbnails ([ThumbStore]) stay on
 * internal storage for speed, and stop being written once internal free space drops below a floor —
 * at that point photos simply stream from iCloud instead of being cached, so the frame never fills up.
 */
object Storage {

    /** Stop writing new local thumbnails once internal free space falls below this. */
    private const val LOW_SPACE_BYTES = 300L * 1024 * 1024   // ~300 MB

    /** App-private external cache dirs that currently exist: primary first, then any SD/USB volume. */
    private fun externalDirs(ctx: Context): List<File> =
        try { ctx.externalCacheDirs.filterNotNull().filter { it.exists() || it.mkdirs() } }
        catch (_: Throwable) { emptyList() }

    private fun removable(dir: File): Boolean =
        try { Environment.isExternalStorageRemovable(dir) } catch (_: Throwable) { false }

    /** The volume we keep the large image cache on: the available dir with the most free space
     *  (so a bigger SD card wins), falling back to internal cache. */
    fun cacheRoot(ctx: Context): File =
        externalDirs(ctx).maxByOrNull { it.usableSpace } ?: ctx.cacheDir

    fun imageCacheDir(ctx: Context): File = File(cacheRoot(ctx), "image_cache")

    /** The slideshow's own full-size-photo disk cache (up to 1 GB — usually the largest consumer).
     *  Its Coil loader lives on the primary external volume, NOT [cacheRoot], so it must be counted
     *  and cleared separately. Keep this path in step with SlideshowActivity's loader directory. */
    fun photoCacheDir(ctx: Context): File = File(ctx.externalCacheDir ?: ctx.cacheDir, "photo_cache")

    /** True when the volume we're caching to is a removable card / USB stick. */
    fun usingRemovable(ctx: Context): Boolean =
        externalDirs(ctx).maxByOrNull { it.usableSpace }?.let { removable(it) } ?: false

    /** Free space on the volume holding the image cache. */
    fun freeBytes(ctx: Context): Long = try { cacheRoot(ctx).usableSpace } catch (_: Throwable) { 0L }

    /** Free space on internal storage, where thumbnails live. */
    fun internalFreeBytes(ctx: Context): Long = try { ctx.filesDir.usableSpace } catch (_: Throwable) { 0L }

    /** Too little internal room to keep caching thumbnails. */
    fun lowOnSpace(ctx: Context): Boolean = internalFreeBytes(ctx) < LOW_SPACE_BYTES

    private fun dirSize(f: File?): Long = try {
        when {
            f == null || !f.exists() -> 0L
            f.isFile -> f.length()
            else -> f.listFiles()?.sumOf { dirSize(it) } ?: 0L
        }
    } catch (_: Throwable) { 0L }

    /** Everything Cloudy caches on the frame: local thumbnails + image disk cache + album covers. */
    fun cacheBytes(ctx: Context): Long =
        ThumbStore.sizeBytes(ctx) + dirSize(imageCacheDir(ctx)) + dirSize(photoCacheDir(ctx)) +
            dirSize(File(ctx.cacheDir, "albumcovers"))

    /** Remove the on-device cache. Coil's disk cache is cleared through its own API (it keeps a
     *  journal), the rest by deleting the files. Photos re-download as they're next viewed. */
    fun clearCache(ctx: Context) {
        try { ThumbStore.clear(ctx) } catch (_: Throwable) {}
        try {
            coil.Coil.imageLoader(ctx).apply { diskCache?.clear(); memoryCache?.clear() }
        } catch (_: Throwable) {}
        runCatching {
            (ctx.applicationContext as CloudyApp).slideshowLoader.apply {
                diskCache?.clear()
                memoryCache?.clear()
            }
        }
        dirDelete(File(ctx.cacheDir, "albumcovers"))
    }

    private fun dirDelete(f: File) {
        try { f.listFiles()?.forEach { if (it.isDirectory) dirDelete(it); it.delete() } } catch (_: Throwable) {}
    }

    fun fmt(ctx: Context, bytes: Long): String = Formatter.formatShortFileSize(ctx, bytes)
}
