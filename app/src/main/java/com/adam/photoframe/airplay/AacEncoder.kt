package com.adam.photoframe.airplay

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.nio.ByteBuffer

/**
 * Continuous AAC-LC encoder for the AirPlay live canvas. Fixed 48 kHz stereo: from cast start it emits
 * one ADTS frame (1024 samples) roughly every 21 ms on a wall-clock timeline anchored to [epochNanos]
 * (the SAME epoch the video encoder uses, so audio and video PTS line up). PCM tapped from the player is
 * converted to 48 kHz stereo 16-bit and queued; while a photo is showing or the clip is paused it emits
 * silence, so the TV always has an unbroken audio track (the PMT declares it from the first segment).
 *
 * Output ADTS frames go to [onAdts], which feeds [TsMuxer.feedAudio]. ADTS is self-contained (it carries
 * profile/rate/channels), so the encoder's codec-config output is ignored.
 */
class AacEncoder(
    private val epochNanos: Long,
    private val onAdts: (adts: ByteArray, ptsUs: Long) -> Unit,
) {
    private val sampleRate = 48000
    private val channels = 2
    private val samplesPerFrame = 1024
    private val frameShorts = samplesPerFrame * channels           // interleaved stereo shorts per frame
    private val frameDurUs = samplesPerFrame.toLong() * 1_000_000L / sampleRate   // ~21333 us

    @Volatile private var running = false
    private var thread: Thread? = null
    private var codec: MediaCodec? = null

    // 48 kHz stereo 16-bit interleaved ring (~1 s). Writer: the player's audio tap; reader: encoder loop.
    private val ring = ShortArray(sampleRate * channels)
    private var head = 0; private var count = 0
    private val ringLock = Any()

    // Streaming resampler state (input rate -> 48 kHz), with one carried stereo sample across buffers.
    @Volatile private var inRate = sampleRate
    private var resPos = 0.0
    private var lastL = 0.toShort(); private var lastR = 0.toShort()

    fun start() {
        val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, frameShorts * 2)
        }
        try { c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE); c.start() }
        catch (t: Throwable) { try { c.release() } catch (_: Exception) {}; throw t }
        codec = c
        running = true
        thread = Thread({ loop() }, "airplay-aac").apply { isDaemon = true; start() }
        Log.i(TAG, "aac encoder started 48k stereo")
    }

    fun stop() {
        running = false
        try { thread?.join(1000) } catch (_: Exception) {}
        val c = codec; codec = null
        try { c?.stop() } catch (_: Exception) {}
        try { c?.release() } catch (_: Exception) {}
        Log.i(TAG, "aac encoder stopped")
    }

    // ---- PCM in (from the player's TeeAudioProcessor tap) --------------------------------------

    /** Feed decoded PCM. [pcmFloat] true for 32-bit float, false for 16-bit. Converts to 48 kHz stereo. */
    fun onPcm(buffer: ByteBuffer, rate: Int, ch: Int, pcmFloat: Boolean) {
        if (!running) return
        try {
            val buf = buffer.duplicate().order(java.nio.ByteOrder.LITTLE_ENDIAN)   // Android PCM is LE
            val bytesPer = if (pcmFloat) 4 else 2
            val frames = (buf.remaining()) / (bytesPer * ch)
            if (frames <= 0) return
            val sl = ShortArray(frames); val sr = ShortArray(frames)
            for (i in 0 until frames) {
                val l: Short; val r: Short
                if (pcmFloat) {
                    val a = (buf.float.coerceIn(-1f, 1f) * 32767f).toInt().toShort()
                    val b = if (ch >= 2) (buf.float.coerceIn(-1f, 1f) * 32767f).toInt().toShort() else a
                    for (k in 2 until ch) buf.float   // discard extra channels
                    l = a; r = b
                } else {
                    val a = buf.short
                    val b = if (ch >= 2) buf.short else a
                    for (k in 2 until ch) buf.short
                    l = a; r = b
                }
                sl[i] = l; sr[i] = r
            }
            inRate = if (rate in 8000..192000) rate else sampleRate
            resampleAndQueue(sl, sr, frames)
        } catch (t: Throwable) {
            Log.w(TAG, "onPcm failed: ${t.message}")
        }
    }

    /** Linear-resample a stereo buffer at [inRate] to 48 kHz and push to the ring (carry across calls). */
    private fun resampleAndQueue(sl: ShortArray, sr: ShortArray, n: Int) {
        if (inRate == sampleRate) { push(sl, sr, n); return }
        val ratio = inRate.toDouble() / sampleRate                 // input samples advanced per output sample
        val outL = ArrayList<Short>(((n / ratio) + 2).toInt())
        val outR = ArrayList<Short>(outL.size)
        // resPos is the fractional input index into this call's stream; index -1 means the carried sample.
        while (resPos < n - 1) {
            val i = Math.floor(resPos).toInt()
            val frac = resPos - i
            val l0 = if (i < 0) lastL.toInt() else sl[i].toInt()
            val r0 = if (i < 0) lastR.toInt() else sr[i].toInt()
            val l1 = sl[(i + 1).coerceIn(0, n - 1)].toInt()
            val r1 = sr[(i + 1).coerceIn(0, n - 1)].toInt()
            outL.add((l0 + (l1 - l0) * frac).toInt().toShort())
            outR.add((r0 + (r1 - r0) * frac).toInt().toShort())
            resPos += ratio
        }
        resPos -= n                                                // carry remainder into the next buffer
        lastL = sl[n - 1]; lastR = sr[n - 1]
        if (outL.isNotEmpty()) {
            val al = ShortArray(outL.size) { outL[it] }
            val ar = ShortArray(outR.size) { outR[it] }
            push(al, ar, al.size)
        }
    }

    private fun push(sl: ShortArray, sr: ShortArray, n: Int) = synchronized(ringLock) {
        for (i in 0 until n) {
            if (count + 2 > ring.size) {                           // overflow: drop the oldest stereo pair
                head = (head + 2) % ring.size; count -= 2
            }
            val t = (head + count) % ring.size
            ring[t] = sl[i]; ring[(t + 1) % ring.size] = sr[i]; count += 2
        }
    }

    /** Pull one frame of interleaved stereo shorts, zero-filled (silence) on underflow. */
    private fun pullFrame(out: ShortArray) = synchronized(ringLock) {
        var i = 0
        while (i < frameShorts && count > 0) { out[i++] = ring[head]; head = (head + 1) % ring.size; count-- }
        while (i < frameShorts) out[i++] = 0
    }

    // ---- encode loop ---------------------------------------------------------------------------

    private fun loop() {
        val c = codec ?: return
        val info = MediaCodec.BufferInfo()
        val pcm = ShortArray(frameShorts)
        val bytes = ByteArray(frameShorts * 2)
        val baseUs = (System.nanoTime() - epochNanos) / 1000L
        var frames = 0L
        try {
            while (running) {
                val elapsed = (System.nanoTime() - epochNanos) / 1000L - baseUs
                val target = elapsed / frameDurUs
                while (running && frames <= target) {
                    pullFrame(pcm)
                    var j = 0
                    for (s in pcm) { bytes[j++] = (s.toInt() and 0xFF).toByte(); bytes[j++] = ((s.toInt() shr 8) and 0xFF).toByte() }
                    val ptsUs = baseUs + frames * frameDurUs
                    val inIdx = c.dequeueInputBuffer(5_000)
                    if (inIdx >= 0) {
                        val ib = c.getInputBuffer(inIdx)!!
                        ib.clear(); ib.put(bytes)
                        c.queueInputBuffer(inIdx, 0, bytes.size, ptsUs, 0)
                    }
                    drain(c, info)
                    frames++
                }
                Thread.sleep(4)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "aac loop ended: ${t.message}")
        }
    }

    private fun drain(c: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            val outIdx = c.dequeueOutputBuffer(info, 0)
            if (outIdx < 0) return
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) { c.releaseOutputBuffer(outIdx, false); continue }
            if (info.size > 0) {
                val out = c.getOutputBuffer(outIdx)!!
                out.position(info.offset); out.limit(info.offset + info.size)
                val adts = ByteArray(7 + info.size)
                writeAdtsHeader(adts, info.size)
                out.get(adts, 7, info.size)
                onAdts(adts, info.presentationTimeUs)
            }
            c.releaseOutputBuffer(outIdx, false)
        }
    }

    /** 7-byte ADTS header (AAC-LC, 48 kHz, stereo, no CRC) for an AAC payload of [aacLen] bytes. */
    private fun writeAdtsHeader(h: ByteArray, aacLen: Int) {
        val frameLen = 7 + aacLen
        val freqIdx = 3            // 48000 Hz
        val chanCfg = 2
        h[0] = 0xFF.toByte()
        h[1] = 0xF1.toByte()       // MPEG-4, layer 0, no CRC
        h[2] = (((1) shl 6) or (freqIdx shl 2) or ((chanCfg shr 2) and 0x1)).toByte()   // profile(AAC-LC)=1
        h[3] = (((chanCfg and 0x3) shl 6) or ((frameLen shr 11) and 0x3)).toByte()
        h[4] = ((frameLen shr 3) and 0xFF).toByte()
        h[5] = (((frameLen and 0x7) shl 5) or 0x1F).toByte()
        h[6] = 0xFC.toByte()
    }

    companion object { private const val TAG = "AirPlay2" }
}
