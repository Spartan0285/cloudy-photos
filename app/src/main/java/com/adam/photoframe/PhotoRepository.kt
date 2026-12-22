package com.adam.photoframe

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Merges all configured sources into one playlist. */
class PhotoRepository(private val appContext: Context) {
    private val prefs = Prefs(appContext)

    // Last good playlist, persisted so a 24/7 frame shows photos INSTANTLY on restart instead of
    // waiting out the ~minute-long CloudKit cold fetch. Reactions aren't cached (they refresh on
    // the background reload); everything needed to display and group a slide is.
    private val cacheFile get() = File(appContext.filesDir, "playlist_cache.json")

    @Volatile var photos: List<Photo> = emptyList(); private set
    /** True when [photos] is the bundled stock set (all real sources were empty/unreachable). */
    @Volatile var showingDefaults: Boolean = false; private set

    // Serializes reloads so two can't race on [photos]/[showingDefaults] or interleave cache writes.
    private val reloadMutex = Mutex()

    /** Reload everything from all sources. Safe to call on a background dispatcher. Single-flighted. */
    suspend fun reload(): List<Photo> = withContext(Dispatchers.IO) {
        reloadMutex.withLock {
            LocalFolderSource.requestScan(appContext, prefs.localFolders)
            // give the scanner a moment to index freshly-dropped files
            kotlinx.coroutines.delay(800)
            val all = ArrayList<Photo>()
            all.addAll(LocalFolderSource.scan(appContext, prefs.localFolders))
            for (link in prefs.icloudAlbums) {
                // Photos carry their own reactions (attached per-photo); comments are album-wide and
                // aren't shown on the frame, so one activity pass for reactions is all we need.
                all.addAll(try { ICloudSharedAlbum.fetch(link) } catch (_: Exception) { emptyList() })
            }
            // de-dup by id, then drop any the user hid from the frame
            val seen = HashSet<String>()
            val hidden = prefs.hiddenPhotos
            val unique = all.filter { seen.add(it.id) && !hidden.contains(it.id) }
            val ordered = if (prefs.shuffle) unique.shuffled()
            else unique.sortedByDescending { it.dateTaken }
            if (ordered.isEmpty()) {
                // Everything was empty/unreachable. If we already have REAL photos loaded, keep them
                // (a brief Wi-Fi blip must never swap the family photos for stock images). Only fall
                // back to the bundled defaults on a true cold start with nothing yet.
                if (photos.isNotEmpty() && !showingDefaults) return@withLock photos
                showingDefaults = true
                defaultPhotos().also { photos = it }
            } else {
                showingDefaults = false
                photos = ordered
                saveCache(ordered)
                ordered
            }
        }
    }

    /** Populate [photos] from the last persisted playlist, without any network. Returns the list
     *  (minus anything the user has since hidden), or empty if there's no usable cache. */
    fun loadCache(): List<Photo> {
        if (photos.isNotEmpty()) return photos
        val list = try {
            val f = cacheFile
            if (!f.exists()) return emptyList()
            val arr = JSONArray(f.readText())
            val hidden = prefs.hiddenPhotos
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                if (hidden.contains(id)) return@mapNotNull null
                Photo(
                    id = id,
                    uri = o.optString("uri"),
                    fallbackUri = o.optString("fallbackUri").takeIf { it.isNotEmpty() },
                    width = o.optInt("width"),
                    height = o.optInt("height"),
                    dateTaken = o.optLong("dateTaken"),
                    caption = o.optString("caption").takeIf { it.isNotEmpty() },
                    source = o.optString("source"),
                    isVideo = o.optBoolean("isVideo"),
                    videoUrl = o.optString("videoUrl").takeIf { it.isNotEmpty() }
                )
            }
        } catch (_: Exception) { emptyList() }
        if (list.isNotEmpty()) { photos = list; showingDefaults = false }
        return list
    }

    private fun saveCache(list: List<Photo>) {
        try {
            val arr = JSONArray()
            for (p in list) {
                arr.put(JSONObject().apply {
                    put("id", p.id); put("uri", p.uri)
                    p.fallbackUri?.let { put("fallbackUri", it) }
                    put("width", p.width); put("height", p.height)
                    put("dateTaken", p.dateTaken)
                    p.caption?.let { put("caption", it) }
                    put("source", p.source)
                    put("isVideo", p.isVideo)
                    p.videoUrl?.let { put("videoUrl", it) }
                })
            }
            // Atomic write: a crash/concurrent write mid-writeText would leave truncated JSON. Write a
            // temp file, then rename into place.
            val f = cacheFile
            val tmp = File(f.parentFile, "${f.name}.tmp")
            tmp.writeText(arr.toString())
            if (!tmp.renameTo(f)) { tmp.copyTo(f, overwrite = true); tmp.delete() }
        } catch (_: Exception) { /* cache is best-effort */ }
    }

    /** Bundled Pexels landscapes shown until the user adds their own photos/albums. */
    private fun defaultPhotos(): List<Photo> {
        return try {
            (appContext.assets.list("defaults") ?: emptyArray())
                .filter { it.endsWith(".jpg", true) || it.endsWith(".jpeg", true) }
                .sorted()
                .map { name ->
                    Photo(
                        id = "default:$name",
                        uri = "file:///android_asset/defaults/$name",
                        source = "Default"
                    )
                }
        } catch (e: Exception) { emptyList() }
    }

    /**
     * Returns photos that are new since the last time we recorded what the frame had seen,
     * and updates that record. Empty on first run (everything would be "new") and while the
     * stock defaults are showing, so the new-photo banner only fires for real arrivals.
     */
    fun detectNewPhotos(current: List<Photo>): List<Photo> {
        if (showingDefaults || current.isEmpty()) return emptyList()
        val known = prefs.knownPhotoIds
        val curIds = current.map { it.id }.toSet()
        val fresh = if (known.isEmpty()) emptyList() else current.filter { it.id !in known }
        prefs.knownPhotoIds = curIds
        return fresh
    }

}
