package com.adam.photoframe.airplay

import android.content.Context
import android.util.Log
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.util.UUID

/**
 * Sender side — the frame casts a still (its current slide) to an AirPlay target such as an Apple TV.
 *
 * The realistic, feasible first AirPlay feature (see `docs/airplay-research.md` §3/§6): photo casting
 * over the **legacy AirPlay HTTP API** — `GET /server-info` to probe, `PUT /photo` with the JPEG
 * bytes, `POST /stop` to clear. Implemented with [HttpURLConnection] only (no new Gradle dependency).
 *
 * This is **beta / best-effort**. It works against legacy or permissively-configured receivers
 * ("Allow Access: Anyone on the same network"). Modern Apple TVs that insist on **AirPlay-2 pairing**
 * (SRP / X25519 / HKDF, the HomeKit crypto family) reject `/photo` before any photo is shown; that is
 * detected and surfaced as [CastResult.NEEDS_PAIRING] rather than failing silently. Pairing itself is
 * documented as a later step (research doc §1.3 / §6) and is **not** implemented here.
 */
interface AirPlaySender {

    /** State of the sender, surfaced to UI. */
    enum class State { IDLE, CONNECTING, CONNECTED, ERROR }

    /** Outcome of a single cast attempt. */
    enum class CastResult {
        /** The receiver accepted the photo (HTTP 200). */
        OK,
        /** Could not open a connection (wrong network, device asleep, no route). */
        UNREACHABLE,
        /** The receiver demands AirPlay-2 pairing (HTTP 401/403) — not supported yet. */
        NEEDS_PAIRING,
        /** Reached the receiver but it refused the photo for some other reason. */
        FAILED,
    }

    /** Observe sender state / errors. Callbacks may arrive on a background thread. */
    interface Listener {
        fun onStateChanged(state: State) {}
        fun onError(message: String) {}
    }

    /**
     * Probe [device] (a `GET /server-info`) and move to [State.CONNECTED] if it answers. Optional —
     * [sendPhoto] works without it — but it lets the UI show "connecting" and catch an unreachable or
     * pairing-gated receiver before encoding a photo. Blocking network I/O: call off the main thread.
     */
    fun start(device: AirPlayDevice, listener: Listener? = null)

    /** Tell the receiver to clear the photo (`POST /stop`) and reset state. Safe to call when idle. */
    fun stop()

    /**
     * Push a single still image (JPEG bytes) to [device] via `PUT /photo`. Blocking network I/O:
     * call off the main thread.
     * @param transition AirPlay transition name — "None", "Dissolve", "SlideLeft", "SlideRight".
     */
    fun sendPhoto(jpeg: ByteArray, transition: String = "Dissolve"): CastResult

    val state: State

    companion object {
        /** Factory for the real legacy-HTTP photo sender. */
        fun create(context: Context): AirPlaySender = HttpAirPlaySender(context.applicationContext)
    }
}

/**
 * Legacy-HTTP-API implementation of [AirPlaySender]. Casts still JPEGs to an AirPlay receiver using
 * [HttpURLConnection]; see the interface KDoc and `docs/airplay-research.md` for the protocol and the
 * AirPlay-2 pairing limitation. All methods block on network I/O and must be called off the main thread.
 */
internal class HttpAirPlaySender(
    @Suppress("unused") private val appContext: Context,
) : AirPlaySender {

    private var device: AirPlayDevice? = null
    private var listener: AirPlaySender.Listener? = null

    /** A stable per-session id; the receiver keys the photo stream on this. */
    private val sessionId: String = UUID.randomUUID().toString()

    @Volatile
    override var state: AirPlaySender.State = AirPlaySender.State.IDLE
        private set

    override fun start(device: AirPlayDevice, listener: AirPlaySender.Listener?) {
        this.device = device
        this.listener = listener
        if (device.baseUrl == null) {
            transition(AirPlaySender.State.ERROR)
            listener?.onError("Device isn't resolved yet (no address).")
            return
        }
        transition(AirPlaySender.State.CONNECTING)
        val resp = request("GET", "/server-info", null, emptyMap())
        when {
            resp == null -> {
                transition(AirPlaySender.State.ERROR)
                listener?.onError("Couldn't reach ${device.name}.")
            }
            resp.needsPairing -> {
                transition(AirPlaySender.State.ERROR)
                listener?.onError(PAIRING_MESSAGE)
            }
            // A legacy/permissive receiver answers /server-info with 200 and a plist. Some receivers
            // don't implement it over this path and return 404/501 — still fine to try /photo, so any
            // non-pairing HTTP reply counts as "reachable".
            else -> transition(AirPlaySender.State.CONNECTED)
        }
    }

    override fun stop() {
        if (device?.baseUrl != null) {
            // Best-effort; ignore the result. The session id lets the receiver match the stream.
            request("POST", "/stop", ByteArray(0), mapOf("X-Apple-Session-ID" to sessionId))
        }
        listener = null
        device = null
        transition(AirPlaySender.State.IDLE)
    }

    override fun sendPhoto(jpeg: ByteArray, transition: String): AirPlaySender.CastResult {
        val dev = device
        if (dev?.baseUrl == null) {
            listener?.onError("No device selected.")
            return AirPlaySender.CastResult.FAILED
        }
        val resp = request(
            method = "PUT",
            path = "/photo",
            body = jpeg,
            headers = mapOf(
                "Content-Type" to "image/jpeg",
                "X-Apple-Session-ID" to sessionId,
                "X-Apple-Transition" to transition,
                "X-Apple-AssetKey" to UUID.randomUUID().toString(),
            ),
        )
        return when {
            resp == null -> {
                transition(AirPlaySender.State.ERROR)
                listener?.onError("Couldn't reach ${dev.name}.")
                AirPlaySender.CastResult.UNREACHABLE
            }
            resp.needsPairing -> {
                transition(AirPlaySender.State.ERROR)
                listener?.onError(PAIRING_MESSAGE)
                AirPlaySender.CastResult.NEEDS_PAIRING
            }
            resp.code in 200..299 -> {
                transition(AirPlaySender.State.CONNECTED)
                AirPlaySender.CastResult.OK
            }
            else -> {
                transition(AirPlaySender.State.ERROR)
                listener?.onError("${dev.name} refused the photo (HTTP ${resp.code}).")
                AirPlaySender.CastResult.FAILED
            }
        }
    }

    // ---------------- HTTP ----------------

    /** A minimal HTTP response: status code plus whether it signals an AirPlay-2 pairing demand. */
    private data class Resp(val code: Int) {
        /** 401/403 is how a pairing-gated receiver rejects an unpaired /photo or /server-info. */
        val needsPairing: Boolean get() = code == 401 || code == 403
    }

    /**
     * Perform one blocking HTTP request to the device's AirPlay server. Returns null on a transport
     * failure (timeout, connection refused, no route); otherwise the status code. The response body is
     * drained and discarded — the photo API only needs the status line.
     */
    private fun request(method: String, path: String, body: ByteArray?, headers: Map<String, String>): Resp? {
        val base = device?.baseUrl ?: return null
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(base + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                useCaches = false
                // Apple's AirPlay HTTP server identifies senders by a MediaControl-style UA; a plain
                // one is accepted by legacy/permissive receivers.
                setRequestProperty("User-Agent", "AirPlay/Cloudy")
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
                if (body != null) {
                    doOutput = true
                    setFixedLengthStreamingMode(body.size)
                    outputStream.use { it.write(body) }
                }
            }
            val code = conn.responseCode
            // Drain whichever stream is present so the socket can be reused / closed cleanly.
            try { (if (code in 200..399) conn.inputStream else conn.errorStream)?.use { it.readBytes() } } catch (_: IOException) {}
            Resp(code)
        } catch (e: SocketTimeoutException) {
            Log.w(TAG, "$method $path timed out: ${e.message}")
            null
        } catch (e: IOException) {
            Log.w(TAG, "$method $path failed: ${e.message}")
            null
        } catch (t: Throwable) {
            Log.w(TAG, "$method $path threw: ${t.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun transition(next: AirPlaySender.State) {
        state = next
        listener?.onStateChanged(next)
    }

    companion object {
        private const val TAG = "AirPlaySender"
        private const val CONNECT_TIMEOUT_MS = 4000
        private const val READ_TIMEOUT_MS = 8000
        const val PAIRING_MESSAGE =
            "This receiver needs AirPlay pairing, which isn't supported yet. Casting works with " +
                "older Apple TVs or when the receiver allows access to anyone on the network."
    }
}
