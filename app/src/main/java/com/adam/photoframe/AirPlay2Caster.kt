package com.adam.photoframe

import android.content.Context
import android.util.Log
import com.adam.photoframe.airplay.AirPlay2EventChannel
import com.adam.photoframe.airplay.AirPlay2Link
import com.adam.photoframe.airplay.AirPlayDevice
import com.adam.photoframe.airplay.AirPlayStore
import com.adam.photoframe.airplay.Hkdf
import com.adam.photoframe.airplay.MediaServer
import com.adam.photoframe.airplay.TimingServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Casts to a PAIRED AirPlay 2 receiver over the full video session: pair-verify (encrypted control
 * channel) → RTSP SETUP → open the event channel → RECORD → POST /play → /rate, then a feedback +
 * playback-info keep-alive. Every control-socket call is serialized through [mutex] so the channel's
 * cipher counters stay in order. Mirrors the old caster surface ([casting]/[device]/[start]/[send]/
 * [stop]); [casting] flips true synchronously on [start] so the toolbar label updates at once.
 *
 * DIAGNOSTIC: [start] currently /plays a known Apple HLS sample to validate the whole handshake. Once
 * playback is confirmed, swap to serving the slide as video from [MediaServer]. TODO.
 */
class AirPlay2Caster(private val ctx: Context, private val scope: CoroutineScope) {

    enum class Result { OK, NEEDS_PAIRING, UNREACHABLE, FAILED }

    private val mutex = Mutex()
    private var link: AirPlay2Link? = null
    private var server: MediaServer? = null
    private var timing: TimingServer? = null
    private var event: AirPlay2EventChannel? = null
    private var keepAlive: Job? = null

    var device: AirPlayDevice? = null
        private set
    val casting: Boolean get() = device != null

    private fun idOf(device: AirPlayDevice) = device.txt["deviceid"] ?: device.name

    fun start(device: AirPlayDevice, firstJpeg: ByteArray?, onResult: (Result) -> Unit) {
        stop()
        val id = idOf(device)
        val creds = AirPlayStore.pairing(ctx, id)
        if (creds == null) { onResult(Result.NEEDS_PAIRING); return }
        if (firstJpeg == null) { onResult(Result.FAILED); return }
        this.device = device
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                mutex.withLock {
                    val l = AirPlay2Link(device.host ?: "", device.port)
                    val srv = MediaServer()
                    val tmr = TimingServer()
                    var ev: AirPlay2EventChannel? = null
                    try {
                        l.connect()
                        if (!l.pairVerify(AirPlayStore.clientId(ctx), AirPlayStore.clientLtsk(ctx), creds)) {
                            AirPlayStore.forgetPairing(ctx, id); l.close(); return@withLock Result.NEEDS_PAIRING
                        }
                        val shared = l.verifyShared ?: run { l.close(); return@withLock Result.UNREACHABLE }
                        val p = srv.start(firstJpeg, "image/jpeg")
                        val localUrl = "http://${l.localIp}:$p/media.jpg"
                        val tp = tmr.start()
                        val eventPort = l.setupSession(tp)
                            ?: run { cleanup(l, srv, tmr, null); return@withLock Result.FAILED }
                        val encKey = Hkdf.sha512("Events-Salt", "Events-Read-Encryption-Key", shared)
                        val decKey = Hkdf.sha512("Events-Salt", "Events-Write-Encryption-Key", shared)
                        ev = AirPlay2EventChannel(device.host ?: "", eventPort, encKey, decKey).also { it.start() }
                        l.feedback()
                        if (l.skipRecord) Log.i("AirPlay2", "skipRecord=true — not sending RECORD") else l.record()
                        // DIAGNOSTIC: /play the LOCAL media URL and watch whether the TV connects to fetch it.
                        Log.i("AirPlay2", "DIAG session play local=$localUrl")
                        val status = l.playVideo(localUrl)
                        l.setProperty("isInterestedInDateRange", true)
                        l.setProperty("actionAtItemEnd", 0)
                        l.rate(1.0)
                        val zero = linkedMapOf<String, Any?>("flags" to 0, "value" to 0, "epoch" to 0, "timescale" to 0)
                        l.setProperty("forwardEndTime", zero)
                        l.setProperty("reverseEndTime", zero)
                        if (status in 200..299) {
                            link = l; server = srv; timing = tmr; event = ev
                            Result.OK
                        } else { cleanup(l, srv, tmr, ev); Result.FAILED }
                    } catch (t: Throwable) {
                        Log.w("AirPlay2", "cast start failed", t); cleanup(l, srv, tmr, ev); Result.UNREACHABLE
                    }
                }
            }
            if (result == Result.OK) startKeepAlive() else this@AirPlay2Caster.device = null
            onResult(result)
        }
    }

    /** Swap the served slide. (Only meaningful once we're serving the local video, not the sample.) */
    fun send(jpeg: ByteArray?) {
        val j = jpeg ?: return
        scope.launch { withContext(Dispatchers.IO) { mutex.withLock { server?.update(j, "image/jpeg") } } }
    }

    fun stop() {
        keepAlive?.cancel(); keepAlive = null
        val l = link; val srv = server; val tmr = timing; val ev = event
        link = null; server = null; timing = null; event = null; device = null
        if (l != null || srv != null) scope.launch {
            withContext(Dispatchers.IO) { mutex.withLock { cleanup(l, srv, tmr, ev) } }
        }
    }

    private fun cleanup(l: AirPlay2Link?, srv: MediaServer?, tmr: TimingServer?, ev: AirPlay2EventChannel?) {
        try { ev?.stop() } catch (_: Exception) {}
        try { l?.stopPlay() } catch (_: Exception) {}
        try { l?.close() } catch (_: Exception) {}
        srv?.stop(); tmr?.stop()
    }

    private fun startKeepAlive() {
        keepAlive?.cancel()
        keepAlive = scope.launch {
            var tick = 0
            while (isActive) {
                delay(1000)
                withContext(Dispatchers.IO) {
                    mutex.withLock {
                        val l = link ?: return@withLock
                        try {
                            val info = l.playbackInfo()
                            if (tick % 2 == 0) l.feedback()
                            if (tick == 0 || tick % 5 == 0) Log.i("AirPlay2", "keepalive playback-info keys=${(info)?.keys}")
                        } catch (_: Exception) {}
                    }
                }
                tick++
            }
        }
    }

    companion object {
        private const val SAMPLE_HLS =
            "https://devstreaming-cdn.apple.com/videos/streaming/examples/bipbop_16x9/bipbop_16x9_variant.m3u8"
    }
}
