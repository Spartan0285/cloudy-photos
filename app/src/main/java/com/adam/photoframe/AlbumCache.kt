package com.adam.photoframe

import android.content.Context
import java.io.File

/**
 * Persists the photo LIST of each shared album (one JSON file per album token), so opening an album
 * shows its grid instantly from the last saved list — filled by local thumbnails ([ThumbStore]) —
 * instead of blocking 10–20s on an iCloud fetch. The list is refreshed from the network in the
 * background on every open, so new photos and fresh URLs catch up within a moment.
 */
object AlbumCache {

    private fun dir(ctx: Context) = File(ctx.filesDir, "albums").apply { if (!exists()) mkdirs() }
    private fun file(ctx: Context, token: String) =
        File(dir(ctx), token.replace(Regex("[^A-Za-z0-9]"), "_") + ".json")

    fun load(ctx: Context, token: String): List<Photo> = try {
        file(ctx, token).takeIf { it.exists() }?.readText()?.let { PhotoJson.decode(it) } ?: emptyList()
    } catch (_: Throwable) { emptyList() }

    fun save(ctx: Context, token: String, list: List<Photo>) {
        try { file(ctx, token).writeText(PhotoJson.encode(list)) } catch (_: Throwable) {}
    }

    /** Delete every cached album list (e.g. to force a re-fetch after the photo metadata format changes). */
    fun clearAll(ctx: Context) {
        try { dir(ctx).listFiles()?.forEach { it.delete() } } catch (_: Throwable) {}
    }
}
