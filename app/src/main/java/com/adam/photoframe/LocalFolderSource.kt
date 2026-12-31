package com.adam.photoframe

import android.content.ContentUris
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * Reads local photos through Android's MediaStore index rather than raw file paths.
 * This works reliably across the frame's storage layer (sdcardfs/FUSE) where raw
 * folder reads are blocked by Unix perms even with All-files access.
 *
 * Match rule: a photo is included if the last path segment of any configured folder
 * equals its MediaStore bucket name (e.g. folder "/sdcard/PhotoFrame" -> bucket
 * "PhotoFrame"). Use "*" as a folder to include every image on the device.
 */
object LocalFolderSource {

    fun scan(context: Context, folders: List<String>): List<Photo>? {
        if (folders.isEmpty()) return emptyList()
        val wantAll = folders.any { it.trim() == "*" }
        val buckets = folders.map { File(it).name.lowercase() }.filter { it.isNotEmpty() }.toSet()

        val out = ArrayList<Photo>()
        val uri = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val proj = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Images.Media.DATE_TAKEN,
            MediaStore.Images.Media.DATE_MODIFIED,
            MediaStore.Images.Media.WIDTH,
            MediaStore.Images.Media.HEIGHT,
            MediaStore.Images.Media.DISPLAY_NAME
        )
        try {
            context.contentResolver.query(
                uri, proj, null, null,
                "${MediaStore.Images.Media.DATE_TAKEN} DESC"
            )?.use { c ->
                val idc = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                val bc = c.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
                val dtc = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_TAKEN)
                val dmc = c.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_MODIFIED)
                val wc = c.getColumnIndexOrThrow(MediaStore.Images.Media.WIDTH)
                val hc = c.getColumnIndexOrThrow(MediaStore.Images.Media.HEIGHT)
                val nc = c.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
                while (c.moveToNext()) {
                    val bucket = c.getString(bc) ?: ""
                    if (!wantAll && bucket.lowercase() !in buckets) continue
                    val name = c.getString(nc) ?: ""
                    // skip generated thumbnails
                    if (bucket.equals("videoThumbnails", true)) continue
                    val id = c.getLong(idc)
                    val dateTaken = c.getLong(dtc).let { if (it > 0) it else c.getLong(dmc) * 1000 }
                    out.add(
                        Photo(
                            id = "media:$id",
                            uri = ContentUris.withAppendedId(uri, id).toString(),
                            width = c.getInt(wc),
                            height = c.getInt(hc),
                            dateTaken = dateTaken,
                            caption = null,
                            source = "Local"
                        )
                    )
                }
            } ?: return null
        } catch (e: Exception) {
            Log.e("LocalScan", "MediaStore query failed", e)
            return null
        }
        Log.i("LocalScan", "buckets=$buckets wantAll=$wantAll -> ${out.size} photos")
        return out
    }

    /** Ask the media scanner to (re)index folders so freshly-dropped files appear. */
    fun requestScan(context: Context, folders: List<String>) {
        val paths = folders.filter { it != "*" }.map { it.trimEnd('/') }
        // Scan the folder path itself; the scanner will walk it as the system user.
        MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
        // Also scan common child files if the folder is directly listable.
        paths.forEach { p ->
            try {
                File(p).listFiles()?.map { it.absolutePath }?.toTypedArray()?.let {
                    if (it.isNotEmpty()) MediaScannerConnection.scanFile(context, it, null, null)
                }
            } catch (_: Exception) {}
        }
    }
}
