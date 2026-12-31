package com.adam.photoframe.airplay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Bundle
import android.util.Log
import kotlin.random.Random

/**
 * Crop a captured player frame to [aspect] (the clip's width/height) centred, dropping the TextureView's
 * pillar/letterbox bars — the uninitialized GL buffer beside a fit video, which encodes as a green block
 * on the TV. Returns [cap] unchanged when the aspect is unknown or the content already fills the capture.
 */
internal fun cropVideoFrameToContent(cap: Bitmap, aspect: Float?): Bitmap {
    val cw0 = cap.width; val ch0 = cap.height
    // Content rect (centred) after trimming the fit letterbox/pillarbox bars.
    var cw = cw0; var ch = ch0
    if (aspect != null && aspect > 0f) {
        val texAsp = cw0.toFloat() / ch0
        if (aspect > texAsp) ch = (cw0 / aspect).toInt() else cw = (ch0 * aspect).toInt()
    }
    var left = (cw0 - cw) / 2; var top = (ch0 - ch) / 2
    var right = left + cw; var bottom = top + ch
    // The decoder pads the coded frame up to a 16px multiple, so its garbage (a green row/column) sits
    // on the RIGHT and BOTTOM of the content; a hairline of the fit bar can survive on the left/top.
    // Trim hard on the padded edges, thin on the others.
    val thin = maxOf(2, cw0 / 160)
    val pad = maxOf(10, cw0 / 32)      // ~3% covers 16px alignment at any capture size
    left += thin; top += thin; right -= pad; bottom -= pad
    if (right - left < 2 || bottom - top < 2) return cap
    if (left <= 0 && top <= 0 && right >= cw0 && bottom >= ch0) return cap
    return try { Bitmap.createBitmap(cap, left.coerceAtLeast(0), top.coerceAtLeast(0),
        (right - left).coerceAtMost(cw0 - left.coerceAtLeast(0)),
        (bottom - top).coerceAtMost(ch0 - top.coerceAtLeast(0))) } catch (_: Throwable) { cap }
}

/**
 * A continuously-running H.264 encoder for the AirPlay live-canvas. Unlike [PhotoVideo] (which encodes
 * one finite clip per slide), this keeps one encoder alive for the whole cast: it holds the CURRENT
 * slide, re-encodes it frame after frame in real time, and cross-fades to the next slide when
 * [setSlide] is called. The encoded access units are packetized by [TsMuxer] into the live HLS
 * segments [LiveHls] serves, so the TV sees one unbroken stream and slide changes appear in place.
 *
 * It mirrors the frame's look: a single photo gets a slow Ken Burns pan/zoom over a blurred fill, and a
 * 2-up pair is split 50/50 across the (landscape) TV, each half centre-cropped and gently panning.
 *
 * ByteBuffer (YUV420) input, reusing [PhotoVideo]'s colour conversion. Frames are paced to wall-clock
 * time (PTS = elapsed real time) so the live stream tracks real time even if the frame hiccups. When
 * Ken Burns is off and no cross-fade is in flight the composited YUV is cached, so a static slide costs
 * almost nothing; Ken Burns recomposites every frame (that is the motion).
 */
class CanvasEncoder(
    private val width: Int = 1280,
    private val height: Int = 720,
    private val fps: Int = 12,
    private val bitRate: Int = 6_000_000,
    private val slideSeconds: Int = 10,
    private val kenBurns: Boolean = true,
    private val epochNanos: Long = 0L,     // shared wall-clock base so audio PTS line up with video; 0 = own
    onSegment: (index: Int, bytes: ByteArray, durationSec: Double) -> Unit,
) {
    private val w = width - width % 2
    private val h = height - height % 2
    private val muxer = TsMuxer(onSegment)

    private val composite = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(composite)
    private val scratch = ByteArray(w * h * 3 / 2)
    private val pixels = IntArray(w * h)
    private val fitPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val matrix = Matrix()

    @Volatile private var codec: MediaCodec? = null
    private var colorFormat = 0

    /** One shown slide: 1 photo (+ blurred fill) or a 2-up pair, plus its own Ken Burns drift/clock. */
    private class Slide(
        val a: Bitmap, val b: Bitmap?, val bg: Bitmap?,
        val startMs: Long,
        val driftAx: Float, val driftAy: Float, val driftBx: Float, val driftBy: Float,
    ) {
        fun recycle() {
            try { a.recycle() } catch (_: Exception) {}
            try { b?.recycle() } catch (_: Exception) {}
            try { bg?.recycle() } catch (_: Exception) {}
        }
    }

    @Volatile private var cur: Slide? = null
    @Volatile private var prev: Slide? = null
    @Volatile private var fadeStartMs = 0L
    private val fadeMs = 600L

    @Volatile private var cachedYuv: ByteArray? = null     // reused while the slide is static (no Ken Burns)
    @Volatile private var dirty = true

    // Video mode: while a clip plays on the frame its decoded frames are pushed here and shown
    // full-screen (fit) in place of the still slide, so the TV's one stream carries the video too.
    @Volatile private var videoBmp: Bitmap? = null
    @Volatile private var videoActive = false

    @Volatile private var running = false
    private var thread: Thread? = null

    // Request a fresh keyframe (→ a new HLS segment boundary) immediately — set on every slide/video
    // change so the new content starts its own segment and reaches the TV without waiting for the
    // next periodic keyframe.
    @Volatile private var forceSync = false

    /** Start encoding [first] immediately. Safe to call once. */
    fun start(first: Bitmap) {
        val type = MediaFormat.MIMETYPE_VIDEO_AVC
        val c = MediaCodec.createEncoderByType(type)
        try {
            colorFormat = PhotoVideo.chooseColorFormat(c, type)
            val fmt = MediaFormat.createVideoFormat(type, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                // Keyframes are driven manually at SEGMENT_MS (see loop) for ~0.5s HLS segments, which
                // cuts the Apple TV's live-edge lag (it plays ~3 segments behind). This 1s interval is
                // only a safety net in case a device ignores the manual sync requests.
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_BITRATE_MODE,
                    android.media.MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            }
            c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            c.start()
        } catch (t: Throwable) {
            try { c.release() } catch (_: Exception) {}           // don't leak a half-open codec
            throw t
        }
        codec = c
        cur = buildSlide(first, null)
        dirty = true
        running = true
        thread = Thread({ loop() }, "airplay-canvas").apply { isDaemon = true; start() }
        Log.i(TAG, "canvas encoder started ${w}x$h @${fps}fps kenBurns=$kenBurns")
    }

    /**
     * Cross-fade to a new slide: [a] alone (single, blurred fill) or [a]+[b] split 50/50 (2-up).
     * Owns copies of the bitmaps so it is safe against the caller recycling/reusing the originals.
     * Called from the cast path on each slide change; returns at once.
     */
    @Synchronized
    fun setSlide(a: Bitmap, b: Bitmap?) {
        if (!running) return
        val next = buildSlide(a, b)
        val old = prev
        prev = cur
        cur = next
        fadeStartMs = System.currentTimeMillis()
        dirty = true
        forceSync = true   // new photo → start a fresh segment so the TV shows it fast
        old?.recycle()   // the slide from two swaps ago; its fade finished long before now
    }

    /** Push one decoded video frame; shown full-screen (fit) until [clearVideo]. Owns a scaled copy.
     *  The caller has already cropped off the player's bars/edge padding (see cropVideoFrameToContent). */
    @Synchronized
    fun setVideoFrame(src: Bitmap) {
        if (!running) return
        val copy = try { copyScaled(src, COPY_LONG) } catch (_: Throwable) { return }
        val old = videoBmp
        if (!videoActive) forceSync = true   // photo → video: start a fresh segment at the switch
        videoBmp = copy; videoActive = true; dirty = true
        old?.let { try { it.recycle() } catch (_: Exception) {} }
    }

    /** Feed one AAC (ADTS) frame into the live stream's TS muxer, alongside the video it already carries. */
    fun feedAudio(adts: ByteArray, ptsUs: Long) {
        try { muxer.feedAudio(adts, ptsUs) } catch (_: Throwable) {}
    }

    /** Leave video mode; the next [setSlide] resumes the photo slideshow.
     *  Freezes the clip's FINAL frame as the current still so the TV holds on it — exactly like the
     *  frame, which pauses on the last frame and dissolves the next photo over it. Without this the
     *  still layer snaps back to [cur] (the photo shown BEFORE the clip), flashing that stale photo
     *  between/after videos — the "falls back to one photo between streams" bug. */
    @Synchronized
    fun clearVideo() {
        if (!running || !videoActive) return
        val last = videoBmp
        val frozen = if (last != null && !last.isRecycled)
            try { buildSlide(last, null) } catch (_: Throwable) { null } else null
        if (frozen != null) {
            prev?.recycle(); prev = null
            cur?.recycle(); cur = frozen
            fadeStartMs = 0L   // already on screen as the live clip's last frame — no fade-in
        }
        videoActive = false; dirty = true; forceSync = true   // video → photo: fresh segment at the switch
        videoBmp = null
        last?.let { try { it.recycle() } catch (_: Exception) {} }
    }

    fun stop() {
        running = false
        try { thread?.join(1500) } catch (_: Exception) {}
        val c = codec; codec = null
        try { c?.stop() } catch (_: Exception) {}
        try { c?.release() } catch (_: Exception) {}
        try { composite.recycle() } catch (_: Exception) {}
        cur?.recycle(); prev?.recycle(); cur = null; prev = null
        videoBmp?.let { try { it.recycle() } catch (_: Exception) {} }; videoBmp = null
        Log.i(TAG, "canvas encoder stopped")
    }

    // ---- compositing -------------------------------------------------------------------------

    private fun loop() {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        val startNanos = if (epochNanos != 0L) epochNanos else System.nanoTime()
        val frameDurMs = 1000L / fps
        var nextFrameMs = 0L
        var lastSyncMs = 0L
        try {
            while (running) {
                // Pace to wall-clock so PTS tracks real time (live). If compositing can't keep up the
                // sleep is simply skipped — the stream stays live at a lower frame rate.
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                if (elapsedMs < nextFrameMs) Thread.sleep((nextFrameMs - elapsedMs).coerceIn(1, frameDurMs))
                nextFrameMs += frameDurMs
                val ptsUs = (System.nanoTime() - startNanos) / 1000L

                // Ask the encoder for a keyframe on a change or every SEGMENT_MS, so segments stay short.
                val now = (System.nanoTime() - startNanos) / 1_000_000L
                if (forceSync || now - lastSyncMs >= SEGMENT_MS) {
                    forceSync = false; lastSyncMs = now
                    try { c.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) } catch (_: Throwable) {}
                }

                val yuv = composeFrame()
                val inIdx = c.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = c.getInputBuffer(inIdx)!!
                    buf.clear(); buf.put(yuv)
                    c.queueInputBuffer(inIdx, 0, yuv.size, ptsUs, 0)
                }
                drain(c, info, endOfStream = false)
            }
            val inIdx = c.dequeueInputBuffer(10_000)
            if (inIdx >= 0) c.queueInputBuffer(inIdx, 0, 0,
                (System.nanoTime() - startNanos) / 1000L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(c, info, endOfStream = true)
            muxer.flush()
        } catch (t: Throwable) {
            Log.w(TAG, "canvas loop ended: ${t.message}")
        }
    }

    private fun drain(c: MediaCodec, info: MediaCodec.BufferInfo, endOfStream: Boolean) {
        val deadline = System.nanoTime() + 600_000_000L
        while (!endOfStream || System.nanoTime() < deadline) {
            val outIdx = c.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) { if (!endOfStream) return else continue }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue   // SPS/PPS taken from CODEC_CONFIG below
            if (outIdx < 0) return
            val out = c.getOutputBuffer(outIdx)!!
            out.position(info.offset); out.limit(info.offset + info.size)
            val data = ByteArray(info.size); out.get(data)
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                muxer.setCodecConfig(data)                              // SPS+PPS, Annex-B
            } else if (info.size > 0) {
                val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                muxer.feed(data, info.presentationTimeUs, key)
            }
            c.releaseOutputBuffer(outIdx, false)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        }
    }

    /** Compose the current frame (static slide, or a cross-fade), caching the static non-motion case. */
    @Synchronized
    private fun composeFrame(): ByteArray {
        if (videoActive) {                                                 // clip playing: show its frames
            canvas.drawColor(Color.BLACK)
            val vb = videoBmp
            if (vb != null && !vb.isRecycled)
                drawKenBurns(vb, 0f, 0f, w.toFloat(), h.toFloat(), crop = false, 0f, 0f, 0f, 0f, 255)
            composite.getPixels(pixels, 0, w, 0, 0, w, h)
            return PhotoVideo.argbToYuv(pixels, w, h, colorFormat, scratch)
        }
        val fading = prev != null && (System.currentTimeMillis() - fadeStartMs) < fadeMs
        if (!kenBurns && !fading && !dirty) cachedYuv?.let { return it }   // steady state: reuse

        canvas.drawColor(Color.BLACK)
        if (fading) {
            val t = ((System.currentTimeMillis() - fadeStartMs).toFloat() / fadeMs).coerceIn(0f, 1f)
            prev?.let { drawSlide(it, (255 * (1f - t)).toInt()) }
            cur?.let { drawSlide(it, (255 * t).toInt()) }
        } else {
            prev?.recycle()
            prev = null
            cur?.let { drawSlide(it, 255) }
        }
        composite.getPixels(pixels, 0, w, 0, 0, w, h)
        val yuv = PhotoVideo.argbToYuv(pixels, w, h, colorFormat, scratch)
        if (!kenBurns && !fading) { cachedYuv = yuv; dirty = false }
        return yuv
    }

    /** Ken Burns progress for a slide: 0 at its start, easing to 1 over the slide interval. */
    private fun progress(s: Slide): Float {
        if (!kenBurns) return 0f
        val p = ((System.currentTimeMillis() - s.startMs).toFloat() / (slideSeconds * 1000f)).coerceIn(0f, 1f)
        return p * p * (3f - 2f * p)   // smoothstep ease-in-out
    }

    private fun drawSlide(s: Slide, alpha: Int) {
        val e = progress(s)
        if (s.b == null) {
            // Single photo fit-centred on plain black (no blurred fill), with a slow Ken Burns move.
            drawKenBurns(s.a, 0f, 0f, w.toFloat(), h.toFloat(), crop = false, e, s.driftAx, s.driftAy, ZOOM_SINGLE, alpha)
        } else {
            val half = w / 2f
            drawKenBurns(s.a, 0f, 0f, half, h.toFloat(), crop = true, e, s.driftAx, s.driftAy, ZOOM_HALF, alpha)
            drawKenBurns(s.b, half, 0f, w.toFloat(), h.toFloat(), crop = true, e, s.driftBx, s.driftBy, ZOOM_HALF, alpha)
        }
    }

    /** Draw [src] into dest rect with centre-crop (crop) or fit, plus a Ken Burns zoom+drift by ease [e]. */
    private fun drawKenBurns(
        src: Bitmap, dl: Float, dt: Float, dr: Float, db: Float,
        crop: Boolean, e: Float, driftX: Float, driftY: Float, zoom: Float, alpha: Int,
    ) {
        if (src.isRecycled) return
        val dw = dr - dl; val dh = db - dt
        val base = if (crop) maxOf(dw / src.width, dh / src.height) else minOf(dw / src.width, dh / src.height)
        val scale = base * (1f + zoom * e)
        val sw = src.width * scale; val sh = src.height * scale
        val cx = dl + dw / 2f + driftX * e
        val cy = dt + dh / 2f + driftY * e
        matrix.reset(); matrix.postScale(scale, scale); matrix.postTranslate(cx - sw / 2f, cy - sh / 2f)
        val save = canvas.save()
        canvas.clipRect(dl, dt, dr, db)
        fitPaint.alpha = alpha
        try { canvas.drawBitmap(src, matrix, fitPaint) } catch (_: Exception) {}
        canvas.restoreToCount(save)
    }

    // ---- slide construction (owns its bitmaps) -----------------------------------------------

    private fun buildSlide(a: Bitmap, b: Bitmap?): Slide {
        val now = System.currentTimeMillis()
        return if (b == null) {
            Slide(copyScaled(a, COPY_LONG), null, null, now,
                rnd(DRIFT), rnd(DRIFT * 0.7f), 0f, 0f)
        } else {
            Slide(copyScaled(a, HALF_LONG), copyScaled(b, HALF_LONG), null, now,
                rnd(DRIFT), rnd(DRIFT * 0.7f), rnd(DRIFT), rnd(DRIFT * 0.7f))
        }
    }

    private fun rnd(span: Float) = (Random.nextFloat() - 0.5f) * span

    /** An owned ARGB_8888 copy of [src] scaled so its long side is at most [maxLong]. Never aliases src. */
    private fun copyScaled(src: Bitmap, maxLong: Int): Bitmap {
        val s = minOf(1f, maxLong.toFloat() / maxOf(src.width, src.height))
        val nw = maxOf(1, (src.width * s).toInt()); val nh = maxOf(1, (src.height * s).toInt())
        val out = Bitmap.createScaledBitmap(src, nw, nh, true)
        return if (out === src) src.copy(Bitmap.Config.ARGB_8888, false) else out
    }

    companion object {
        private const val TAG = "AirPlay2"
        /** Target HLS segment length. The TV plays ~3 segments behind the live edge, so this ≈ the
         *  per-photo lag; ~0.5s keeps it responsive without over-fragmenting the stream. */
        private const val SEGMENT_MS = 500L
        private const val ZOOM_SINGLE = 0.10f
        private const val ZOOM_HALF = 0.08f
        private const val DRIFT = 44f            // px of pan over a slide
        private const val COPY_LONG = 1280       // cap for a single photo copy
        private const val HALF_LONG = 760        // cap for each half of a 2-up
    }
}
