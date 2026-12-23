package com.adam.photoframe.airplay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaFormat
import android.util.Log

/**
 * A continuously-running H.264 encoder for the AirPlay live-canvas. Unlike [PhotoVideo] (which encodes
 * one finite clip per slide), this keeps one encoder alive for the whole cast: it holds the CURRENT
 * slide, re-encodes it frame after frame in real time, and cross-fades to the next slide when
 * [setSlide] is called. The encoded access units are packetized by [TsMuxer] into the live HLS
 * segments [LiveHls] serves, so the TV sees one unbroken stream and slide changes appear in place.
 *
 * ByteBuffer (YUV420) input, reusing [PhotoVideo]'s colour conversion. Frames are paced to wall-clock
 * time (PTS = elapsed real time) so the live stream tracks real time even if the frame hiccups. While
 * a slide is static the composited YUV is cached, so the steady state is cheap on this weak hardware;
 * only the brief cross-fade window does per-frame compositing.
 */
class CanvasEncoder(
    private val width: Int = 1280,
    private val height: Int = 720,
    private val fps: Int = 12,
    private val bitRate: Int = 6_000_000,
    onSegment: (index: Int, bytes: ByteArray, durationSec: Double) -> Unit,
) {
    private val w = width - width % 2
    private val h = height - height % 2
    private val muxer = TsMuxer(onSegment)

    private val composite = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(composite)
    private val pixels = IntArray(w * h)
    private val fitPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    @Volatile private var codec: MediaCodec? = null
    private var colorFormat = 0

    // Current + outgoing slide and the cross-fade clock.
    @Volatile private var curSlide: Bitmap? = null
    @Volatile private var prevSlide: Bitmap? = null
    @Volatile private var fadeStartMs = 0L
    private val fadeMs = 420L

    @Volatile private var cachedYuv: ByteArray? = null     // reused while the slide is static
    @Volatile private var dirty = true                      // recompose needed (new slide / mid-fade)

    @Volatile private var running = false
    private var thread: Thread? = null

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
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)      // ~1s IDR → ~1s HLS segments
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
        curSlide = first; dirty = true
        running = true
        thread = Thread({ loop() }, "airplay-canvas").apply { isDaemon = true; start() }
        Log.i(TAG, "canvas encoder started ${w}x$h @${fps}fps")
    }

    /** Cross-fade to [next]. Called from the cast path on each slide change; returns at once. */
    fun setSlide(next: Bitmap) {
        prevSlide = curSlide
        curSlide = next
        fadeStartMs = System.currentTimeMillis()
        dirty = true
    }

    fun stop() {
        running = false
        try { thread?.join(1500) } catch (_: Exception) {}
        val c = codec; codec = null
        try { c?.stop() } catch (_: Exception) {}
        try { c?.release() } catch (_: Exception) {}
        try { composite.recycle() } catch (_: Exception) {}
        Log.i(TAG, "canvas encoder stopped")
    }

    private fun loop() {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        val startNanos = System.nanoTime()
        val frameDurMs = 1000L / fps
        var nextFrameMs = 0L
        try {
            while (running) {
                // Pace to wall-clock so PTS tracks real time (live).
                val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L
                if (elapsedMs < nextFrameMs) { Thread.sleep((nextFrameMs - elapsedMs).coerceIn(1, frameDurMs)); }
                nextFrameMs += frameDurMs
                val ptsUs = (System.nanoTime() - startNanos) / 1000L

                val yuv = composeFrame()
                val inIdx = c.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val buf = c.getInputBuffer(inIdx)!!
                    buf.clear(); buf.put(yuv)
                    c.queueInputBuffer(inIdx, 0, yuv.size, ptsUs, 0)
                }
                drain(c, info, endOfStream = false)
            }
            // flush the tail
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
        while (true) {
            val outIdx = c.dequeueOutputBuffer(info, if (endOfStream) 10_000 else 0)
            if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) { if (!endOfStream) return else continue }
            if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // SPS/PPS also arrive here via outputFormat csd-0/csd-1 on some devices; we instead
                // capture them from the CODEC_CONFIG buffer below, which is universal.
                continue
            }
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

    /** Compose the current frame (static slide, or a cross-fade) into YUV, caching the static case. */
    private fun composeFrame(): ByteArray {
        val fading = prevSlide != null && (System.currentTimeMillis() - fadeStartMs) < fadeMs
        if (!fading && !dirty) cachedYuv?.let { return it }           // steady state: reuse

        canvas.drawColor(Color.BLACK)
        if (fading) {
            val t = ((System.currentTimeMillis() - fadeStartMs).toFloat() / fadeMs).coerceIn(0f, 1f)
            prevSlide?.let { drawFit(it, (255 * (1f - t)).toInt()) }
            curSlide?.let { drawFit(it, (255 * t).toInt()) }
        } else {
            prevSlide = null
            curSlide?.let { drawFit(it, 255) }
        }
        composite.getPixels(pixels, 0, w, 0, 0, w, h)
        val yuv = PhotoVideo.argbToYuv(pixels, w, h, colorFormat)
        if (!fading) { cachedYuv = yuv; dirty = false }               // cache once the fade settles
        return yuv
    }

    private fun drawFit(src: Bitmap, alpha: Int) {
        val scale = minOf(w.toFloat() / src.width, h.toFloat() / src.height)
        val dw = src.width * scale; val dh = src.height * scale
        val left = (w - dw) / 2f; val top = (h - dh) / 2f
        fitPaint.alpha = alpha
        canvas.drawBitmap(src, null, RectF(left, top, left + dw, top + dh), fitPaint)
    }

    companion object { private const val TAG = "AirPlay2" }
}
