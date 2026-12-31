package com.adam.photoframe.airplay

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.io.File

/**
 * Encodes a still bitmap into a short H.264 MP4 the Apple TV can play through the AirPlay play queue.
 * The queue is an AVPlayer-style media queue, so a still JPEG won't show — we render the slide onto a
 * black 16:9 canvas (aspect-fit, so portrait photos pillarbox) and emit a few seconds of that one
 * static frame. Static frames compress to almost nothing, so even a long clip is tiny and fast.
 *
 * ByteBuffer (YUV420) input is used rather than a GL input Surface to avoid an EGL pipeline — the slide
 * is converted to YUV once and the same buffer is submitted for every frame with an advancing PTS.
 */
object PhotoVideo {
    private const val TAG = "AirPlay2"

    /** Encode [src] fit onto a [width]x[height] black canvas as [seconds] of H.264 at [fps]. */
    fun encode(src: Bitmap, width: Int = 1920, height: Int = 1080, seconds: Int = 30, fps: Int = 12): ByteArray {
        val w = width - width % 2
        val h = height - height % 2
        val frame = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        Canvas(frame).apply {
            drawColor(Color.BLACK)
            val scale = minOf(w.toFloat() / src.width, h.toFloat() / src.height)
            val dw = src.width * scale; val dh = src.height * scale
            val left = (w - dw) / 2f; val top = (h - dh) / 2f
            drawBitmap(src, null, RectF(left, top, left + dw, top + dh), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        val pixels = IntArray(w * h)
        frame.getPixels(pixels, 0, w, 0, 0, w, h)
        frame.recycle()   // ~8 MB at 1080p; done with it, don't wait on GC between slides

        val type = MediaFormat.MIMETYPE_VIDEO_AVC
        val tmp = File.createTempFile("cloudycast", ".mp4")
        val codec = MediaCodec.createEncoderByType(type)
        var muxer: MediaMuxer? = null
        try {
            val colorFormat = chooseColorFormat(codec, type)
            val fmt = MediaFormat.createVideoFormat(type, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
                setInteger(MediaFormat.KEY_BIT_RATE, 8_000_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            }
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            val yuv = argbToYuv(pixels, w, h, colorFormat)

            muxer = MediaMuxer(tmp.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val mux = muxer!!
            var trackIndex = -1
            var muxerStarted = false
            val info = MediaCodec.BufferInfo()
            val totalFrames = seconds * fps
            val frameDurUs = 1_000_000L / fps
            var frameIndex = 0
            var inputDone = false
            var outputDone = false
            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000)
                    if (inIdx >= 0) {
                        if (frameIndex < totalFrames) {
                            val buf = codec.getInputBuffer(inIdx)!!
                            buf.clear(); buf.put(yuv)
                            codec.queueInputBuffer(inIdx, 0, yuv.size, frameIndex * frameDurUs, 0)
                            frameIndex++
                        } else {
                            codec.queueInputBuffer(inIdx, 0, 0, frameIndex * frameDurUs,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        }
                    }
                }
                val outIdx = codec.dequeueOutputBuffer(info, 10_000)
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIndex = mux.addTrack(codec.outputFormat); mux.start(); muxerStarted = true
                } else if (outIdx >= 0) {
                    val out = codec.getOutputBuffer(outIdx)!!
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                    if (info.size > 0 && muxerStarted) {
                        out.position(info.offset); out.limit(info.offset + info.size)
                        mux.writeSampleData(trackIndex, out, info)
                    }
                    codec.releaseOutputBuffer(outIdx, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                }
            }
            val bytes = tmp.readBytes()
            Log.i(TAG, "photo->video ${w}x$h ${seconds}s@${fps} cf=$colorFormat -> ${bytes.size}B")
            return bytes
        } finally {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            try { muxer?.stop() } catch (_: Exception) {}
            muxer?.release()
            tmp.delete()   // always clean up the temp mp4, including on an encode failure
        }
    }

    internal fun chooseColorFormat(codec: MediaCodec, type: String): Int {
        val caps = codec.codecInfo.getCapabilitiesForType(type)
        val supported = caps.colorFormats.toSet()
        val planar = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        val semi = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
        return when {
            supported.contains(semi) -> semi
            supported.contains(planar) -> planar
            else -> semi
        }
    }

    /** ARGB_8888 pixels → YUV420 (NV12 for SemiPlanar, I420 for Planar), BT.601 limited range. */
    internal fun argbToYuv(pixels: IntArray, w: Int, h: Int, colorFormat: Int, out: ByteArray = ByteArray(w * h * 3 / 2)): ByteArray {
        val semiPlanar = colorFormat != MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
        val ySize = w * h
        require(out.size >= ySize + ySize / 2)
        var yi = 0
        for (j in 0 until h) {
            for (i in 0 until w) {
                val p = pixels[j * w + i]
                val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                out[yi++] = clamp(((66 * r + 129 * g + 25 * b + 128) shr 8) + 16)
            }
        }
        if (semiPlanar) {
            var uv = ySize
            for (j in 0 until h step 2) {
                for (i in 0 until w step 2) {
                    val p = pixels[j * w + i]
                    val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                    out[uv++] = clamp(((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)  // U
                    out[uv++] = clamp(((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)   // V
                }
            }
        } else {
            var ui = ySize
            var vi = ySize + ySize / 4
            for (j in 0 until h step 2) {
                for (i in 0 until w step 2) {
                    val p = pixels[j * w + i]
                    val r = (p shr 16) and 0xFF; val g = (p shr 8) and 0xFF; val b = p and 0xFF
                    out[ui++] = clamp(((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128)
                    out[vi++] = clamp(((112 * r - 94 * g - 18 * b + 128) shr 8) + 128)
                }
            }
        }
        return out
    }

    private fun clamp(v: Int): Byte = (if (v < 0) 0 else if (v > 255) 255 else v).toByte()
}
