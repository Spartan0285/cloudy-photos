package com.adam.photoframe

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Calendar

/** Merges all configured sources into one playlist and builds Memory cards. */
class PhotoRepository(private val appContext: Context) {
    private val prefs = Prefs(appContext)

    @Volatile var photos: List<Photo> = emptyList(); private set
    /** True when [photos] is the bundled stock set (all real sources were empty/unreachable). */
    @Volatile var showingDefaults: Boolean = false; private set

    /** Reload everything from all sources. Safe to call on a background dispatcher. */
    suspend fun reload(): List<Photo> = withContext(Dispatchers.IO) {
        LocalFolderSource.requestScan(appContext, prefs.localFolders)
        // give the scanner a moment to index freshly-dropped files
        kotlinx.coroutines.delay(800)
        val all = ArrayList<Photo>()
        all.addAll(LocalFolderSource.scan(appContext, prefs.localFolders))
        for (link in prefs.icloudAlbums) {
            all.addAll(ICloudSharedAlbum.fetch(link))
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
            if (photos.isNotEmpty() && !showingDefaults) return@withContext photos
            showingDefaults = true
            defaultPhotos().also { photos = it }
        } else {
            showingDefaults = false
            photos = ordered
            ordered
        }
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

    /** Build an occasional "Memories" card from the current set, Apple-style. */
    fun buildMemory(): MemoryCard? {
        if (!prefs.showMemories) return null
        val dated = photos.filter { it.dateTaken > 0 }
        if (dated.size < 4) return null
        val cal = Calendar.getInstance()
        val now = cal.clone() as Calendar
        val thisMonth = now.get(Calendar.MONTH)
        val thisDay = now.get(Calendar.DAY_OF_YEAR)

        // "On This Day" — photos from the same calendar day in a past year.
        val onThisDay = dated.filter {
            cal.timeInMillis = it.dateTaken
            val sameDay = cal.get(Calendar.DAY_OF_YEAR) == thisDay
            val pastYear = cal.get(Calendar.YEAR) < now.get(Calendar.YEAR)
            sameDay && pastYear
        }
        if (onThisDay.size >= 3) {
            cal.timeInMillis = onThisDay.first().dateTaken
            val years = now.get(Calendar.YEAR) - cal.get(Calendar.YEAR)
            return MemoryCard(
                "On This Day",
                if (years == 1) "1 year ago" else "$years years ago",
                onThisDay.random()
            )
        }

        // Otherwise a month throwback.
        val monthPhotos = dated.filter {
            cal.timeInMillis = it.dateTaken
            cal.get(Calendar.MONTH) == thisMonth && cal.get(Calendar.YEAR) < now.get(Calendar.YEAR)
        }
        if (monthPhotos.size >= 4) {
            cal.timeInMillis = monthPhotos.first().dateTaken
            val monthName = MONTHS[cal.get(Calendar.MONTH)]
            return MemoryCard(monthName, "${cal.get(Calendar.YEAR)}", monthPhotos.random())
        }
        return null
    }

    companion object {
        private val MONTHS = arrayOf(
            "January", "February", "March", "April", "May", "June",
            "July", "August", "September", "October", "November", "December"
        )
    }
}
