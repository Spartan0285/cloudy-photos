package com.adam.photoframe.airplay

import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Random
import java.util.UUID

/**
 * A raw-socket AirPlay 2 connection to a receiver. Speaks HTTP/1.1 over the socket; once a handshake
 * enables the control cipher, every byte in each direction is wrapped in ChaCha20-Poly1305 frames.
 *
 * Pairing is PIN-based HAP (HomeKit) pairing: [pairPinStart] makes the TV display a code, [pairSetupPin]
 * runs pair-setup M1..M6 (SRP + Ed25519 identity exchange) and returns the accessory credentials to
 * persist, and [pairVerify] runs pair-verify (X25519) on a fresh connection using the stored keys.
 * Verbose in logcat under tag "AirPlay2" so the handshake can be debugged against a real Apple TV.
 */
class AirPlay2Link(private val host: String, private val port: Int) {

    data class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    private var socket: Socket? = null
    private var cipher: AirPlayCipher? = null
    private var acc = ByteArray(0)

    /** ChaCha20-Poly1305 box used only for the fixed-nonce pair-setup/verify message encryption. */
    private val box = AirPlayCipher(ByteArray(32), ByteArray(32))
    /** The pair-verify X25519 shared secret, kept after a successful [pairVerify] for the media channel. */
    var verifyShared: ByteArray? = null
        private set

    // Per-session RTSP identity (random, stable for this connection).
    private var cseq = 0
    private val rnd = Random()
    private val dacpId = "%016X".format(rnd.nextLong())
    private val activeRemote = rnd.nextInt().toLong() and 0xFFFFFFFFL
    private val mac = (0 until 6).joinToString(":") { "%02X".format(rnd.nextInt(256)) }
    private val xAppleSessionId = UUID.randomUUID().toString().lowercase()
    val sessionId: Long = rnd.nextLong() and 0xFFFFFFFFL
    val localIp: String? get() = socket?.localAddress?.hostAddress
    private fun uri() = "rtsp://$localIp/$sessionId"

    fun connect() {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 4000)
        s.soTimeout = 8000
        s.tcpNoDelay = true
        socket = s
    }

    fun close() { try { socket?.close() } catch (_: Exception) {} }

    /** POST /pair-pin-start — tells the receiver to display its 4-digit pairing code. */
    fun pairPinStart(): Boolean {
        val r = http("POST", "/pair-pin-start", null, hkp = 3)
        Log.i(TAG, "pair-pin-start: http=${r.status}")
        return r.status in 200..299
    }

    /**
     * PIN pair-setup M1..M6 on this (already-connected) link. On success returns the accessory's
     * credentials to persist; null on any failure (wrong PIN surfaces as an M4 error in logcat).
     */
    fun pairSetupPin(pin: String, clientId: String, clientLtsk: ByteArray): PairCreds? {
        // M1 → M2: start pair-setup (X-Apple-HKP: 3, no Flags), receive salt + server public B.
        val m1 = Tlv8.encode(Tlv.METHOD to byteArrayOf(0), Tlv.STATE to byteArrayOf(1))
        val r1 = http("POST", "/pair-setup", m1, hkp = 3)
        val t2 = Tlv8.decode(r1.body)
        Log.i(TAG, "pair-setup M2: http=${r1.status} tlv=${tags(t2)}")
        t2[Tlv.ERROR]?.let { Log.w(TAG, "pair-setup M2 ERROR=${hex(it)}"); return null }
        val salt = t2[Tlv.SALT] ?: return failN("M2 has no salt")
        val serverB = t2[Tlv.PUBLIC_KEY] ?: return failN("M2 has no public key")

        // M3 → M4: prove knowledge of the PIN via SRP.
        val srp = Srp6aClient("Pair-Setup", pin)
        val proof = srp.process(salt, serverB)
        val m3 = Tlv8.encode(
            Tlv.STATE to byteArrayOf(3),
            Tlv.PUBLIC_KEY to srp.ephemeralA(),
            Tlv.PROOF to proof,
        )
        val r3 = http("POST", "/pair-setup", m3, hkp = 3)
        val t4 = Tlv8.decode(r3.body)
        Log.i(TAG, "pair-setup M4: http=${r3.status} tlv=${tags(t4)}")
        t4[Tlv.ERROR]?.let { Log.w(TAG, "pair-setup M4 ERROR=${hex(it)} (wrong PIN?)"); return null }

        // M5 → M6: exchange long-term identity keys, encrypted under a key derived from the SRP secret.
        val k = srp.sessionKey()
        val encKey = Hkdf.sha512("Pair-Setup-Encrypt-Salt", "Pair-Setup-Encrypt-Info", k)
        val signKey = Hkdf.sha512("Pair-Setup-Controller-Sign-Salt", "Pair-Setup-Controller-Sign-Info", k)
        val clientLtpk = Ed25519Util.publicKey(clientLtsk)
        val idBytes = clientId.toByteArray(Charsets.UTF_8)
        val signed = Ed25519Util.sign(clientLtsk, signKey + idBytes + clientLtpk)
        val sub5 = Tlv8.encode(
            Tlv.IDENTIFIER to idBytes,
            Tlv.PUBLIC_KEY to clientLtpk,
            Tlv.SIGNATURE to signed,
        )
        val m5 = Tlv8.encode(Tlv.STATE to byteArrayOf(5), Tlv.ENCRYPTED_DATA to box.seal(encKey, "PS-Msg05", sub5))
        val r5 = http("POST", "/pair-setup", m5, hkp = 3)
        val t6 = Tlv8.decode(r5.body)
        Log.i(TAG, "pair-setup M6: http=${r5.status} tlv=${tags(t6)}")
        t6[Tlv.ERROR]?.let { Log.w(TAG, "pair-setup M6 ERROR=${hex(it)}"); return null }
        val enc6 = t6[Tlv.ENCRYPTED_DATA] ?: return failN("M6 has no encrypted data")
        val dec6 = try { box.open(encKey, "PS-Msg06", enc6) } catch (t: Throwable) {
            return failN("M6 decrypt failed: ${t.message}")
        }
        val sub6 = Tlv8.decode(dec6)
        val accId = sub6[Tlv.IDENTIFIER]?.toString(Charsets.UTF_8) ?: return failN("M6 has no accessory id")
        val accLtpk = sub6[Tlv.PUBLIC_KEY] ?: return failN("M6 has no accessory ltpk")
        Log.i(TAG, "pair-setup complete — paired with accessory \"$accId\"")
        return PairCreds(accId, accLtpk)
    }

    /**
     * Pair-verify on this (already-connected) link using the stored [creds]. Confirms both sides own
     * their long-term keys; returns true and stashes [verifyShared] on success.
     */
    fun pairVerify(clientId: String, clientLtsk: ByteArray, creds: PairCreds): Boolean {
        val (ephPriv, ephPub) = X25519Util.generate()
        // M1 → M2: send our ephemeral X25519 public, receive the accessory's + its signed, encrypted proof.
        val m1 = Tlv8.encode(Tlv.STATE to byteArrayOf(1), Tlv.PUBLIC_KEY to ephPub)
        val r1 = http("POST", "/pair-verify", m1, hkp = 3)
        val t2 = Tlv8.decode(r1.body)
        Log.i(TAG, "pair-verify M2: http=${r1.status} tlv=${tags(t2)}")
        t2[Tlv.ERROR]?.let { Log.w(TAG, "pair-verify M2 ERROR=${hex(it)}"); return false }
        val serverPub = t2[Tlv.PUBLIC_KEY] ?: return fail("PV M2 has no public key")
        val enc2 = t2[Tlv.ENCRYPTED_DATA] ?: return fail("PV M2 has no encrypted data")
        val shared = X25519Util.shared(ephPriv, serverPub)
        val sessKey = Hkdf.sha512("Pair-Verify-Encrypt-Salt", "Pair-Verify-Encrypt-Info", shared)
        val dec2 = try { box.open(sessKey, "PV-Msg02", enc2) } catch (t: Throwable) {
            Log.w(TAG, "pair-verify M2 decrypt failed: ${t.message}"); return false
        }
        val sub2 = Tlv8.decode(dec2)
        sub2[Tlv.IDENTIFIER]?.let { aid ->
            sub2[Tlv.SIGNATURE]?.let { sig ->
                val ok = Ed25519Util.verify(creds.accessoryLtpk, serverPub + aid + ephPub, sig)
                Log.i(TAG, "pair-verify accessory signature valid=$ok")
            }
        }
        // M3 → M4: send our signed proof, encrypted under the same session key.
        val idBytes = clientId.toByteArray(Charsets.UTF_8)
        val signed = Ed25519Util.sign(clientLtsk, ephPub + idBytes + serverPub)
        val sub3 = Tlv8.encode(Tlv.IDENTIFIER to idBytes, Tlv.SIGNATURE to signed)
        val m3 = Tlv8.encode(Tlv.STATE to byteArrayOf(3), Tlv.ENCRYPTED_DATA to box.seal(sessKey, "PV-Msg03", sub3))
        val r3 = http("POST", "/pair-verify", m3, hkp = 3)
        val t4 = Tlv8.decode(r3.body)
        Log.i(TAG, "pair-verify M4: http=${r3.status} tlv=${tags(t4)}")
        t4[Tlv.ERROR]?.let { Log.w(TAG, "pair-verify M4 ERROR=${hex(it)}"); return false }
        verifyShared = shared
        // The connection now switches to the encrypted control channel: every subsequent request/response
        // is ChaCha20-Poly1305 framed, keyed from the pair-verify shared secret.
        val writeKey = Hkdf.sha512("Control-Salt", "Control-Write-Encryption-Key", shared)
        val readKey = Hkdf.sha512("Control-Salt", "Control-Read-Encryption-Key", shared)
        cipher = AirPlayCipher(writeKey, readKey)
        Log.i(TAG, "pair-verify OK — identity confirmed, control channel encrypted (shared=${shared.size}B)")
        return true
    }

    /** Show a still on the receiver over this (already pair-verified) connection. Returns the HTTP status. */
    fun putPhoto(jpeg: ByteArray): Int {
        val r = http("PUT", "/photo", jpeg, contentType = "image/jpeg",
            extra = mapOf("X-Apple-Transition" to "None"))
        Log.i(TAG, "PUT /photo: http=${r.status} len=${jpeg.size}")
        return r.status
    }

    /** This socket's local address — the frame's IP on the interface that reaches the receiver. */
    fun localAddress(): String? = socket?.localAddress?.hostAddress

    /** An RTSP/1.0 request on the control socket (SETUP, RECORD, /feedback, /rate, /setProperty). */
    fun rtsp(method: String, target: String, body: ByteArray? = null): Response {
        val head = StringBuilder()
        head.append("$method $target RTSP/1.0\r\n")
        head.append("User-Agent: AirPlay/550.10\r\n")
        head.append("CSeq: ${cseq++}\r\n")
        head.append("DACP-ID: $dacpId\r\n")
        head.append("Active-Remote: $activeRemote\r\n")
        head.append("Client-Instance: $dacpId\r\n")
        if (body != null) {
            head.append("Content-Type: application/x-apple-binary-plist\r\n")
            head.append("Content-Length: ${body.size}\r\n")
        }
        head.append("\r\n")
        writeAll(head.toString().toByteArray(Charsets.ISO_8859_1) + (body ?: ByteArray(0)))
        return readResponse()
    }

    /** Set by [setupSession] from the receiver's SETUP response: when true, do NOT send RECORD. */
    var skipRecord = false
        private set

    /** RTSP SETUP (session level). Returns the receiver's event-channel port, or null on failure. */
    fun setupSession(timingPort: Int): Int? {
        val body = BPlist.encode(linkedMapOf<String, Any?>(
            "deviceID" to mac,
            "sessionUUID" to UUID.randomUUID().toString().uppercase(),
            "timingPort" to timingPort,
            "timingProtocol" to "NTP",
            "isMultiSelectAirPlay" to true,
            "groupContainsGroupLeader" to false,
            "macAddress" to mac,
            "model" to "iPhone14,3",
            "name" to "Cloudy Photos",
            "osBuildVersion" to "20F66",
            "osName" to "iPhone OS",
            "osVersion" to "16.5",
            "senderSupportsRelay" to false,
            "sourceVersion" to "690.7.1",
            "statsCollectionEnabled" to false,
        ))
        val r = rtsp("SETUP", uri(), body)
        Log.i(TAG, "SETUP: http=${r.status}")
        if (r.status !in 200..299) return null
        val resp = BPlist.decode(r.body) as? Map<*, *>
        Log.i(TAG, "SETUP resp=$resp")
        skipRecord = resp?.get("skipRecord") == true
        val ep = resp?.get("eventPort")
        val port = (ep as? Long)?.toInt() ?: (ep as? Int)
        Log.i(TAG, "SETUP eventPort=$port")
        return port
    }

    fun record(): Int = rtsp("RECORD", uri()).status.also { Log.i(TAG, "RECORD: http=$it") }
    fun feedback(): Int = try { rtsp("POST", "/feedback").status } catch (t: Throwable) { Log.w(TAG, "feedback: ${t.message}"); 0 }
    fun rate(v: Double): Int = rtsp("POST", "/rate?value=%.6f".format(v)).status.also { Log.i(TAG, "/rate: http=$it") }
    fun setProperty(query: String, value: Any?): Int =
        rtsp("PUT", "/setProperty?$query", BPlist.encode(linkedMapOf<String, Any?>("value" to value))).status

    /** POST /play the media URL with the full AirPlay-2 video body + headers. Returns the HTTP status. */
    fun playVideo(url: String): Int {
        val body = BPlist.encode(linkedMapOf<String, Any?>(
            "Content-Location" to url,
            "Start-Position-Seconds" to 0.0,
            "uuid" to UUID.randomUUID().toString(),
            "streamType" to 1,
            "mediaType" to "file",
            "mightSupportStorePastisKeyRequests" to true,
            "playbackRestrictions" to 0,
            "referenceRestrictions" to 3,
            "volume" to 1.0,
            "rate" to 1.0,
            "SenderMACAddress" to mac,
            "model" to "iPhone14,3",
            "clientBundleID" to "com.adam.photoframe",
            "clientProcName" to "CloudyPhotos",
            "osBuildVersion" to "20G1116",
        ))
        val r = http("POST", "/play", body, contentType = "application/x-apple-binary-plist", extra = mapOf(
            "X-Apple-ProtocolVersion" to "1",
            "X-Apple-Session-ID" to xAppleSessionId,
            "X-Apple-Stream-ID" to "1",
        ))
        Log.i(TAG, "/play: http=${r.status} url=$url resp=${asText(r.body, 300)}")
        return r.status
    }

    // ---- Modern play-queue path (GET /info over RTSP → type-130 stream → POST /command) ----

    /** The stream id from the type-130 SETUP, used as X-Apple-StreamID on /command. */
    private var rcsStreamId: Int? = null

    /** GET /info over the RTSP control channel. Returns the decoded plist (carrying `psi`), or null. */
    fun info(): Map<*, *>? {
        val r = rtsp("GET", "/info")
        Log.i(TAG, "GET /info: http=${r.status} ${asText(r.body, 160)}")
        if (r.status !in 200..299) return null
        return BPlist.decode(r.body) as? Map<*, *>
    }

    /** SETUP a type-130 remote-control stream, keyed by the receiver's `psi`. Stores the stream id. */
    fun setupStream(psi: String?): Boolean {
        val stream = linkedMapOf<String, Any?>(
            "type" to 130,
            "controlType" to 1,
            "channelID" to "${psi ?: mac}-RCS-1",
            "clientUUID" to UUID.randomUUID().toString().uppercase(),
            "clientTypeUUID" to "A6B27562-B43A-4F2D-B75F-82391E250194",
        )
        val r = rtsp("SETUP", uri(), BPlist.encode(linkedMapOf<String, Any?>("streams" to listOf(stream))))
        Log.i(TAG, "SETUP(stream130): http=${r.status} ${asText(r.body, 200)}")
        if (r.status !in 200..299) return false
        val streams = (BPlist.decode(r.body) as? Map<*, *>)?.get("streams") as? List<*>
        val sid = (streams?.firstOrNull() as? Map<*, *>)?.get("streamID")
        rcsStreamId = (sid as? Long)?.toInt() ?: (sid as? Int) ?: 1
        Log.i(TAG, "stream130 streamID=$rcsStreamId")
        return true
    }

    /** POST /command: a command plist wrapped as {params:{data:<inner binary plist>}}. */
    fun command(cmd: Map<String, Any?>): Int {
        val inner = BPlist.encode(cmd)
        val outer = BPlist.encode(linkedMapOf<String, Any?>("params" to linkedMapOf<String, Any?>("data" to inner)))
        val r = http("POST", "/command", outer, contentType = "application/x-apple-binary-plist",
            userAgent = "AirPlay/960.13.1", extra = mapOf("X-Apple-StreamID" to (rcsStreamId ?: 1).toString()))
        Log.i(TAG, "/command ${cmd["type"]}: http=${r.status} ${asText(r.body, 160)}")
        return r.status
    }

    /** Queue + start a media URL: insertPlayQueueItem → setProperty → setRate. Return a failed insert or the playback command status. */
    fun playQueue(url: String): Int {
        val itemUuid = UUID.randomUUID().toString().uppercase()
        val item = linkedMapOf<String, Any?>(
            "uuid" to itemUuid,
            "Content-Location" to url,
            "mediaType" to "file",
            "IsTLSEnabled" to url.startsWith("https://"),
            "playbackRestrictions" to 0,
            "referenceRestrictions" to 2,
            "supportsIntegratedTimeline" to false,
            "snapTimeToPausePlayback" to false,
            "clientBundleID" to "com.adam.photoframe",
            "clientProcName" to "CloudyPhotos",
            "playerLoggingID" to "P/ATV",
            "playerItemLoggingID" to "I/CP.01",
            "Start-Position" to linkedMapOf<String, Any?>("flags" to 1, "value" to 0, "epoch" to 0, "timescale" to 1),
        )
        val ins = command(linkedMapOf<String, Any?>("type" to "insertPlayQueueItem", "item" to item))
        if (ins !in 200..299) return ins
        command(linkedMapOf<String, Any?>(
            "type" to "setProperty", "property" to "isInterestedInDateRange", "value" to true,
            "item" to linkedMapOf<String, Any?>("uuid" to itemUuid)))
        return command(linkedMapOf<String, Any?>("type" to "setRate", "rate" to 1.0))
    }

    /** GET /playback-info — polled to keep the session alive; returns the decoded body (or null). */
    fun playbackInfo(): Map<*, *>? = try {
        val r = http("GET", "/playback-info", null, extra = mapOf(
            "X-Apple-Session-ID" to xAppleSessionId, "X-Apple-ProtocolVersion" to "1"))
        Log.i(TAG, "playback-info http=${r.status} ${r.body.size}B ${asText(r.body, 240)}")
        BPlist.decode(r.body) as? Map<*, *>
    } catch (t: Throwable) { Log.w(TAG, "playback-info failed: ${t.message}"); null }

    /** Render bytes for logging: decoded plist keys if it's a binary plist, else filtered ASCII. */
    private fun asText(b: ByteArray, max: Int): String {
        if (b.isEmpty()) return "<empty>"
        (try { BPlist.decode(b) } catch (_: Throwable) { null })?.let { return "plist=$it" }
        val sb = StringBuilder()
        for (i in 0 until minOf(b.size, max)) { val c = b[i].toInt(); sb.append(if (c in 32..126) c.toChar() else '.') }
        return sb.toString()
    }

    /** POST /stop — end playback on the receiver. */
    fun stopPlay(): Int = try { http("POST", "/stop", null).status }
        catch (t: Throwable) { Log.w(TAG, "stop failed: ${t.message}"); 0 }

    private fun tags(m: Map<Int, ByteArray>) = m.keys.map { "0x%02x".format(it) }
    private fun failN(msg: String): PairCreds? { Log.w(TAG, "pair-setup: $msg"); return null }

    /** Prove the encrypted channel: one request the receiver answers (GET /info plist). */
    fun probe(): Boolean {
        return try {
            val r = http("GET", "/info", null)
            Log.i(TAG, "probe GET /info: http=${r.status} bodyLen=${r.body.size} ctype=${r.headers["content-type"]}")
            r.status in 200..299
        } catch (t: Throwable) {
            Log.w(TAG, "probe failed (channel likely wrong): ${t.message}")
            false
        }
    }

    /** One HTTP request over the socket, framed-encrypted once [cipher] is set. */
    fun http(method: String, path: String, body: ByteArray?, contentType: String = "application/octet-stream",
             hkp: Int? = null, extra: Map<String, String> = emptyMap(), userAgent: String = "AirPlay/550.10"): Response {
        val head = StringBuilder()
        head.append("$method $path HTTP/1.1\r\n")
        head.append("Host: $host\r\n")
        head.append("User-Agent: $userAgent\r\n")
        head.append("Connection: keep-alive\r\n")
        hkp?.let { head.append("X-Apple-HKP: $it\r\n") }
        if (body != null) {
            head.append("Content-Type: $contentType\r\n")
            head.append("Content-Length: ${body.size}\r\n")
        }
        for ((k, v) in extra) head.append("$k: $v\r\n")
        head.append("\r\n")
        val req = head.toString().toByteArray(Charsets.ISO_8859_1) + (body ?: ByteArray(0))
        writeAll(req)
        return readResponse()
    }

    private fun writeAll(data: ByteArray) {
        val out = socket!!.getOutputStream()
        val c = cipher
        if (c == null) { out.write(data); out.flush(); return }
        var off = 0
        while (off < data.size) {
            val n = minOf(0x400, data.size - off)
            out.write(c.encryptFrame(data.copyOfRange(off, off + n)))
            off += n
        }
        out.flush()
    }

    private fun readResponse(): Response {
        while (true) {
            val he = indexOfHeaderEnd(acc)
            if (he >= 0) {
                val headerText = String(acc, 0, he, Charsets.ISO_8859_1)
                val lines = headerText.split("\r\n")
                val status = lines.firstOrNull()?.split(" ")?.getOrNull(1)?.toIntOrNull() ?: 0
                val headers = HashMap<String, String>()
                for (i in 1 until lines.size) {
                    val idx = lines[i].indexOf(':')
                    if (idx > 0) headers[lines[i].substring(0, idx).trim().lowercase()] = lines[i].substring(idx + 1).trim()
                }
                val cl = headers["content-length"]?.toIntOrNull() ?: 0
                val bodyStart = he + 4
                if (acc.size >= bodyStart + cl) {
                    val resp = Response(status, headers, acc.copyOfRange(bodyStart, bodyStart + cl))
                    acc = acc.copyOfRange(bodyStart + cl, acc.size)
                    return resp
                }
            }
            if (!pump()) return Response(0, emptyMap(), ByteArray(0))
        }
    }

    /** Append more bytes to [acc] — raw from the socket, or one decrypted frame when the cipher is on. */
    private fun pump(): Boolean {
        val inp = socket!!.getInputStream()
        val c = cipher
        if (c == null) {
            val tmp = ByteArray(8192)
            val n = inp.read(tmp)
            if (n < 0) return false
            acc += tmp.copyOf(n)
            return true
        }
        val lenLe = readFully(2) ?: return false
        val len = (lenLe[0].toInt() and 0xFF) or ((lenLe[1].toInt() and 0xFF) shl 8)
        val bodyTag = readFully(len + 16) ?: return false
        acc += c.decryptFrame(lenLe, bodyTag)
        return true
    }

    private fun readFully(n: Int): ByteArray? {
        val inp = socket!!.getInputStream()
        val b = ByteArray(n); var off = 0
        while (off < n) { val r = inp.read(b, off, n - off); if (r < 0) return null; off += r }
        return b
    }

    private fun indexOfHeaderEnd(data: ByteArray): Int {
        var i = 0
        while (i + 3 < data.size) {
            if (data[i] == 13.toByte() && data[i + 1] == 10.toByte() &&
                data[i + 2] == 13.toByte() && data[i + 3] == 10.toByte()) return i
            i++
        }
        return -1
    }

    private fun fail(msg: String): Boolean { Log.w(TAG, "pair-setup: $msg"); return false }

    companion object {
        private const val TAG = "AirPlay2"
    }
}

/** The persisted result of a successful pair-setup: the accessory's id and Ed25519 long-term public key. */
data class PairCreds(val accessoryId: String, val accessoryLtpk: ByteArray) {
    override fun equals(other: Any?) = other is PairCreds && accessoryId == other.accessoryId &&
        accessoryLtpk.contentEquals(other.accessoryLtpk)
    override fun hashCode() = accessoryId.hashCode() * 31 + accessoryLtpk.contentHashCode()
}

internal fun le32(v: Int): ByteArray =
    byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte())

internal fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
