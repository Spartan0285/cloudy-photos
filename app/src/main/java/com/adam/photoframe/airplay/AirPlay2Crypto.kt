package com.adam.photoframe.airplay

import org.bouncycastle.crypto.agreement.X25519Agreement
import org.bouncycastle.crypto.modes.ChaCha20Poly1305
import org.bouncycastle.crypto.params.AEADParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer
import java.math.BigInteger
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Crypto primitives for the AirPlay 2 **sender** handshake (see docs / pyatv for provenance):
 *  - [Tlv8] — HAP TLV8 encode/decode with the >255-byte fragmentation rule.
 *  - [Hkdf] — HKDF-SHA512.
 *  - [Srp6aClient] — SRP-6a (RFC 5054 3072-bit group, SHA-512), the HAP pair-setup auth.
 *  - [AirPlayCipher] — ChaCha20-Poly1305 for both the fixed-nonce pair messages and the framed
 *    control channel (per-direction 8-byte little-endian counters, 2-byte length as AAD).
 *
 * Nothing here is Android-specific; it's plain JVM + BouncyCastle (for ChaCha20-Poly1305 on minSdk 24).
 */

/** HAP TLV8 type tags (pyatv auth/hap_tlv8.py). */
object Tlv {
    const val METHOD = 0x00
    const val IDENTIFIER = 0x01
    const val SALT = 0x02
    const val PUBLIC_KEY = 0x03
    const val PROOF = 0x04
    const val ENCRYPTED_DATA = 0x05
    const val STATE = 0x06        // "SeqNo" in pyatv
    const val ERROR = 0x07
    const val SIGNATURE = 0x0A
    const val FLAGS = 0x13
    const val NAME = 0x11
}

object Tlv8 {
    /** Encode tag→value pairs. Values longer than 255 bytes are split into consecutive same-tag chunks. */
    fun encode(items: List<Pair<Int, ByteArray>>): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        for ((tag, value) in items) {
            if (value.isEmpty()) { out.write(tag); out.write(0); continue }
            var off = 0
            while (off < value.size) {
                val n = minOf(255, value.size - off)
                out.write(tag); out.write(n); out.write(value, off, n)
                off += n
            }
        }
        return out.toByteArray()
    }

    fun encode(vararg items: Pair<Int, ByteArray>): ByteArray = encode(items.toList())

    /** Decode to tag→value, concatenating consecutive chunks that share a tag. */
    fun decode(data: ByteArray): Map<Int, ByteArray> {
        val map = LinkedHashMap<Int, java.io.ByteArrayOutputStream>()
        var i = 0
        var lastTag = -1
        while (i + 2 <= data.size) {
            val tag = data[i].toInt() and 0xFF
            val len = data[i + 1].toInt() and 0xFF
            i += 2
            if (i + len > data.size) break
            // A new tag (different from the immediately preceding one) starts a fresh value even if the
            // tag was seen earlier; consecutive same-tag 255-chunks concatenate.
            val sink = if (tag == lastTag) map[tag]!! else java.io.ByteArrayOutputStream().also { map[tag] = it }
            sink.write(data, i, len)
            i += len
            lastTag = tag
        }
        return map.mapValues { it.value.toByteArray() }
    }
}

object Hkdf {
    fun sha512(salt: ByteArray, info: ByteArray, ikm: ByteArray, length: Int = 32): ByteArray {
        val mac = Mac.getInstance("HmacSHA512")
        // Extract
        mac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(64) else salt, "HmacSHA512"))
        val prk = mac.doFinal(ikm)
        // Expand
        mac.init(SecretKeySpec(prk, "HmacSHA512"))
        val out = java.io.ByteArrayOutputStream()
        var t = ByteArray(0)
        var counter = 1
        while (out.size() < length) {
            mac.reset()
            mac.update(t); mac.update(info); mac.update(counter.toByte())
            t = mac.doFinal()
            out.write(t)
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    fun sha512(salt: String, info: String, ikm: ByteArray, length: Int = 32) =
        sha512(salt.toByteArray(Charsets.UTF_8), info.toByteArray(Charsets.UTF_8), ikm, length)
}

/**
 * SRP-6a client, RFC 5054 3072-bit group with SHA-512 — matches HAP pair-setup (username "Pair-Setup").
 * Flow: [ephemeralA] to send A, then [process] with the server salt+B to get the client proof M1, then
 * [sessionKey] (K) and [verifyServer] for M2.
 */
class Srp6aClient(private val username: String, private val password: String) {
    private val N = BigInteger(N_HEX, 16)
    private val g = BigInteger.valueOf(5)
    private val byteLen = (N.bitLength() + 7) / 8   // 384 for 3072-bit
    private val rnd = SecureRandom()

    private val a = BigInteger(1, ByteArray(32).also { rnd.nextBytes(it) })
    private val A = g.modPow(a, N)

    private lateinit var salt: ByteArray
    private lateinit var B: BigInteger
    private lateinit var K: ByteArray
    private lateinit var M1: ByteArray

    fun ephemeralA(): ByteArray = minimal(A)   // srptools/pyatv transmit the MINIMAL (unpadded) A

    /**
     * Given the server salt and public B, compute the shared key K and the client proof M1 — matching
     * srptools byte-for-byte: A/B are PADDED to len(N) only inside u, but MINIMAL everywhere else (M1,
     * and S before hashing to K). Every hash-of-int term is fed as minimal big-endian, not fixed width.
     */
    fun process(saltBytes: ByteArray, bBytes: ByteArray): ByteArray {
        salt = saltBytes
        B = BigInteger(1, bBytes)
        val x = BigInteger(1, h(salt, h((username + ":" + password).toByteArray(Charsets.UTF_8))))
        val k = BigInteger(1, h(minimal(N), pad(g)))          // k = H(N | PAD(g)): N minimal, g padded
        val u = BigInteger(1, h(pad(A), pad(B)))              // u = H(PAD(A) | PAD(B))
        val base = B.subtract(k.multiply(g.modPow(x, N)).mod(N)).mod(N)
        val S = base.modPow(a.add(u.multiply(x)), N)
        K = h(minimal(S))                                      // K = H(minimal S)
        // M1 = H( minimal(H(N) XOR H(g)) | minimal(H(I)) | salt | minimal(A) | minimal(B) | K ).
        val hng = minimal(BigInteger(1, h(minimal(N))).xor(BigInteger(1, h(minimal(g)))))
        val hUser = minimal(BigInteger(1, h(username.toByteArray(Charsets.UTF_8))))
        M1 = h(hng, hUser, salt, minimal(A), minimal(B), K)
        return M1
    }

    fun proofM1(): ByteArray = M1
    fun sessionKey(): ByteArray = K

    /** Verify the server proof HAMK = H(A | M1 | K) with A minimal (srptools). */
    fun verifyServer(m2: ByteArray): Boolean {
        val expected = h(minimal(A), M1, K)
        return expected.contentEquals(m2)
    }

    private fun minimal(v: BigInteger): ByteArray {
        val b = v.toByteArray()   // may carry a leading 0x00 sign byte for positive values
        return if (b.size > 1 && b[0].toInt() == 0) b.copyOfRange(1, b.size) else b
    }

    private fun pad(v: BigInteger): ByteArray {
        val b = v.toByteArray()
        val unsigned = if (b.size > byteLen && b[0].toInt() == 0) b.copyOfRange(1, b.size) else b
        if (unsigned.size == byteLen) return unsigned
        return ByteArray(byteLen - unsigned.size) + unsigned
    }

    private fun h(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-512")
        for (p in parts) md.update(p)
        return md.digest()
    }

    companion object {
        // RFC 5054 Appendix A, 3072-bit group.
        private const val N_HEX =
            "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74" +
            "020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F1437" +
            "4FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7ED" +
            "EE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3DC2007CB8A163BF05" +
            "98DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB" +
            "9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3B" +
            "E39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF695581718" +
            "3995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33" +
            "A85521ABDF1CBA64ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7" +
            "ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6BF12FFA06D98A0864" +
            "D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E2" +
            "08E24FA074E5AB3143DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"
    }
}

/**
 * ChaCha20-Poly1305 for AirPlay. Two uses:
 *  - [seal]/[open] with an explicit 8-byte string nonce (e.g. "PS-Msg05"), left-padded to 12 bytes.
 *  - the framed control channel: [encryptFrame]/[decryptFrame] use per-direction 8-byte little-endian
 *    counters (padded 4 zero bytes + counter) and the 2-byte little-endian length as AAD.
 */
class AirPlayCipher(private val writeKey: ByteArray, private val readKey: ByteArray) {
    private var writeCounter = 0L
    private var readCounter = 0L

    /** One framed, encrypted write block: uint16LE(len) || ciphertext || tag(16). Max 0x400 plaintext. */
    fun encryptFrame(plaintext: ByteArray): ByteArray {
        val lenLe = byteArrayOf((plaintext.size and 0xFF).toByte(), ((plaintext.size ushr 8) and 0xFF).toByte())
        val ct = aead(true, writeKey, nonce(writeCounter), plaintext, lenLe)
        writeCounter++
        return lenLe + ct
    }

    /** Decrypt one framed block given its 2-byte length header and the (ciphertext||tag) that follows. */
    fun decryptFrame(lenLe: ByteArray, body: ByteArray): ByteArray {
        val pt = aead(false, readKey, nonce(readCounter), body, lenLe)
        readCounter++
        return pt
    }

    fun seal(key: ByteArray, nonce8: String, plaintext: ByteArray, aad: ByteArray? = null): ByteArray =
        aead(true, key, padNonce(nonce8.toByteArray(Charsets.UTF_8)), plaintext, aad)

    fun open(key: ByteArray, nonce8: String, ciphertext: ByteArray, aad: ByteArray? = null): ByteArray =
        aead(false, key, padNonce(nonce8.toByteArray(Charsets.UTF_8)), ciphertext, aad)

    private fun nonce(counter: Long): ByteArray {
        val n = ByteArray(12)   // 4 zero bytes + 8-byte little-endian counter
        var c = counter
        for (i in 0 until 8) { n[4 + i] = (c and 0xFF).toByte(); c = c ushr 8 }
        return n
    }

    private fun padNonce(short: ByteArray): ByteArray {
        if (short.size >= 12) return short.copyOf(12)
        return ByteArray(12 - short.size) + short
    }

    private fun aead(encrypt: Boolean, key: ByteArray, nonce: ByteArray, input: ByteArray, aad: ByteArray?): ByteArray {
        val cipher = ChaCha20Poly1305()
        cipher.init(encrypt, AEADParameters(KeyParameter(key), 128, nonce, aad))
        val out = ByteArray(cipher.getOutputSize(input.size))
        var len = cipher.processBytes(input, 0, input.size, out, 0)
        len += cipher.doFinal(out, len)
        return if (len == out.size) out else out.copyOf(len)
    }
}

/** Ed25519 long-term identity keys (HAP controller LTSK/LTPK). Seed is the 32-byte private key. */
object Ed25519Util {
    fun newSeed(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
    fun publicKey(seed: ByteArray): ByteArray =
        Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
    fun sign(seed: ByteArray, msg: ByteArray): ByteArray {
        val s = Ed25519Signer()
        s.init(true, Ed25519PrivateKeyParameters(seed, 0))
        s.update(msg, 0, msg.size)
        return s.generateSignature()
    }
    fun verify(publicKey: ByteArray, msg: ByteArray, sig: ByteArray): Boolean = try {
        val s = Ed25519Signer()
        s.init(false, Ed25519PublicKeyParameters(publicKey, 0))
        s.update(msg, 0, msg.size)
        s.verifySignature(sig)
    } catch (_: Exception) { false }
}

/** X25519 ephemeral key agreement for HAP pair-verify. */
object X25519Util {
    /** A fresh ephemeral key pair → (private params, 32-byte public key). */
    fun generate(): Pair<X25519PrivateKeyParameters, ByteArray> {
        val priv = X25519PrivateKeyParameters(SecureRandom())
        return priv to priv.generatePublicKey().encoded
    }
    fun shared(priv: X25519PrivateKeyParameters, peerPublic: ByteArray): ByteArray {
        val agree = X25519Agreement()
        agree.init(priv)
        val out = ByteArray(agree.agreementSize)
        agree.calculateAgreement(X25519PublicKeyParameters(peerPublic, 0), out, 0)
        return out
    }
}
