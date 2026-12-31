package com.adam.photoframe

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Log
import com.adam.photoframe.airplay.AirPlay2EventChannel
import com.adam.photoframe.airplay.AirPlay2Link
import com.adam.photoframe.airplay.AirPlayDevice
import com.adam.photoframe.airplay.AirPlayStore
import com.adam.photoframe.airplay.AacEncoder
import com.adam.photoframe.airplay.CanvasEncoder
import com.adam.photoframe.airplay.Hkdf
import com.adam.photoframe.airplay.LiveHls
import com.adam.photoframe.airplay.MediaServer
import com.adam.photoframe.airplay.PhotoVideo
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

    // Live-canvas mode: one continuous HLS stream of the slideshow (instant swaps, no per-clip loop)
    // instead of a fresh MP4 per slide. Flip to false to fall back to the proven clip path.
    private val LIVE_CANVAS = true

    private val mutex = Mutex()
    @Volatile private var link: AirPlay2Link? = null
    @Volatile private var server: MediaServer? = null
    @Volatile private var timing: TimingServer? = null
    @Volatile private var event: AirPlay2EventChannel? = null
    @Volatile private var hls: LiveHls? = null
    @Volatile private var encoder: CanvasEncoder? = null
    @Volatile private var audio: AacEncoder? = null
    @Volatile private var keepAlive: Job? = null
    // Bumped by every start()/stop(); an in-flight start publishes its session only if its generation
    // still matches, so a stop during the handshake can't leave an orphaned (un-cleanable) session.
    @Volatile private var generation = 0
    // Resource teardown must outlive the Activity's cancelled lifecycleScope.
    private val teardown = CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO)

    @Volatile private var mediaBase = ""   // http://<frame-ip>:<port>/slide.mp4
    @Volatile private var seq = 0          // bumped each loop so the TV refetches (cache-bust)
    @Volatile private var lastRequeue = 0L
    @Volatile private var clipSeconds = 10 // clip length ≈ the frame's slide interval, so the one
                                           // unavoidable reload blink lands at the slide transition

    private fun url() = "$mediaBase?v=$seq"

    private var countedCasting = false
    var device: AirPlayDevice? = null
        private set(value) {
            field = value
            val now = value != null
            if (now != countedCasting) { countedCasting = now; CastState.update(now) }   // keep the global flag in step
        }
    val casting: Boolean get() = device != null

    private fun idOf(device: AirPlayDevice) = device.txt["deviceid"] ?: device.name

    fun start(device: AirPlayDevice, firstJpeg: ByteArray?, slideSeconds: Int, onResult: (Result) -> Unit) {
        stop()
        val id = idOf(device)
        val creds = AirPlayStore.pairing(ctx, id)
        if (creds == null) { onResult(Result.NEEDS_PAIRING); return }
        if (firstJpeg == null) { onResult(Result.FAILED); return }
        clipSeconds = slideSeconds.coerceIn(5, 60)
        this.device = device
        val myGen = generation
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                mutex.withLock {
                    val l = AirPlay2Link(device.host ?: "", device.port)
                    val srv = MediaServer()
                    val tmr = TimingServer()
                    var ev: AirPlay2EventChannel? = null
                    var enc: CanvasEncoder? = null
                    var au: AacEncoder? = null
                    var lv: LiveHls? = null
                    try {
                        l.connect()
                        if (!l.pairVerify(AirPlayStore.clientId(ctx), AirPlayStore.clientLtsk(ctx), creds)) {
                            AirPlayStore.forgetPairing(ctx, id); l.close(); return@withLock Result.NEEDS_PAIRING
                        }
                        val shared = l.verifyShared ?: run { l.close(); return@withLock Result.UNREACHABLE }
                        val bmp = BitmapFactory.decodeByteArray(firstJpeg, 0, firstJpeg.size)
                            ?: run { cleanup(l, srv, tmr, null, null, null); return@withLock Result.FAILED }
                        if (LIVE_CANVAS) {
                            // One continuous HLS stream: start the encoder + server now; it builds .ts
                            // segments in the background while the rest of the handshake runs.
                            lv = LiveHls()
                            val server = lv!!
                            val kenBurns = try { Prefs(ctx).transition == 0 } catch (_: Exception) { true }
                            val epoch = System.nanoTime()      // shared base so video + audio PTS align
                            enc = CanvasEncoder(slideSeconds = slideSeconds, kenBurns = kenBurns, epochNanos = epoch,
                                onSegment = { i, b, dur -> server.addSegment(i, b, dur) })
                            val hp = server.start()
                            enc!!.start(bmp)
                            // Continuous AAC alongside the video; audio failure must not sink the cast.
                            try {
                                val encRef = enc!!
                                val a = AacEncoder(epoch) { adts, pts -> encRef.feedAudio(adts, pts) }
                                a.start(); au = a; CastAudio.attach(a)
                            } catch (t: Throwable) { Log.w("AirPlay2", "aac start failed", t) }
                            mediaBase = "http://${l.localIp}:$hp/live.m3u8"; seq = 0
                        } else {
                            val p = srv.start(PhotoVideo.encode(bmp, seconds = clipSeconds), "video/mp4")
                            mediaBase = "http://${l.localIp}:$p/slide.mp4"; seq = 0
                        }
                        val tp = tmr.start()
                        val eventPort = l.setupSession(tp)
                            ?: run { cleanup(l, srv, tmr, null, enc, lv, au); return@withLock Result.FAILED }
                        val encKey = Hkdf.sha512("Events-Salt", "Events-Read-Encryption-Key", shared)
                        val decKey = Hkdf.sha512("Events-Salt", "Events-Write-Encryption-Key", shared)
                        ev = AirPlay2EventChannel(device.host ?: "", eventPort, encKey, decKey, onEvent = ::onTvEvent)
                            .also { it.start() }
                        // Modern play-queue path: GET /info (psi) → RECORD → type-130 stream → POST /command.
                        val psi = l.info()?.get("psi") as? String
                        Log.i("AirPlay2", "psi=$psi")
                        l.record()
                        if (!l.setupStream(psi)) { cleanup(l, srv, tmr, ev, enc, lv, au); return@withLock Result.FAILED }
                        // Live HLS needs a few segments before the TV will start; wait briefly.
                        lv?.let { var waited = 0; while (it.ready < 3 && waited < 7000) { Thread.sleep(150); waited += 150 }
                            Log.i("AirPlay2", "live segments ready=${it.ready} after ${waited}ms") }
                        val status = l.playQueue(url())
                        if (status in 200..299) {
                            // A stop()/new start() during the handshake invalidated this session: tear
                            // down the locals we just built instead of publishing an orphan.
                            val accepted = synchronized(this@AirPlay2Caster) {
                                if (myGen != generation) false else {
                                    link = l; server = srv; timing = tmr; event = ev
                                    encoder = enc; hls = lv; audio = au
                                    true
                                }
                            }
                            if (accepted) Result.OK else {
                                cleanup(l, srv, tmr, ev, enc, lv, au)
                                Result.FAILED
                            }
                        } else { cleanup(l, srv, tmr, ev, enc, lv, au); Result.FAILED }
                    } catch (t: Throwable) {
                        Log.w("AirPlay2", "cast start failed", t); cleanup(l, srv, tmr, ev, enc, lv, au); Result.UNREACHABLE
                    }
                }
            }
            if (myGen != generation) return@launch
            if (result == Result.OK) startKeepAlive()
            else this@AirPlay2Caster.device = null
            onResult(result)
        }
    }

    /**
     * Swap the live slide to [a] (single) or [a]+[b] (2-up, split 50/50 on the TV). Preferred over
     * [send]: it hands the encoder the full-res bitmaps so Ken Burns and the 2-up split stay crisp.
     */
    fun sendSlide(a: Bitmap?, b: Bitmap?) {
        val first = a ?: return
        scope.launch {
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    try {
                        link ?: return@withLock
                        val enc = encoder
                        if (enc != null) {
                            enc.setSlide(first, b)
                            Log.i("AirPlay2", "sendSlide(): live slide swapped two=${b != null}")
                        } else {
                            val srv = server ?: return@withLock
                            srv.update(PhotoVideo.encode(first, seconds = clipSeconds), "video/mp4")
                            Log.i("AirPlay2", "sendSlide(): clip bytes updated (shows at next loop)")
                        }
                    } catch (t: Throwable) {
                        // Never crash the HOME launcher from here.
                        Log.w("AirPlay2", "sendSlide() failed", t)
                    }
                }
            }
        }
    }

    /** Push one decoded video frame to the live canvas (called ~10fps from the frame while a clip plays).
     *  Cheap + thread-safe; no coroutine. The encoder copies the bitmap, so the caller may reuse it. */
    fun sendVideoFrame(frame: Bitmap?) {
        val f = frame ?: return
        try { encoder?.setVideoFrame(f) } catch (t: Throwable) { Log.w("AirPlay2", "sendVideoFrame failed", t) }
    }

    /** Leave video mode; the next [sendSlide] resumes the photo slideshow on the TV. */
    fun endVideo() {
        try { encoder?.clearVideo() } catch (_: Throwable) {}
    }

    /** Swap the slide: re-encode to video, update the served bytes, and re-queue so the TV refetches. */
    fun send(jpeg: ByteArray?) {
        val j = jpeg ?: return
        scope.launch {
            withContext(Dispatchers.IO) {
                mutex.withLock {
                    try {
                        link ?: return@withLock
                        val enc = encoder
                        if (enc != null) {
                            // Live canvas: cross-fade the running stream to the new slide in place —
                            // no re-queue, no reload, the TV just sees the stream's content change.
                            val bmp = BitmapFactory.decodeByteArray(j, 0, j.size) ?: return@withLock
                            enc.setSlide(bmp, null)
                            Log.i("AirPlay2", "send(): live slide swapped")
                        } else {
                            val srv = server ?: return@withLock
                            val bmp = BitmapFactory.decodeByteArray(j, 0, j.size) ?: return@withLock
                            // Clip path: update the served clip; the per-loop re-queue refetches it.
                            srv.update(PhotoVideo.encode(bmp, seconds = clipSeconds), "video/mp4")
                            Log.i("AirPlay2", "send(): slide bytes updated (shows at next loop)")
                        }
                    } catch (t: Throwable) {
                        // Never let an encoder/OOM failure escape the coroutine — this app is the HOME
                        // launcher, so an uncaught throw here would crash the whole frame.
                        Log.w("AirPlay2", "send() failed", t)
                    }
                }
            }
        }
    }

    /** React to TV playback events: loop the clip (or re-show the slide) when the item ends. */
    private fun onTvEvent(ev: Map<*, *>) {
        if (encoder != null) return   // live stream is continuous — no end-of-item loop to re-queue
        val name = ev["name"] as? String
        val type = ev["type"] as? String
        val ended = name == "itemPlayedToEnd" || (type == "playbackState" && (name == "stopped" || name == "idle"))
        if (ended) requeue()
    }

    private fun requeue() {
        val now = System.currentTimeMillis()
        if (now - lastRequeue < 1500) return   // debounce bursts of end/stop events
        lastRequeue = now
        scope.launch {
            withContext(Dispatchers.IO) {
                mutex.withLock { Log.i("AirPlay2", "requeue (loop) ${url()}"); try { link?.playQueue(url()) } catch (_: Exception) {} }
            }
        }
    }

    @Synchronized fun stop() {
        generation++   // invalidate any in-flight start() so it can't publish an orphaned session
        keepAlive?.cancel(); keepAlive = null
        val l = link; val srv = server; val tmr = timing; val ev = event; val enc = encoder; val lv = hls; val au = audio
        link = null; server = null; timing = null; event = null; encoder = null; hls = null; audio = null; device = null
        if (l == null && srv == null && tmr == null && ev == null && enc == null && lv == null && au == null) return
        teardown.launch {
            // A blocked HTTP request can hold the mutex. Closing its socket releases the reader.
            val watchdog = launch { delay(3000); l?.close() }
            try { cleanup(l, srv, tmr, ev, enc, lv, au) }
            finally { watchdog.cancel() }
        }
    }

    private fun cleanup(l: AirPlay2Link?, srv: MediaServer?, tmr: TimingServer?, ev: AirPlay2EventChannel?,
                        enc: CanvasEncoder? = null, lv: LiveHls? = null, au: AacEncoder? = null) {
        try { au?.let { CastAudio.detach(it); it.stop() } } catch (_: Exception) {}
        try { enc?.stop() } catch (_: Exception) {}   // stop the encoder thread first (it feeds lv)
        try { lv?.stop() } catch (_: Exception) {}
        try { ev?.stop() } catch (_: Exception) {}
        // A stop cannot wait on a handshake already holding this mutex.
        if (mutex.tryLock()) {
            try { l?.stopPlay() } catch (_: Exception) {} finally { mutex.unlock() }
        }
        try { l?.close() } catch (_: Exception) {}
        srv?.stop(); tmr?.stop()
    }

    private fun startKeepAlive() {
        keepAlive?.cancel()
        keepAlive = scope.launch {
            while (isActive) {
                delay(2000)
                withContext(Dispatchers.IO) {
                    mutex.withLock {
                        val l = link ?: return@withLock
                        try { l.feedback() } catch (_: Exception) {}
                    }
                }
            }
        }
    }
}
