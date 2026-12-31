package com.adam.photoframe

import android.content.Context
import android.util.AtomicFile
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File

/** A missing result is a failed fetch. An empty list is a successful deletion. */
internal class SourcePlaylist(private val entries: Map<String, List<Photo>> = emptyMap()) {
    fun select(keys: List<String>, updates: Map<String, List<Photo>?> = emptyMap()) =
        SourcePlaylist(keys.associateWith { updates[it] ?: entries[it].orEmpty() })

    fun visible(hidden: Set<String>) = entries.values.asSequence().flatten()
        .filterNot { it.id in hidden }.distinctBy { it.id }.toList()

    fun encode(): String = JSONObject().apply {
        entries.forEach { (key, list) -> put(key, PhotoJson.encode(list)) }
    }.toString()

    companion object {
        fun decode(text: String): SourcePlaylist {
            // Old flat caches cannot prove album membership. Rebuild those from configured sources.
            val obj = JSONObject(text)
            return SourcePlaylist(obj.keys().asSequence().associateWith { PhotoJson.decode(obj.getString(it)) })
        }
    }
}

/** One application-wide writer. Waiters share work without cancelling another screen's refresh. */
internal class SharedRefresh<K, V>(private val scope: CoroutineScope) {
    private val lock = Mutex()
    private var flight: Pair<K, Deferred<V>>? = null

    suspend fun run(key: K, fetch: suspend () -> V): V {
        val task = lock.withLock {
            flight?.takeIf { it.first == key && it.second.isActive }?.second
                ?: scope.async { fetch() }.also { flight = key to it }
        }
        return task.await()
    }
}

class PhotoRepository(private val appContext: Context) {
    private val prefs = Prefs(appContext)
    private val file = AtomicFile(File(appContext.filesDir, "playlist_cache.json"))
    private val writer = Mutex()
    private val refresh = SharedRefresh<Pair<Sources, Boolean>, Unit>(CoroutineScope(SupervisorJob() + Dispatchers.IO))
    private var playlist: SourcePlaylist? = null
    @Volatile private var generation = 0L
    internal data class Sources(
        val version: Long, val generation: Long, val folders: List<String>, val links: List<String>
    ) {
        // Even an unparseable saved link means the frame is no longer in demo mode.
        val albums = links.mapNotNull { ICloudSharedAlbum.extractToken(it) }.filter { it.isNotBlank() }.distinct()
        private val albumKeys = albums.map { "album:$it" }
        val keys = folders.map { "local:$it" } + albumKeys
        fun selectedKeys(library: Boolean) = if (library || links.isEmpty()) keys else albumKeys
        fun allowDefaults(library: Boolean) = !library && links.isEmpty() &&
            (folders.isEmpty() || folders == listOf("/sdcard/PhotoFrame"))
    }

    private fun sources() = Sources(prefs.sourceVersion, generation, prefs.localFolders.distinct(), prefs.icloudAlbums)

    private fun read(): SourcePlaylist = playlist ?: run {
        val cache = try {
            val raw = file.readFully().toString(Charsets.UTF_8)
            if (raw.startsWith("[")) {
                // 1.084 had a flat playlist. Only reuse photos whose membership is known.
                val old = PhotoJson.decode(raw).associateBy { it.id }
                val albums = sources().albums.associate { token ->
                    "album:$token" to AlbumCache.load(appContext, token).mapNotNull { old[it.id] }
                }
                SourcePlaylist(albums)
            } else SourcePlaylist.decode(raw)
        } catch (_: Exception) { SourcePlaylist() }
        playlist = cache
        cache
    }

    private fun save(next: SourcePlaylist) {
        playlist = next
        val out = try { file.startWrite() } catch (_: Exception) { return }
        try {
            out.write(next.encode().toByteArray())
            file.finishWrite(out)
        } catch (_: Exception) { file.failWrite(out) }
    }

    suspend fun clear() = withContext(Dispatchers.IO) {
        writer.withLock {
            generation++; completeVersion = null
            playlist = SourcePlaylist()
            file.delete()
        }
    }

    suspend fun loadCache(library: Boolean = false): List<Photo> = withContext(Dispatchers.IO) {
        writer.withLock {
            val selected = read().select(sources().selectedKeys(library))
            val items = selected.visible(if (library) emptySet() else prefs.hiddenPhotos)
            if (library || !prefs.shuffle) items.sortedByDescending { it.dateTaken } else items.shuffled()
        }
    }

    @Volatile private var completeVersion: Long? = null
    fun albumsVerified(version: Long) = completeVersion == version

    suspend fun reload(library: Boolean = false): List<Photo> {
        val config = sources()
        val scanLocal = library || config.links.isEmpty()
        refresh.run(config to scanLocal) {
            val results = mutableMapOf<String, List<Photo>?>()
            if (scanLocal && config.folders.any { it != "*" && File(it).isDirectory }) {
                runCatching { LocalFolderSource.requestScan(appContext, config.folders) }
                delay(800)
            }
            if (scanLocal) for (folder in config.folders) {
                if (config != sources()) return@run
                results["local:$folder"] = LocalFolderSource.scan(appContext, listOf(folder))
            }
            for (token in config.albums) {
                if (config != sources()) return@run
                results["album:$token"] = ICloudSharedAlbum.fetchPlaylist(token)
            }
            writer.withLock {
                if (config == sources()) {
                    save(read().select(config.keys, results))
                    completeVersion = config.version.takeIf {
                        config.links.all { !ICloudSharedAlbum.extractToken(it).isNullOrBlank() } &&
                            config.albums.all { results["album:$it"] != null }
                    }
                }
            }
        }
        val items = loadCache(library)
        if (items.isNotEmpty() || !config.allowDefaults(library)) return items
        val defaults = withContext(Dispatchers.IO) { defaultPhotos() }
        return if (config == sources()) defaults else loadCache(library)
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
        if (current.isEmpty() || current.first().id.startsWith("default:")) return emptyList()
        val known = prefs.knownPhotoIds
        val curIds = current.map { it.id }.toSet()
        val fresh = if (known.isEmpty()) emptyList() else current.filter { it.id !in known }
        prefs.knownPhotoIds = curIds
        return fresh
    }

}
