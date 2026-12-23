package com.adam.photoframe

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Checks the public GitHub repo's latest Release for a newer APK and, if found, downloads it and
 * launches the system installer (the user taps "Install" once — we can't silently install without
 * device-owner privileges). No private data ever leaves the device; this only reads a public repo.
 *
 * To ship an update: build a release APK, bump versionName, and publish a GitHub Release whose tag
 * is the new version (e.g. "v1.1") with the APK attached as an asset.
 */
object UpdateChecker {

    // Public repo that hosts releases. Owner/name only — nothing secret.
    private const val OWNER = "spartan0285"
    private const val REPO = "cloudy-photos"
    private const val RELEASES_API = "https://api.github.com/repos/$OWNER/$REPO/releases/latest"

    data class Update(val version: String, val apkUrl: String, val notes: String, val sizeBytes: Long = 0L)

    /** Returns an [Update] if the latest release is newer than [currentVersion], else null. */
    suspend fun check(currentVersion: String): Update? = withContext(Dispatchers.IO) {
        try {
            val conn = (URL(RELEASES_API).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000; readTimeout = 8000
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "CloudyPhotos")
            }
            try {
                if (conn.responseCode != 200) return@withContext null
                val text = conn.inputStream.bufferedReader().use { it.readText() }
                val json = JSONObject(text)
                val tag = json.optString("tag_name").removePrefix("v").removePrefix("V").trim()
                if (tag.isEmpty() || !isNewer(tag, currentVersion)) return@withContext null
                val assets = json.optJSONArray("assets") ?: return@withContext null
                var apk: String? = null
                var size = 0L
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    if (a.optString("name").endsWith(".apk", true)) {
                        apk = a.optString("browser_download_url"); size = a.optLong("size"); break
                    }
                }
                apk?.let { Update(tag, it, json.optString("body"), size) }
            } finally { conn.disconnect() }   // also runs if the read throws mid-stream
        } catch (e: Exception) { null }
    }

    /** Downloads the APK to cache; returns the file or null on failure. [onProgress] reports 0..100
     *  (or -1 when the total size is unknown) on a background thread. */
    suspend fun download(ctx: Context, url: String, onProgress: ((Int) -> Unit)? = null): File? = withContext(Dispatchers.IO) {
        try {
            val out = File(ctx.cacheDir, "update.apk")
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000; readTimeout = 60000; instanceFollowRedirects = true
                setRequestProperty("User-Agent", "CloudyPhotos")
            }
            try {
                if (conn.responseCode != 200) return@withContext null
                val total = conn.contentLengthLong
                onProgress?.invoke(0)
                conn.inputStream.use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024); var read = 0L; var n: Int; var lastPct = -1
                        while (input.read(buf).also { n = it } >= 0) {
                            output.write(buf, 0, n); read += n
                            if (total > 0) {
                                val pct = ((read * 100) / total).toInt()
                                if (pct != lastPct) { lastPct = pct; onProgress?.invoke(pct) }
                            } else onProgress?.invoke(-1)
                        }
                    }
                }
                out
            } finally { conn.disconnect() }   // also runs if the stream read throws mid-download
        } catch (e: Exception) { null }
    }

    /** Launches the system package installer for [apk]. User confirms the install. */
    fun install(ctx: Context, apk: File) {
        // Guard FileProvider + startActivity: on a stripped AOSP frame with no package-installer UI
        // (ActivityNotFoundException) or an unmapped provider path (IllegalArgumentException), an
        // uncaught throw here crashes the HOME launcher. Fail soft and leave the badge for a retry.
        try {
            val uri: Uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.updates", apk)
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        } catch (t: Throwable) {
            android.util.Log.w("UpdateChecker", "install prompt failed", t)
        }
    }

    /**
     * Runs [cmd] as root. These cheap frames carry an AOSP-style `su` (syntax `su <uid> <cmd>`);
     * some rooted builds use the Magisk-style `su -c "<cmd>"`. Try both; return stdout+stderr on a
     * clean (exit 0, no permission error) run, else null. Nothing here reaches the network.
     */
    private fun runSu(vararg cmd: String): String? {
        val forms = listOf(
            listOf("su", "0") + cmd,
            listOf("su", "root") + cmd,
            listOf("su", "-c", cmd.joinToString(" "))
        )
        for (full in forms) {
            var p: Process? = null
            try {
                p = ProcessBuilder(full).redirectErrorStream(true).start()
                try { p.outputStream.close() } catch (_: Exception) {}   // we send no stdin
                // Read on a daemon thread so a hung `su` (e.g. waiting on an interactive grant) can't
                // block readText() forever; bound the whole call to 10s.
                val sb = StringBuilder()
                val reader = Thread {
                    try { p!!.inputStream.bufferedReader().forEachLine { sb.append(it).append('\n') } }
                    catch (_: Exception) {}
                }.apply { isDaemon = true; start() }
                if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) { p.destroyForcibly(); continue }
                reader.join(1000)
                val out = sb.toString()
                if (p.exitValue() == 0 && !out.contains("not permitted") && !out.contains("not found") &&
                    !out.contains("invalid uid")) return out
            } catch (_: Exception) { try { p?.destroyForcibly() } catch (_: Exception) {} }
        }
        return null
    }

    /** True if the app can obtain root — i.e. unattended silent installs are possible (the gift). */
    fun rootAvailable(): Boolean = runSu("id")?.contains("uid=0") == true

    /** On a rooted frame, enable the return-to-frame accessibility service with no manual setup, so
     *  its floating Home button works out of the box (these frames have no Home button to escape a
     *  dead-end system screen otherwise). No-op off root. */
    fun enableA11yService(component: String) {
        val cur = (runSu("settings", "get", "secure", "enabled_accessibility_services") ?: "").trim()
        if (!cur.contains(component)) {
            val merged = if (cur.isBlank() || cur == "null") component else "$cur:$component"
            runSu("settings", "put", "secure", "enabled_accessibility_services", merged)
        }
        runSu("settings", "put", "secure", "accessibility_enabled", "1")
    }

    /** Silently installs [apk] via root (`pm install -r`). Returns true on success. */
    fun installSilent(apk: File): Boolean =
        runSu("pm", "install", "-r", apk.absolutePath)?.contains("Success", ignoreCase = true) == true

    /** Compares dotted numeric versions ("1.2" vs "1.10"); non-numeric parts are ignored. */
    fun isNewer(remote: String, current: String): Boolean {
        val r = remote.split(".").map { it.toIntOrNull() ?: 0 }
        val c = current.split(".").map { it.toIntOrNull() ?: 0 }
        val n = maxOf(r.size, c.size)
        for (i in 0 until n) {
            val rv = r.getOrElse(i) { 0 }; val cv = c.getOrElse(i) { 0 }
            if (rv != cv) return rv > cv
        }
        return false
    }
}
