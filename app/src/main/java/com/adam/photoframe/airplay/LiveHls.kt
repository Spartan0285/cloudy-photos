package com.adam.photoframe.airplay

import android.util.Log
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque
import kotlin.math.ceil

/**
 * A tiny LIVE HLS server for the AirPlay live-canvas: serves a sliding-window `.m3u8` playlist plus the
 * recent `.ts` segments the [TsMuxer] produces, so the Apple TV plays one continuous, never-ending
 * stream (instead of per-slide clips that stall at each loop). The playlist carries NO EXT-X-ENDLIST,
 * so the receiver treats it as live and keeps polling for new segments.
 *
 * Threading: [addSegment] is called from the encoder thread; [playlist] and segment reads happen on
 * per-connection threads. The window is guarded by [lock].
 */
// ~0.5s segments (see CanvasEncoder.SEGMENT_MS): 12 keeps ~6s of history so the receiver can't fall
// off the window and stall, without affecting latency (the live-edge offset is set by segment length).
class LiveHls(private val maxSegments: Int = 12) {

    private class Seg(val index: Int, val bytes: ByteArray, val dur: Double)

    private val lock = Any()
    private val window = ArrayDeque<Seg>()
    private var mediaSeq = 0
    @Volatile private var targetDur = 1
    @Volatile private var segmentsSeen = 0

    @Volatile var lastSegmentNs = 0L
        private set
    @Volatile var servedVideo = false
        private set
    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var clients = SessionClients()
    var port = 0; private set

    /** How many segments have been produced since start — the caster waits for a few before queueing. */
    val ready: Int get() = segmentsSeen

    fun start(preferredPort: Int = 8771): Int {
        val s = try { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(preferredPort)) } }
                catch (_: Exception) { ServerSocket(0) }
        lastSegmentNs = 0L
        servedVideo = false
        val session = SessionClients()
        clients = session
        server = s; port = s.localPort; running = true
        Thread({ loop(s, session) }, "airplay-hls").apply { isDaemon = true }.start()
        return port
    }

    fun stop() {
        running = false
        runCatching { server?.close() }
        clients.close()
    }

    /** Add a finished segment; evicts the oldest once the window is full (advancing MEDIA-SEQUENCE). */
    fun addSegment(index: Int, bytes: ByteArray, durationSec: Double) {
        synchronized(lock) {
            window.addLast(Seg(index, bytes, durationSec))
            segmentsSeen++
            while (window.size > maxSegments) { window.removeFirst(); mediaSeq++ }
            val maxDur = window.maxOfOrNull { it.dur } ?: durationSec
            targetDur = ceil(maxDur).toInt().coerceAtLeast(1)
        }
    }

    internal fun playlist(): String {
        val sb = StringBuilder()
        synchronized(lock) {
            sb.append("#EXTM3U\n")
            sb.append("#EXT-X-VERSION:3\n")
            sb.append("#EXT-X-TARGETDURATION:").append(targetDur).append('\n')
            sb.append("#EXT-X-MEDIA-SEQUENCE:").append(mediaSeq).append('\n')
            for (seg in window) {
                sb.append("#EXTINF:").append(String.format(java.util.Locale.US, "%.3f", seg.dur)).append(",\n")
                sb.append("seg").append(seg.index).append(".ts\n")
            }
            // No EXT-X-ENDLIST: this is a live stream.
        }
        return sb.toString()
    }

    private fun segBytes(index: Int): ByteArray? =
        synchronized(lock) { window.firstOrNull { it.index == index }?.bytes }

    private fun loop(s: ServerSocket, session: SessionClients) {
        while (running) {
            val c = try { s.accept() } catch (_: Exception) { break }
            if (!session.add(c)) break
            Thread({ handle(c, session) }, "airplay-hls-conn").apply { isDaemon = true }.start()
        }
    }

    private fun handle(c: Socket, session: SessionClients) {
        try {
            c.soTimeout = 15000
            val inp = c.getInputStream(); val out = c.getOutputStream()
            val reqLine = readLine(inp) ?: return
            val method = reqLine.substringBefore(' ')
            val path = reqLine.substringAfter(' ').substringBefore(' ').substringBefore('?')
            var range: String? = null
            while (true) {
                val l = readLine(inp) ?: break
                if (l.isEmpty()) break
                if (l.startsWith("Range:", true)) range = l.substringAfter(':').trim()
            }

            val body: ByteArray; val ctype: String
            when {
                path.endsWith(".m3u8") -> { body = playlist().toByteArray(Charsets.UTF_8); ctype = "application/vnd.apple.mpegurl" }
                path.matches(Regex(".*seg(\\d+)\\.ts")) -> {
                    val idx = Regex("seg(\\d+)\\.ts").find(path)!!.groupValues[1].toInt()
                    val b = segBytes(idx)
                    if (b == null) { write404(out); Log.w(TAG, "seg $idx gone from window"); return }
                    body = b; ctype = "video/MP2T"
                }
                else -> { write404(out); return }
            }

            // Range support (the TV's player may issue it for .ts).
            val total = body.size
            var start = 0; var end = total - 1; var partial = false
            if (range != null && range.startsWith("bytes=")) {
                val p = range.removePrefix("bytes=").split('-')
                val rs = p.getOrNull(0)?.toIntOrNull() ?: 0
                val re = p.getOrNull(1)?.takeIf { it.isNotBlank() }?.toIntOrNull() ?: (total - 1)
                if (rs in 0..re && rs < total) { start = rs; end = minOf(re, total - 1); partial = true }
            }
            val len = (end - start + 1).coerceAtLeast(0)
            val head = StringBuilder()
            head.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            head.append("Content-Type: ").append(ctype).append("\r\n")
            head.append("Content-Length: ").append(len).append("\r\n")
            head.append("Accept-Ranges: bytes\r\n")
            // Live playlist must never be cached by the receiver.
            if (ctype.endsWith("mpegurl")) head.append("Cache-Control: no-cache, no-store\r\n")
            if (partial) head.append("Content-Range: bytes $start-$end/$total\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.US_ASCII))
            if (method != "HEAD" && len > 0) out.write(body, start, len)
            out.flush()
            if (method == "GET" && ctype == "video/MP2T" && len > 0 && session === clients) {
                lastSegmentNs = System.nanoTime()
                servedVideo = true
            }
        } catch (t: Exception) {
            Log.w(TAG, "hls conn error: ${t.message}")
        } finally { session.release(c) }
    }

    private fun write404(out: java.io.OutputStream) {
        try { out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray(Charsets.US_ASCII)); out.flush() } catch (_: Exception) {}
    }

    private fun readLine(inp: InputStream): String? {
        val b = StringBuilder()
        while (true) {
            val ch = inp.read()
            if (ch < 0) return if (b.isEmpty()) null else b.toString()
            if (ch == 13) continue
            if (ch == 10) return b.toString()
            b.append(ch.toChar())
        }
    }

    companion object { private const val TAG = "AirPlay2" }
}
