package com.adam.photoframe

import android.content.Context
import android.graphics.BitmapFactory
import android.os.Environment
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/** App-private, unscaled shared-album media. Only the current playlist can select a file. */
internal object OfflinePhotos {
    private val writer = Mutex()
    private const val RESERVE = 300L * 1024 * 1024
    private val hex = "0123456789abcdef"

    fun directory(ctx: Context): File? = runCatching {
        ctx.getExternalFilesDirs(null).filterNotNull().firstOrNull {
            Environment.isExternalStorageRemovable(it) &&
                Environment.getExternalStorageState(it) == Environment.MEDIA_MOUNTED && it.canWrite()
        }?.let { File(it, "shared_stills") }
    }.getOrNull()

    fun name(id: String): String = buildString {
        for (byte in MessageDigest.getInstance("SHA-256").digest(id.toByteArray())) {
            append(hex[byte.toInt() ushr 4 and 15])
            append(hex[byte.toInt() and 15])
        }
        append(".photo")
    }

    fun fileName(p: Photo): String {
        val key = p.cacheId
        return if (p.isVideo) name(key).removeSuffix(".photo") + ".mp4" else name(key)
    }

    fun video(ctx: Context, p: Photo): File? =
        if (!p.isVideo || !p.id.startsWith("icloud:")) null
        else directory(ctx)?.let { File(it, fileName(p)).takeIf { f -> f.length() > 0 } }

    suspend fun reject(file: File) = withContext(Dispatchers.IO) {
        writer.withLock { file.delete() }
    }

    fun local(ctx: Context, photo: Photo): File? {
        if (photo.isVideo || !photo.id.startsWith("icloud:")) return null
        return directory(ctx)?.let { dir ->
            File(dir, fileName(photo)).takeIf { it.length() > 0 }
                ?: File(dir, name(photo.id)).takeIf { it.length() > 0 }
         }
    }

    suspend fun clear(ctx: Context) = writer.withLock {
        directory(ctx)?.listFiles()?.forEach { it.delete() }
        Prefs(ctx).cardSync = 0L
    }

    /** One transfer at a time, outside the rendering thread. Recheck for a late-mounted card. */
    suspend fun sync(ctx: Context, photos: List<Photo>, revision: Long, verified: Boolean) = withContext(Dispatchers.IO) {
        val prefs = Prefs(ctx)
        val media = photos.asSequence().filter { it.id.startsWith("icloud:") && (!it.isVideo || it.videoUrl != null) }
            .sortedBy { it.isVideo }
        val wanted = media.associateBy { fileName(it) }
        while (isActive && prefs.sourceVersion == revision) {
            val dir = directory(ctx)
            if (dir != null) {
                writer.withLock {
                    if (prefs.sourceVersion != revision) return@withLock
                    if (!dir.isDirectory && !dir.mkdirs()) return@withLock
                    // Never infer membership from a boot cache or partial network result.
                    val existing = dir.listFiles().orEmpty()
                    val complete = wanted.keys.all { File(dir, it).length() > 0 }
                    existing.forEach { f ->
                        if (f.name.endsWith(".part") ||
                            ((verified && complete || prefs.icloudAlbums.isEmpty()) && f.name !in wanted)) f.delete()
                    }
                }
                var failures = 0
                // Advance past failures so expired or unsupported files cannot starve the queue.
                for ((fileName, photo) in wanted) {
                    ensureActive()
                    if (prefs.sourceVersion != revision) break
                    val file = File(dir, fileName)
                    if (file.length() > 0) continue
                    if (dir.usableSpace <= RESERVE) break
                    try {
                        writer.withLock {
                            if (prefs.sourceVersion == revision && file.length() == 0L)
                                save(if (photo.isVideo) photo.videoUrl!! else photo.uri, file)
                        }
                        failures = 0
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        if (++failures >= 3) {
                            delay(15_000)
                            failures = 0
                        }
                    }
                    delay(200)
                }
            }
            if (dir != null && verified && prefs.sourceVersion == revision && wanted.keys.all { File(dir,it).length() > 0 }) {
                writer.withLock {
                    if (prefs.sourceVersion == revision) {
                        dir.listFiles()?.forEach { if (it.name !in wanted) it.delete() }
                        if (wanted.isNotEmpty()) prefs.cardSync = System.currentTimeMillis()
                    }
                }
            }
            delay(if (dir == null) 30_000L else 5 * 60_000L)
        }
    }

    private suspend fun save(uri: String, dest: File) {
        val url = URL(uri)
        require(url.protocol == "https")
        val conn = url.openConnection() as HttpURLConnection
        val part = File(dest.parentFile, dest.name + ".part")
        try {
            conn.connectTimeout = 8000
            conn.readTimeout = 12000
            conn.setRequestProperty("Accept-Encoding", "identity")
            check(conn.responseCode == 200)
            val length = conn.contentLengthLong
            val room = dest.parentFile!!.usableSpace - RESERVE
            check(room > 0 && length <= room)
            conn.inputStream.use { input ->
                part.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    var total = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        check(total <= room)
                        output.write(buffer, 0, n)
                    }
                    check(total > 0 && (length < 0 || total == length))
                }
            }
            if (dest.extension == "mp4") {
                val inspector = android.media.MediaMetadataRetriever()
                try {
                    inspector.setDataSource(part.absolutePath)
                    check(inspector.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes")
                } finally { inspector.release() }
            } else {
                val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(part.absolutePath, info)
                check(info.outWidth > 0 && info.outHeight > 0)
            }
            currentCoroutineContext().ensureActive()
            check(part.renameTo(dest))
        } finally {
            conn.disconnect()
            part.delete()
        }
    }
}
