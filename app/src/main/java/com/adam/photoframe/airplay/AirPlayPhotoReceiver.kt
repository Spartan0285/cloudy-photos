package com.adam.photoframe.airplay

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.provider.Settings
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A pure-Kotlin AirPlay **photo** receiver — no NDK, no FairPlay, no H.264. The frame advertises
 * itself over mDNS as a *legacy AirPlay-1 photo receiver* and runs a tiny embedded HTTP server; when
 * an iPhone/iPad/Mac "AirPlays" a still to it, iOS issues a plain `PUT /photo` with the raw JPEG,
 * which we hand to [AirPlayReceiver.Listener.onPhotoReceived].
 *
 * ### Why this can work in pure Kotlin (the research-doc §2 "NDK port" is the wrong reference)
 * UxPlay/RPiPlay are *mirroring* receivers and don't implement `PUT /photo` at all — mirroring needs
 * the FairPlay/AirPlay-2 handshake + an H.264 decode path, which is the hard, native effort. The
 * **photo** API is the old AirPlay-1 path documented in the openairplay spec: a raw-JPEG HTTP PUT,
 * historically unauthenticated on the LAN. Nothing here needs crypto.
 *
 * ### The one real bet (verify on-device, see docs/airplay-research.md §9)
 * Whether a *modern* iPhone still uses the simple `PUT /photo` path, or instead forces an AirPlay-2
 * pairing + FairPlay handshake, is decided entirely by **what we advertise**. We therefore advertise
 * as an ancient `AppleTV2,1` (srcvers 130.14) with a legacy `features` bitfield and `pw=0`, to coax
 * iOS down the un-paired photo path. If iOS instead hits `/pair-setup` / `/pair-verify` / `/fp-setup`
 * (all logged), the simple path is unavailable on that iOS and the larger AirPlay-2 effort is needed.
 * Every request is logged (tag [TAG]) so a device test tells us exactly which path iOS chose.
 *
 * ### Safety
 * The app is the device HOME launcher, so **no receiver failure may escape** — every socket/NSD call
 * is wrapped; errors are logged and surfaced via [AirPlayReceiver.Listener.onError], never thrown.
 */
internal class AirPlayPhotoReceiver(
    private val appContext: Context,
) : AirPlayReceiver {

    private var listener: AirPlayReceiver.Listener? = null
    override var state: AirPlayReceiver.State = AirPlayReceiver.State.STOPPED
        private set

    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private var multicastLock: WifiManager.MulticastLock? = null
    private var regListener: NsdManager.RegistrationListener? = null
    private var server: ServerSocket? = null
    @Volatile private var running = false
    /** Open client connections, so [stop] can tear reverse-channel sockets down. */
    private val conns = CopyOnWriteArrayList<Socket>()

    override fun start(
        displayName: String,
        features: Set<AirPlayReceiver.Feature>,
        listener: AirPlayReceiver.Listener?,
    ) {
        if (running) return
        this.listener = listener
        running = true
        try {
            acquireMulticastLock()
            val port = startHttpServer()
            registerService(displayName, port)
            transition(AirPlayReceiver.State.ADVERTISING)
            Log.i(TAG, "receiver up: \"$displayName\" on :$port features=$FEATURES model=$MODEL")
        } catch (t: Throwable) {
            // Never let a launcher-process receiver bring the frame down.
            Log.w(TAG, "start failed", t)
            safeStop()
            transition(AirPlayReceiver.State.ERROR)
            listener?.onError("AirPlay receiver failed to start: ${t.message}")
        }
    }

    override fun stop() {
        safeStop()
        listener = null
        transition(AirPlayReceiver.State.STOPPED)
    }

    private fun safeStop() {
        running = false
        try { regListener?.let { nsd.unregisterService(it) } } catch (t: Throwable) { Log.w(TAG, "unregister: ${t.message}") }
        regListener = null
        for (c in conns) try { c.close() } catch (_: Throwable) {}
        conns.clear()
        try { server?.close() } catch (_: Throwable) {}
        server = null
        try { multicastLock?.takeIf { it.isHeld }?.release() } catch (t: Throwable) { Log.w(TAG, "lock release: ${t.message}") }
        multicastLock = null
    }

    // ---------------- mDNS advertising ----------------

    private fun acquireMulticastLock() {
        // Advertising replies ride multicast too; some OEM Wi-Fi stacks (this frame's included) drop
        // it without a held MulticastLock. Mirrors AirPlayDiscovery; needs CHANGE_WIFI_MULTICAST_STATE.
        multicastLock = wifi?.createMulticastLock("cloudy-airplay-rx")?.apply {
            setReferenceCounted(false)
            acquire()
        }
    }

    private fun registerService(displayName: String, port: Int) {
        val info = NsdServiceInfo().apply {
            serviceName = displayName
            serviceType = SERVICE_TYPE
            setPort(port)
            // Legacy AirPlay-1 TXT. Values chosen to present an un-paired, photo-capable receiver so
            // iOS uses the plain PUT /photo path (see the class doc). Tunable in one place on-device.
            setAttr("deviceid", deviceId())
            setAttr("features", FEATURES)
            setAttr("model", MODEL)
            setAttr("srcvers", SRCVERS)
            setAttr("protovers", "1.0")
            setAttr("flags", "0x4")      // status flags; 0x4 ~= "problem detecting hardware" cleared / ready
            setAttr("vv", "2")
            setAttr("pw", "false")       // no password → no digest-auth challenge
            setAttr("rhd", "5.6.0.0")
        }
        val rl = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "NSD registered as \"${info.serviceName}\" ($SERVICE_TYPE)")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD registration failed ($errorCode)")
                listener?.onError("mDNS registration failed ($errorCode)")
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) { Log.i(TAG, "NSD unregistered") }
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "NSD unregister failed ($errorCode)")
            }
        }
        regListener = rl
        nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, rl)
    }

    private fun NsdServiceInfo.setAttr(key: String, value: String) {
        try { setAttribute(key, value) } catch (t: Throwable) { Log.w(TAG, "txt $key: ${t.message}") }
    }

    /** Stable MAC-format id derived from ANDROID_ID (AirPlay keys on this to track the receiver). */
    private fun deviceId(): String {
        val raw = try {
            Settings.Secure.getString(appContext.contentResolver, Settings.Secure.ANDROID_ID)
        } catch (_: Throwable) { null } ?: "cloudyframe0001"
        val bytes = raw.toByteArray(Charsets.UTF_8)
        // Fold into 6 bytes; set the locally-administered bit, clear multicast, for a valid unicast MAC.
        val mac = ByteArray(6)
        for (i in bytes.indices) mac[i % 6] = (mac[i % 6].toInt() xor bytes[i].toInt()).toByte()
        mac[0] = ((mac[0].toInt() and 0xFE) or 0x02).toByte()
        return mac.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
    }

    // ---------------- Embedded HTTP server ----------------

    private fun startHttpServer(): Int {
        // AirPlay's conventional port is 7000; fall back to any free port if it's taken.
        val s = try {
            ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(AIRPLAY_PORT)) }
        } catch (_: Throwable) {
            ServerSocket(0)
        }
        server = s
        val port = s.localPort
        Thread({ acceptLoop(s) }, "airplay-rx-accept").apply { isDaemon = true }.start()
        return port
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val c = try { s.accept() } catch (_: Throwable) { break }
            conns.add(c)
            Thread({
                try { handleConnection(c) }
                catch (t: Throwable) { Log.w(TAG, "conn error: ${t.message}") }
                finally { conns.remove(c); try { c.close() } catch (_: Throwable) {} }
            }, "airplay-rx-conn").apply { isDaemon = true }.start()
        }
    }

    /** Handle one (possibly persistent/keep-alive) HTTP connection. */
    private fun handleConnection(c: Socket) {
        c.soTimeout = SOCKET_TIMEOUT_MS
        val inp = c.getInputStream()
        val out = c.getOutputStream()
        val peer = c.inetAddress?.hostAddress
        while (running && !c.isClosed) {
            val requestLine = readAsciiLine(inp) ?: return   // EOF → client hung up
            if (requestLine.isEmpty()) continue
            val parts = requestLine.split(' ')
            if (parts.size < 2) return
            val method = parts[0]
            val path = parts[1]

            val headers = LinkedHashMap<String, String>()
            while (true) {
                val h = readAsciiLine(inp) ?: break
                if (h.isEmpty()) break
                val idx = h.indexOf(':')
                if (idx > 0) headers[h.substring(0, idx).trim().lowercase()] = h.substring(idx + 1).trim()
            }
            val contentLength = headers["content-length"]?.toIntOrNull() ?: 0
            val body = if (contentLength > 0) readBody(inp, contentLength) else ByteArray(0)

            Log.i(TAG, "<= $method $path  from $peer  ct=${headers["content-type"]} len=$contentLength" +
                (headers["x-apple-session-id"]?.let { "  session=$it" } ?: ""))

            val keepOpen = dispatch(method, path, headers, body, out)
            if (!keepOpen) return
        }
    }

    /** @return true to keep the connection open for another request, false to close it. */
    private fun dispatch(
        method: String,
        rawPath: String,
        headers: Map<String, String>,
        body: ByteArray,
        out: OutputStream,
    ): Boolean {
        val path = rawPath.substringBefore('?')
        return when {
            // The one that matters: a still was sent to us.
            method == "PUT" && path == "/photo" -> {
                if (body.isNotEmpty()) {
                    Log.i(TAG, "PHOTO received: ${body.size} bytes")
                    try { listener?.onPhotoReceived(body) } catch (t: Throwable) { Log.w(TAG, "onPhotoReceived threw: ${t.message}") }
                } else {
                    Log.w(TAG, "PUT /photo with empty body")
                }
                writeStatus(out, 200)
                true
            }

            // Capability probes. Legacy senders use /server-info (XML plist); newer ones /info (bplist).
            method == "GET" && path == "/server-info" -> {
                writeBody(out, 200, "text/x-apple-plist+xml", serverInfoXml().toByteArray(Charsets.UTF_8))
                true
            }
            path == "/info" -> {
                writeBody(out, 200, "application/x-apple-binary-plist", infoBplist())
                true
            }

            // Session teardown / playback control — benign acks keep iOS happy.
            method == "POST" && path == "/stop" -> {
                try { listener?.onSessionEnded() } catch (_: Throwable) {}
                writeStatus(out, 200); true
            }
            method == "POST" && (path == "/play" || path == "/rate" || path == "/scrub" ||
                path == "/photo-stop" || path == "/setProperty" || path == "/action") -> {
                writeStatus(out, 200); true
            }
            method == "GET" && path == "/playback-info" -> {
                writeBody(out, 200, "text/x-apple-plist+xml", playbackInfoXml().toByteArray(Charsets.UTF_8)); true
            }
            method == "OPTIONS" -> {
                writeStatus(out, 200, extra = "Public: GET, POST, PUT, OPTIONS\r\n"); true
            }

            // Reverse event channel (PTTH/1.0): server→client push. We never push for photos, but iOS
            // opens it; accept the upgrade and keep the socket for the session.
            method == "POST" && path == "/reverse" -> {
                writeRaw(out, "HTTP/1.1 101 Switching Protocols\r\nUpgrade: PTTH/1.0\r\nConnection: Upgrade\r\n\r\n")
                Log.i(TAG, "reverse channel upgraded (PTTH/1.0)")
                true
            }

            // If iOS reaches for these, it chose the AirPlay-2 path and the simple photo path is NOT
            // available on this iOS without a full pairing/FairPlay implementation. Logged loudly so a
            // device test is conclusive. We reject so iOS fails fast rather than hanging.
            path == "/pair-setup" || path == "/pair-verify" || path == "/fp-setup" ||
                path == "/fp-setup2" || path == "/auth-setup" || path == "/pair-pin-start" -> {
                Log.w(TAG, "!! iOS requested AirPlay-2 handshake endpoint: $method $path " +
                    "(len=${body.size}) — simple photo path unavailable; see docs/airplay-research.md §9")
                writeStatus(out, 403)
                true
            }

            else -> {
                Log.i(TAG, "unhandled: $method $path -> 404")
                writeStatus(out, 404)
                true
            }
        }
    }

    // ---------------- Response plists ----------------

    private fun serverInfoXml(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0">
        <dict>
        <key>deviceid</key><string>${deviceId()}</string>
        <key>features</key><integer>${FEATURES_INT}</integer>
        <key>model</key><string>$MODEL</string>
        <key>protovers</key><string>1.0</string>
        <key>srcvers</key><string>$SRCVERS</string>
        </dict>
        </plist>
    """.trimIndent()

    private fun infoBplist(): ByteArray = try {
        BPlist.encode(linkedMapOf<Any?, Any?>(
            "deviceid" to deviceId(),
            "features" to FEATURES_INT.toLong(),
            "model" to MODEL,
            "protovers" to "1.0",
            "srcvers" to SRCVERS,
            "statusFlags" to 4L,
            "name" to "Cloudy Photos",
        ))
    } catch (t: Throwable) { Log.w(TAG, "infoBplist: ${t.message}"); ByteArray(0) }

    private fun playbackInfoXml(): String = """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        <plist version="1.0">
        <dict>
        <key>readyToPlay</key><false/>
        <key>playbackBufferEmpty</key><true/>
        </dict>
        </plist>
    """.trimIndent()

    // ---------------- Low-level HTTP I/O (binary-safe) ----------------

    private fun writeStatus(out: OutputStream, code: Int, extra: String = "") {
        writeRaw(out, "HTTP/1.1 ${statusText(code)}\r\n${extra}Content-Length: 0\r\n\r\n")
    }

    private fun writeBody(out: OutputStream, code: Int, contentType: String, body: ByteArray) {
        val head = "HTTP/1.1 ${statusText(code)}\r\nContent-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n\r\n"
        synchronized(out) {
            out.write(head.toByteArray(Charsets.US_ASCII))
            if (body.isNotEmpty()) out.write(body)
            out.flush()
        }
    }

    private fun writeRaw(out: OutputStream, s: String) {
        synchronized(out) { out.write(s.toByteArray(Charsets.US_ASCII)); out.flush() }
    }

    private fun statusText(code: Int): String = when (code) {
        200 -> "200 OK"; 400 -> "400 Bad Request"; 403 -> "403 Forbidden"
        404 -> "404 Not Found"; 501 -> "501 Not Implemented"; else -> "$code Status"
    }

    /** Read one CRLF/LF-terminated ASCII line (header/request line). Returns null at EOF. */
    private fun readAsciiLine(inp: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val ch = inp.read()
            if (ch < 0) return if (sb.isEmpty()) null else sb.toString()
            if (ch == 13) continue       // CR
            if (ch == 10) return sb.toString()  // LF ends the line
            sb.append(ch.toChar())
        }
    }

    /** Read exactly [length] raw bytes (the request body) — binary-safe for JPEG. */
    private fun readBody(inp: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = inp.read(buf, read, length - read)
            if (n < 0) break
            read += n
        }
        return if (read == length) buf else buf.copyOf(read)
    }

    private fun transition(next: AirPlayReceiver.State) {
        state = next
        try { listener?.onStateChanged(next) } catch (_: Throwable) {}
    }

    companion object {
        private const val TAG = "AirPlayRx"
        private const val SERVICE_TYPE = "_airplay._tcp"
        private const val AIRPLAY_PORT = 7000
        private const val SOCKET_TIMEOUT_MS = 30_000

        // ---- Legacy-receiver advertisement (the on-device tuning knobs; see class doc & §9) ----
        // Present as an ancient AppleTV2,1 so modern iOS uses the un-paired PUT /photo path. The
        // features bitfield advertises photo-ish legacy capability WITHOUT the FairPlay/AirPlay-2 bits
        // that would trigger a pairing handshake: Video(0x1) Photo(0x2) Slideshow(0x20)
        // PhotoCaching(0x2000) = 0x2023. If a device test shows iOS still demands pairing, this and
        // MODEL/SRCVERS are where to experiment.
        private const val FEATURES = "0x2023"
        private const val FEATURES_INT = 0x2023
        private const val MODEL = "AppleTV2,1"
        private const val SRCVERS = "130.14"
    }
}
