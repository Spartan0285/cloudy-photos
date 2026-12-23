package com.adam.photoframe.airplay

import android.util.Log
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket

/**
 * The AirPlay-2 event channel: a SECOND encrypted TCP connection the sender opens to the port the
 * receiver returned from SETUP. The receiver sends small RTSP-style requests on it; the sender's only
 * job is to answer each with `200 OK` (Content-Length 0). Its ChaCha20 keys are derived from the same
 * pair-verify secret but with the `Events-Salt` info strings, and the read/write direction is reversed
 * vs. the control channel (the sender encrypts with the "Read" key, decrypts with the "Write" key).
 */
class AirPlay2EventChannel(
    private val host: String,
    private val port: Int,
    encKey: ByteArray,
    decKey: ByteArray,
    private val onEvent: ((Map<*, *>) -> Unit)? = null,
) {
    private val cipher = AirPlayCipher(encKey, decKey)
    private var socket: Socket? = null
    @Volatile private var running = false
    private var acc = ByteArray(0)

    fun start(): Boolean {
        var attempt = 0
        while (attempt < 5) {
            try {
                val s = Socket()
                s.connect(InetSocketAddress(host, port), 4000)
                s.tcpNoDelay = true
                socket = s; running = true
                Thread({ loop() }, "airplay-event").apply { isDaemon = true }.start()
                Log.i(TAG, "event channel connected :$port")
                return true
            } catch (t: Throwable) {
                attempt++
                Log.w(TAG, "event connect retry $attempt: ${t.message}")
                try { Thread.sleep(1000) } catch (_: InterruptedException) {}
            }
        }
        return false
    }

    fun stop() { running = false; try { socket?.close() } catch (_: Exception) {} }

    private fun loop() {
        try {
            val inp = socket!!.getInputStream()
            while (running) {
                val lenLe = readFully(inp, 2) ?: break
                val len = (lenLe[0].toInt() and 0xFF) or ((lenLe[1].toInt() and 0xFF) shl 8)
                val bodyTag = readFully(inp, len + 16) ?: break
                acc += cipher.decryptFrame(lenLe, bodyTag)
                drain()
            }
        } catch (t: Throwable) { if (running) Log.w(TAG, "event loop ended: ${t.message}") }
    }

    private fun drain() {
        while (true) {
            val he = headerEnd(acc); if (he < 0) return
            val lines = String(acc, 0, he, Charsets.ISO_8859_1).split("\r\n")
            val first = lines.firstOrNull()?.split(" ") ?: return
            val proto = if (first.size >= 3) first.last() else "RTSP/1.0"
            var contentLen = 0; var cseq: String? = null
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':'); if (idx <= 0) continue
                val k = lines[i].substring(0, idx).trim(); val v = lines[i].substring(idx + 1).trim()
                if (k.equals("Content-Length", true)) contentLen = v.toIntOrNull() ?: 0
                if (k.equals("CSeq", true)) cseq = v
            }
            val total = he + 4 + contentLen
            if (acc.size < total) return
            val body = if (contentLen > 0) acc.copyOfRange(he + 4, he + 4 + contentLen) else ByteArray(0)
            Log.i(TAG, "event <= ${lines.firstOrNull()} (${contentLen}B) ${describe(body)}")
            innerEvent(body)?.let { ev -> try { onEvent?.invoke(ev) } catch (_: Throwable) {} }
            acc = acc.copyOfRange(total, acc.size)
            reply(proto, cseq)
        }
    }

    private fun reply(proto: String, cseq: String?) {
        val sb = StringBuilder("$proto 200 OK\r\nContent-Length: 0\r\nAudio-Latency: 0\r\n")
        if (cseq != null) sb.append("CSeq: $cseq\r\n")
        sb.append("\r\n")
        try {
            val out = socket!!.getOutputStream()
            out.write(cipher.encryptFrame(sb.toString().toByteArray(Charsets.ISO_8859_1)))
            out.flush()
        } catch (t: Throwable) { Log.w(TAG, "event reply failed: ${t.message}") }
    }

    private fun readFully(inp: InputStream, n: Int): ByteArray? {
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = inp.read(b, off, n - off); if (r < 0) return null; off += r }
        return b
    }
    /** Decode an event body to its inner event dict (unwrapping {params:{data:…}} when present). */
    private fun innerEvent(b: ByteArray): Map<*, *>? {
        if (b.isEmpty()) return null
        val outer = (try { BPlist.decode(b) } catch (_: Throwable) { null }) as? Map<*, *> ?: return null
        val data = ((outer["params"] as? Map<*, *>)?.get("data")) as? ByteArray
        if (data != null) return (try { BPlist.decode(data) } catch (_: Throwable) { null }) as? Map<*, *>
        return outer
    }

    private fun describe(b: ByteArray): String {
        if (b.isEmpty()) return ""
        val plist = try { BPlist.decode(b) } catch (_: Throwable) { null }
        if (plist != null) {
            // Events arrive wrapped as {params:{data:<inner binary plist bytes>}} — unwrap the inner event.
            val data = ((plist as? Map<*, *>)?.get("params") as? Map<*, *>)?.get("data") as? ByteArray
            if (data != null) (try { BPlist.decode(data) } catch (_: Throwable) { null })?.let { return "event=$it" }
            return "plist=$plist"
        }
        val sb = StringBuilder()
        for (i in 0 until minOf(b.size, 400)) { val c = b[i].toInt(); sb.append(if (c in 32..126) c.toChar() else '.') }
        return "text=$sb"
    }
    private fun headerEnd(d: ByteArray): Int {
        var i = 0
        while (i + 3 < d.size) {
            if (d[i] == 13.toByte() && d[i + 1] == 10.toByte() && d[i + 2] == 13.toByte() && d[i + 3] == 10.toByte()) return i
            i++
        }
        return -1
    }

    companion object { private const val TAG = "AirPlay2" }
}
