package com.adam.photoframe.airplay

import android.util.Log
import java.io.InputStream
import java.net.ServerSocket
import java.net.Socket

/**
 * A minimal single-resource HTTP server the Apple TV fetches media from during an AirPlay `/play`.
 * Binds a free port on all interfaces, serves the current bytes at any path, and supports HEAD and
 * Range requests (the TV's video player issues them). [update] swaps the bytes for the next slide.
 */
class MediaServer {
    @Volatile private var bytes: ByteArray = ByteArray(0)
    @Volatile private var contentType: String = "image/jpeg"
    @Volatile private var running = false
    private var server: ServerSocket? = null
    private var clients = SessionClients()
    var port = 0; private set

    fun start(initial: ByteArray, type: String): Int {
        bytes = initial; contentType = type
        // Prefer a fixed port (easy to probe for reachability); fall back to any free port.
        val s = try { ServerSocket().apply { reuseAddress = true; bind(java.net.InetSocketAddress(8770)) } }
                catch (_: Exception) { ServerSocket(0) }
        val session = SessionClients()
        clients = session
        server = s; port = s.localPort; running = true
        Thread({ loop(s, session) }, "airplay-media").apply { isDaemon = true }.start()
        Log.i(TAG, "media server on :$port (${initial.size}B $type)")
        return port
    }

    fun update(newBytes: ByteArray, type: String = contentType) { bytes = newBytes; contentType = type }

    fun stop() {
        running = false
        runCatching { server?.close() }
        clients.close()
    }

    private fun loop(s: ServerSocket, session: SessionClients) {
        while (running) {
            val c = try { s.accept() } catch (_: Exception) { break }
            if (!session.add(c)) break
            Log.i(TAG, "media conn from ${c.inetAddress?.hostAddress}")
            Thread({ handle(c, session) }, "airplay-media-conn").apply { isDaemon = true }.start()
        }
    }

    private fun handle(c: Socket, session: SessionClients) {
        try {
            c.soTimeout = 15000
            val inp = c.getInputStream(); val out = c.getOutputStream()
            val reqLine = readLine(inp) ?: return
            Log.i(TAG, "media req: $reqLine")
            val method = reqLine.substringBefore(' ')
            var range: String? = null
            while (true) {
                val l = readLine(inp) ?: break
                if (l.isEmpty()) break
                if (l.startsWith("Range:", ignoreCase = true)) range = l.substringAfter(':').trim()
            }
            val body = bytes
            val total = body.size
            var start = 0; var end = total - 1; var partial = false
            if (range != null && range.startsWith("bytes=")) {
                val parts = range.removePrefix("bytes=").split('-')
                val rs = parts.getOrNull(0)?.toIntOrNull() ?: 0
                val re = parts.getOrNull(1)?.takeIf { it.isNotBlank() }?.toIntOrNull() ?: (total - 1)
                if (rs in 0..re && rs < total) { start = rs; end = minOf(re, total - 1); partial = true }
            }
            val len = (end - start + 1).coerceAtLeast(0)
            val head = StringBuilder()
            head.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            head.append("Content-Type: $contentType\r\n")
            head.append("Content-Length: $len\r\n")
            head.append("Accept-Ranges: bytes\r\n")
            if (partial) head.append("Content-Range: bytes $start-$end/$total\r\n")
            head.append("Connection: close\r\n\r\n")
            out.write(head.toString().toByteArray(Charsets.US_ASCII))
            if (method != "HEAD" && len > 0) out.write(body, start, len)
            out.flush()
            Log.i(TAG, "served $method ${if (partial) "206 $start-$end" else "200"}/$total")
        } catch (t: Exception) {
            Log.w(TAG, "media conn error: ${t.message}")
        } finally { session.release(c) }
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
