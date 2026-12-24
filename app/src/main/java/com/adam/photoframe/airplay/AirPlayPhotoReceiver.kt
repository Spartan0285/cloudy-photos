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
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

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
    /** The client's long-term Ed25519 public key from the last pair-setup, reused in pair-verify
     *  step 0 if that step's body omits it. */
    @Volatile private var lastClientEdPub: ByteArray? = null

    /** Per-connection pair-verify state: the AES-CTR cipher (its keystream must continue across the
     *  two pair-verify requests on one connection) plus the two X25519 public keys for signature
     *  verification in step 0. */
    private class RxConn {
        var pvCipher: Cipher? = null
        var ourCurvePub: ByteArray? = null
        var clientCurvePub: ByteArray? = null
        var clientEdPub: ByteArray? = null
        /** Set once pair-verify step 0 succeeds — for diagnosing what iOS does next. */
        var verified = false
    }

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
            // TXT chosen to make a modern iPhone LIST the frame in its AirPlay picker. Bug finding:
            // a bare legacy record (features=0x2023, no pk/pi, srcvers 130.14) is found by Mac mDNS but
            // HIDDEN by iOS's picker — iOS only lists AirPlay-2 receivers that advertise pk/pi + a rich
            // features value. So we mirror UxPlay's proven-listed record (features=0x5A7FFFF7,0x1E,
            // model=AppleTV3,2, srcvers=220.68) and publish pk (our Ed25519 pubkey) + pi (a UUID).
            // NOTE: this likely steers iOS to the AirPlay-2 pair/fp handshake rather than legacy
            // PUT /photo — see docs/airplay-research.md §9/§10; confirm the actual path via logcat.
            setAttr("deviceid", deviceId())
            setAttr("features", FEATURES)
            setAttr("model", MODEL)
            setAttr("srcvers", SRCVERS)
            setAttr("protovers", "1.0")
            setAttr("flags", "0x4")      // status flags: ready
            setAttr("vv", "2")
            setAttr("pw", "false")       // no password → no digest-auth challenge
            setAttr("pi", pairingId())
            setAttr("pk", publicKeyHex())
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

    private fun deviceId(): String = localDeviceId(appContext)

    // ---- Receiver identity (self-contained; its own prefs, independent of the sender's AirPlayStore) ----
    private fun rxPrefs() = appContext.getSharedPreferences("airplay_rx", Context.MODE_PRIVATE)

    /** Stable pairing UUID advertised as TXT `pi` (iOS expects one on an AirPlay-2 receiver). */
    private fun pairingId(): String {
        val p = rxPrefs()
        return p.getString("pi", null) ?: java.util.UUID.randomUUID().toString().also {
            p.edit().putString("pi", it).apply()
        }
    }

    /** This receiver's Ed25519 long-term key; its public half is advertised as TXT `pk`. */
    private fun ed25519Seed(): ByteArray {
        val p = rxPrefs()
        p.getString("ltsk", null)?.let { return unhex(it) }
        return Ed25519Util.newSeed().also { p.edit().putString("ltsk", hex(it)).apply() }
    }

    private fun publicKeyHex(): String = hex(Ed25519Util.publicKey(ed25519Seed()))
    private fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    private fun unhex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((s[2 * it].digitToInt(16) shl 4) or s[2 * it + 1].digitToInt(16)).toByte() }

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
            Log.i(TAG, "DIAG: accept from ${c.inetAddress?.hostAddress}:${c.port} -> local :${c.localPort}")
            Thread({
                try { handleConnection(c) }
                catch (t: Throwable) { Log.w(TAG, "DIAG: conn error from ${c.inetAddress?.hostAddress}: ${t.message}") }
                finally { conns.remove(c); try { c.close() } catch (_: Throwable) {}; Log.i(TAG, "DIAG: conn closed ${c.inetAddress?.hostAddress}") }
            }, "airplay-rx-conn").apply { isDaemon = true }.start()
        }
    }

    /** Handle one (possibly persistent/keep-alive) HTTP connection. */
    private fun handleConnection(c: Socket) {
        c.soTimeout = SOCKET_TIMEOUT_MS
        val inp = c.getInputStream()
        val out = c.getOutputStream()
        val peer = c.inetAddress?.hostAddress
        val conn = RxConn()
        while (running && !c.isClosed) {
            val requestLine = readAsciiLine(inp)
            if (requestLine == null) {   // EOF → client hung up
                if (conn.verified) Log.i(TAG, "DIAG: client closed connection after pair-verify with no further request")
                return
            }
            if (requestLine.isEmpty()) continue
            val parts = requestLine.split(' ')
            // DIAG: a valid request line is "METHOD PATH HTTP/1.x". Anything else after a successful
            // pair-verify is most likely an *encrypted* AirPlay-2 control frame — capture its bytes.
            if (parts.size < 2 || parts.getOrNull(2)?.let { it.startsWith("HTTP") || it.startsWith("RTSP") } != true) {
                val raw = requestLine.toByteArray(Charsets.ISO_8859_1)
                Log.w(TAG, "DIAG: non-HTTP request after verified=${conn.verified} (${raw.size}B): " +
                    raw.take(48).joinToString(" ") { "%02x".format(it.toInt() and 0xFF) })
                return
            }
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

            val keepOpen = dispatch(method, path, headers, body, out, conn)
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
        conn: RxConn,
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

            // AirPlay-2 transient pairing (the path a modern iPhone takes — see research doc §10/§11).
            // pair-setup: client sends its 32-byte Ed25519 pub; we return ours.
            method == "POST" && path == "/pair-setup" -> { handlePairSetup(body, out); true }
            // pair-verify: step 1 (first byte 0x01) = X25519 key exchange + our signature; step 0
            // (first byte 0x00) = verify the client's signature. After this the session is paired.
            method == "POST" && path == "/pair-verify" -> { handlePairVerify(body, out, conn); true }

            // Not yet implemented — if iOS reaches these it wants FairPlay (fp-setup) or the SRP PIN
            // flow. Logged loudly + 403'd so the next device test is conclusive (research doc §11).
            path == "/fp-setup" || path == "/fp-setup2" || path == "/auth-setup" ||
                path == "/pair-pin-start" || path == "/pair-add" || path == "/pair-list" -> {
                Log.w(TAG, "!! iOS requested unimplemented handshake endpoint: $method $path " +
                    "(len=${body.size}) — see docs/airplay-research.md §11")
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
        <key>features</key><integer>$FEATURES_LOW</integer>
        <key>model</key><string>$MODEL</string>
        <key>protovers</key><string>1.0</string>
        <key>srcvers</key><string>$SRCVERS</string>
        </dict>
        </plist>
    """.trimIndent()

    private fun infoBplist(): ByteArray = try {
        BPlist.encode(linkedMapOf<Any?, Any?>(
            "deviceid" to deviceId(),
            "macAddress" to deviceId(),
            "features" to FEATURES_64,
            "model" to MODEL,
            "protovers" to "1.0",
            "srcvers" to SRCVERS,
            "statusFlags" to 68L,            // 0x44: ready + PIN-less (matches UxPlay's /info)
            "name" to SERVICE_NAME,
            "pi" to pairingId(),
            "pk" to unhex(publicKeyHex()),   // raw 32-byte Ed25519 public key
            "vv" to 2L,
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

    // ---------------- AirPlay-2 transient pairing (Curve25519 / Ed25519 / AES-CTR) ----------------

    /**
     * `POST /pair-setup` (octet-stream, 32-byte body = the client's long-term Ed25519 public key).
     * Respond with THIS receiver's 32-byte Ed25519 public key. (Transient pairing — no SRP, no PIN;
     * we don't persist the client key beyond [lastClientEdPub] for the verify step.)
     */
    private fun handlePairSetup(body: ByteArray, out: OutputStream) {
        if (body.size >= 32) lastClientEdPub = body.copyOf(32)
        val ourEdPub = Ed25519Util.publicKey(ed25519Seed())
        Log.i(TAG, "pair-setup: returning our Ed25519 pub (clientEdPub ${if (body.size >= 32) "stored" else "absent"})")
        writeBody(out, 200, "application/octet-stream", ourEdPub)
    }

    /**
     * `POST /pair-verify` — two steps, keyed by the first body byte.
     *  Step 1 (0x01): body = flags(4) ‖ client X25519 pub(32) [‖ client Ed25519 pub(32)]. We make an
     *   ephemeral X25519 pair, ECDH, derive AES-128-CTR key/IV = SHA512("Pair-Verify-AES-Key"/"-IV" ‖
     *   shared)[:16], Ed25519-sign (ourCurvePub ‖ clientCurvePub), AES-CTR-encrypt that signature, and
     *   return ourCurvePub(32) ‖ encryptedSig(64). The AES cipher is kept on [conn] for step 0.
     *  Step 0 (0x00): body = flags(4) ‖ encrypted client signature(64). We continue the same CTR stream
     *   to decrypt, best-effort Ed25519-verify it, and return 200 (empty). Verification is non-fatal —
     *   this is a private receiver, and replying 200 lets iOS proceed so we can observe the next step.
     */
    private fun handlePairVerify(body: ByteArray, out: OutputStream, conn: RxConn) {
        try {
            val step = if (body.isNotEmpty()) body[0].toInt() and 0xFF else -1
            if (step == 1) {
                if (body.size < 4 + 32) { Log.w(TAG, "pair-verify step1 too short (${body.size})"); writeStatus(out, 400); return }
                val clientCurvePub = body.copyOfRange(4, 36)
                val clientEdPub = if (body.size >= 68) body.copyOfRange(36, 68) else lastClientEdPub
                val (ourPriv, ourCurvePub) = X25519Util.generate()
                val shared = X25519Util.shared(ourPriv, clientCurvePub)
                val aesKey = sha512("Pair-Verify-AES-Key".toByteArray(Charsets.US_ASCII), shared).copyOf(16)
                val aesIv = sha512("Pair-Verify-AES-IV".toByteArray(Charsets.US_ASCII), shared).copyOf(16)
                val signature = Ed25519Util.sign(ed25519Seed(), ourCurvePub + clientCurvePub)
                val cipher = Cipher.getInstance("AES/CTR/NoPadding").apply {
                    init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(aesIv))
                }
                val encSig = cipher.update(signature)
                conn.pvCipher = cipher
                conn.ourCurvePub = ourCurvePub
                conn.clientCurvePub = clientCurvePub
                conn.clientEdPub = clientEdPub
                Log.i(TAG, "pair-verify step1: X25519 exchange ok, signed+sealed (clientEdPub ${if (clientEdPub != null) "known" else "unknown"})")
                writeBody(out, 200, "application/octet-stream", ourCurvePub + encSig)
            } else {
                // Step 0: decrypt + best-effort verify the client's signature.
                val cipher = conn.pvCipher
                if (cipher != null && body.size >= 4 + 64) {
                    val clientSig = cipher.update(body.copyOfRange(4, 68))
                    val edPub = conn.clientEdPub
                    val ourPub = conn.ourCurvePub; val cliPub = conn.clientCurvePub
                    val ok = if (edPub != null && ourPub != null && cliPub != null)
                        Ed25519Util.verify(edPub, cliPub + ourPub, clientSig) else null
                    Log.i(TAG, "pair-verify step0: client signature ${when (ok) { true -> "VERIFIED"; false -> "mismatch (accepting anyway)"; null -> "unverifiable (accepting)" }}")
                } else {
                    Log.w(TAG, "pair-verify step0 without step1 state or short body (${body.size})")
                }
                conn.pvCipher = null
                conn.verified = true
                writeStatus(out, 200)   // paired; let iOS proceed to the next request
            }
        } catch (t: Throwable) {
            Log.w(TAG, "pair-verify failed: ${t.message}")
            writeStatus(out, 500)
        }
    }

    private fun sha512(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        for (p in parts) md.update(p)
        return md.digest()
    }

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
        404 -> "404 Not Found"; 500 -> "500 Internal Server Error"
        501 -> "501 Not Implemented"; else -> "$code Status"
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

        /** Service instance name; also used by [AirPlayDiscovery] to filter the frame's own ad out. */
        const val SERVICE_NAME = "Cloudy Photos"

        // ---- Advertisement tuning knobs (see class doc & docs/airplay-research.md §9/§10/§11.1) ----
        // Base on UxPlay's proven-listed AirPlay-2 record (features 0x5A7FFFF7,0x1E + pk/pi), but with
        // the FairPlay/auth bits CLEARED so iOS hopefully skips /fp-setup and uses PUT /photo directly
        // (Option A experiment, §11.1): bit2 VideoFairPlay 0x4, bit12 FPSAPv2.5 0x1000, bit14
        // Authentication4 0x4000 → mask 0x5004. 0x5A7FFFF7 & ~0x5004 = 0x5A7FAFF3.
        private const val FEATURES = "0x5A7FAFF3,0x1E"
        private const val FEATURES_LOW = 0x5A7FAFF3L
        private const val FEATURES_HIGH = 0x1EL
        private val FEATURES_64 = (FEATURES_HIGH shl 32) or FEATURES_LOW
        private const val MODEL = "AppleTV3,2"
        private const val SRCVERS = "220.68"

        /** Stable MAC-format id derived from ANDROID_ID — AirPlay keys on this to track the receiver.
         *  Public so the sender-side [AirPlayDiscovery] can recognise and hide the frame's own ad. */
        fun localDeviceId(context: Context): String {
            val raw = try {
                Settings.Secure.getString(context.contentResolver, Settings.Secure.ANDROID_ID)
            } catch (_: Throwable) { null } ?: "cloudyframe0001"
            val bytes = raw.toByteArray(Charsets.UTF_8)
            // Fold into 6 bytes; set the locally-administered bit, clear multicast → a valid unicast MAC.
            val mac = ByteArray(6)
            for (i in bytes.indices) mac[i % 6] = (mac[i % 6].toInt() xor bytes[i].toInt()).toByte()
            mac[0] = ((mac[0].toInt() and 0xFE) or 0x02).toByte()
            return mac.joinToString(":") { "%02X".format(it.toInt() and 0xFF) }
        }
    }
}
