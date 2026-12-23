package com.adam.photoframe.airplay

import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket

/**
 * A raw-socket AirPlay 2 connection to a receiver. Speaks HTTP/1.1 over the socket; once a handshake
 * enables the control cipher, every byte in each direction is wrapped in ChaCha20-Poly1305 frames.
 *
 * M1 milestone: [transientPair] does the PIN-less transient pair-setup (SRP M1..M4, then control keys
 * from the SRP shared secret), after which [probe] sends one encrypted request to prove the channel.
 * This is deliberately verbose in logcat so the handshake can be debugged against a real Apple TV.
 */
class AirPlay2Link(private val host: String, private val port: Int) {

    data class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    private var socket: Socket? = null
    private var cipher: AirPlayCipher? = null
    private var acc = ByteArray(0)

    fun connect() {
        val s = Socket()
        s.connect(InetSocketAddress(host, port), 4000)
        s.soTimeout = 8000
        s.tcpNoDelay = true
        socket = s
    }

    fun close() { try { socket?.close() } catch (_: Exception) {} }

    /** PIN-less transient pair-setup. Returns true with the control channel encrypted, else false. */
    fun transientPair(pin: String = "3939"): Boolean {
        // M1 → M2: ask to pair transiently (X-Apple-HKP: 4), get salt + server public B.
        val m1 = Tlv8.encode(
            Tlv.METHOD to byteArrayOf(0),       // PairSetup
            Tlv.STATE to byteArrayOf(1),        // M1
            Tlv.FLAGS to le32(0x00000010),      // kPairingFlag_Transient
        )
        val r1 = http("POST", "/pair-setup", m1, hkp = 4)
        Log.i(TAG, "pair-setup M2: http=${r1.status} tlv=${Tlv8.decode(r1.body).keys.map { "0x%02x".format(it) }}")
        val m2 = Tlv8.decode(r1.body)
        m2[Tlv.ERROR]?.let { Log.w(TAG, "pair-setup M2 ERROR=${hex(it)}"); return false }
        val salt = m2[Tlv.SALT] ?: return fail("M2 has no salt")
        val serverB = m2[Tlv.PUBLIC_KEY] ?: return fail("M2 has no public key")

        // M3 → M4: prove knowledge of the PIN via SRP.
        val srp = Srp6aClient("Pair-Setup", pin)
        val proof = srp.process(salt, serverB)
        val m3 = Tlv8.encode(
            Tlv.STATE to byteArrayOf(3),        // M3
            Tlv.PUBLIC_KEY to srp.ephemeralA(),
            Tlv.PROOF to proof,
        )
        val r3 = http("POST", "/pair-setup", m3, hkp = 4)
        val m4 = Tlv8.decode(r3.body)
        Log.i(TAG, "pair-setup M4: http=${r3.status} tlv=${m4.keys.map { "0x%02x".format(it) }}")
        m4[Tlv.ERROR]?.let { Log.w(TAG, "pair-setup M4 ERROR=${hex(it)} (wrong PIN/flags ⇒ transient refused)"); return false }

        // Transient: no M5/M6, no pair-verify. Control keys come straight from the SRP shared secret.
        val k = srp.sessionKey()
        val writeKey = Hkdf.sha512("Control-Salt", "Control-Write-Encryption-Key", k)
        val readKey = Hkdf.sha512("Control-Salt", "Control-Read-Encryption-Key", k)
        cipher = AirPlayCipher(writeKey, readKey)
        Log.i(TAG, "transient pairing OK — control channel now encrypted (K=${k.size}B)")
        return true
    }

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
             hkp: Int? = null, extra: Map<String, String> = emptyMap()): Response {
        val head = StringBuilder()
        head.append("$method $path HTTP/1.1\r\n")
        head.append("Host: $host\r\n")
        head.append("User-Agent: AirPlay/409.16\r\n")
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

internal fun le32(v: Int): ByteArray =
    byteArrayOf((v and 0xFF).toByte(), ((v ushr 8) and 0xFF).toByte(), ((v ushr 16) and 0xFF).toByte(), ((v ushr 24) and 0xFF).toByte())

internal fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
