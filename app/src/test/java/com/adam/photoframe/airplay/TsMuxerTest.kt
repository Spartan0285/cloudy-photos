package com.adam.photoframe.airplay

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/**
 * Local validation harness for [TsMuxer] (pure-JVM). Reads a real H.264 Annex-B elementary stream,
 * mimics how CanvasEncoder feeds the muxer (SPS/PPS once via setCodecConfig, then frame access units),
 * and writes the resulting .ts segments to disk so they can be checked with ffprobe/ffplay.
 *
 * Input/output paths come from system properties (-Dtsmux.in / -Dtsmux.out), defaulting to the
 * session scratchpad. If the input isn't present the test skips, so it never breaks a normal build.
 */
class TsMuxerTest {

    private val inPath = System.getProperty("tsmux.in")
        ?: "/private/tmp/claude-501/s/672297460220/scratchpad/test.h264"
    private val aacPath = System.getProperty("tsmux.aac")
        ?: "/private/tmp/claude-501/s/672297460220/scratchpad/test.aac"
    private val outDir = System.getProperty("tsmux.out")
        ?: "/private/tmp/claude-501/s/672297460220/scratchpad/tsout"

    @Test
    fun muxesRealH264ToTs() {
        val input = File(inPath)
        assumeTrue("input H.264 not present at $inPath", input.exists() && input.length() > 0)
        val data = input.readBytes()
        val nals = splitNals(data)
        assertTrueMsg(nals.isNotEmpty(), "no NAL units parsed")

        // Collect SPS(7)+PPS(8) as the codec config; group the rest into per-frame access units.
        val sps = nals.firstOrNull { nalType(it) == 7 }
        val pps = nals.firstOrNull { nalType(it) == 8 }
        assertTrueMsg(sps != null && pps != null, "stream missing SPS/PPS")

        val out = File(outDir).apply { mkdirs() }
        out.listFiles()?.forEach { it.delete() }
        val segments = mutableListOf<File>()
        val muxer = TsMuxer { index, bytes, dur ->
            val f = File(out, "seg$index.ts")
            f.writeBytes(bytes)
            segments.add(f)
            println("TsMuxerTest: wrote ${f.name} ${bytes.size}B dur=${"%.3f".format(dur)}")
        }
        muxer.setCodecConfig(sps!! + pps!!)

        // Build the video access units with their PTS (12 fps), as CanvasEncoder would.
        var frameIdx = 0
        val fps = 12
        val frameDurUs = 1_000_000L / fps
        data class Au(val pts: Long, val bytes: ByteArray, val key: Boolean, val audio: Boolean)
        val timeline = ArrayList<Au>()
        var pending = ByteArray(0)
        for (nal in nals) {
            val t = nalType(nal)
            if (t == 7 || t == 8) continue
            if (t == 1 || t == 5) {
                timeline.add(Au(frameIdx * frameDurUs, pending + nal, t == 5, audio = false))
                frameIdx++; pending = ByteArray(0)
            } else pending += nal
        }

        // Interleave AAC (ADTS) frames at their own 48 kHz cadence, as AacEncoder would feed them.
        val aac = File(aacPath)
        var audioFrames = 0
        if (aac.exists() && aac.length() > 0) {
            val adts = splitAdts(aac.readBytes())
            val audioDurUs = 1024L * 1_000_000L / 48000L
            adts.forEachIndexed { i, frame -> timeline.add(Au(i * audioDurUs, frame, false, audio = true)) }
            audioFrames = adts.size
        }

        // Feed in PTS order (video before audio on ties, so a keyframe opens the segment first).
        timeline.sortWith(compareBy({ it.pts }, { it.audio }))
        for (au in timeline) {
            if (au.audio) muxer.feedAudio(au.bytes, au.pts)
            else muxer.feed(au.bytes, au.pts, au.key)
        }
        muxer.flush()
        println("TsMuxerTest: fed $frameIdx video frames, $audioFrames audio frames")

        assertTrueMsg(frameIdx >= 10, "expected many frames, got $frameIdx")
        assertTrueMsg(segments.isNotEmpty(), "no segments produced")
        // Every segment must be a whole number of 188-byte TS packets, each starting with sync 0x47.
        for (seg in segments) {
            val b = seg.readBytes()
            assertTrueMsg(b.size % 188 == 0, "${seg.name} not a multiple of 188 (${b.size})")
            var i = 0
            while (i < b.size) {
                assertTrueMsg(b[i] == 0x47.toByte(), "${seg.name} bad sync at offset $i")
                i += 188
            }
        }
        println("TsMuxerTest: ${segments.size} segments, $frameIdx frames, all 188-aligned with sync. Out: $outDir")
    }

    /** Split Annex-B into NAL units, each returned WITH its leading start code (00 00 00 01). */
    private fun splitNals(data: ByteArray): List<ByteArray> {
        val starts = ArrayList<Int>()
        var i = 0
        while (i + 3 < data.size) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte() && data[i + 2] == 1.toByte()) {
                starts.add(if (i > 0 && data[i - 1] == 0.toByte()) i - 1 else i); i += 3
            } else i++
        }
        val out = ArrayList<ByteArray>()
        for (k in starts.indices) {
            val s = starts[k]
            val e = if (k + 1 < starts.size) starts[k + 1] else data.size
            out.add(data.copyOfRange(s, e))
        }
        return out
    }

    /** Split an ADTS stream into whole frames (each WITH its 7/9-byte header), as the muxer expects. */
    private fun splitAdts(data: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var o = 0
        while (o + 7 <= data.size) {
            if (data[o].toInt() and 0xFF != 0xFF || data[o + 1].toInt() and 0xF6 != 0xF0) { o++; continue }
            val len = ((data[o + 3].toInt() and 0x03) shl 11) or
                ((data[o + 4].toInt() and 0xFF) shl 3) or ((data[o + 5].toInt() and 0xE0) shr 5)
            if (len < 7 || o + len > data.size) break
            out.add(data.copyOfRange(o, o + len)); o += len
        }
        return out
    }

    /** NAL type from a unit that still carries its start code. */
    private fun nalType(nal: ByteArray): Int {
        var p = 0
        // skip start code (3 or 4 bytes)
        if (nal.size >= 4 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 0.toByte() && nal[3] == 1.toByte()) p = 4
        else if (nal.size >= 3 && nal[0] == 0.toByte() && nal[1] == 0.toByte() && nal[2] == 1.toByte()) p = 3
        return if (p < nal.size) nal[p].toInt() and 0x1F else -1
    }

    private fun assertTrueMsg(cond: Boolean, msg: String) { if (!cond) throw AssertionError(msg) }
}
