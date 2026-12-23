package com.adam.photoframe.airplay

/**
 * Minimal MPEG-TS muxer for a single H.264 video elementary stream, used to build the .ts segments of
 * a LIVE HLS stream the Apple TV plays over the AirPlay play queue. Android's MediaMuxer cannot emit
 * MPEG-TS (only MP4/WebM/etc.), and HLS media segments must be TS (or fMP4), so this packetizes the
 * encoder's Annex-B access units into 188-byte TS packets by hand.
 *
 * Layout per segment (each segment is independently decodable, as HLS requires):
 *   PAT (PID 0) → PMT (PID 0x1000, declares H.264 on PID 0x100, PCR on 0x100) → PES packets.
 * A new segment is cut at each IDR keyframe; SPS+PPS are prepended to every keyframe so a player can
 * start on any segment. Continuity counters run continuously per PID across segments.
 *
 * No B-frames are emitted by our encoder config, so DTS == PTS and we write PTS only.
 */
class TsMuxer(private val onSegment: (index: Int, bytes: ByteArray, durationSec: Double) -> Unit) {

    private val videoPid = 0x100
    private val audioPid = 0x101
    private val pmtPid = 0x1000
    private var ccPat = 0; private var ccPmt = 0; private var ccVideo = 0; private var ccAudio = 0
    private var patPmtCycle = 0

    // feed() runs on the canvas-encoder thread, feedAudio() on the AAC-encoder thread; they both append
    // TS packets to the same segment buffer, so every writer is serialized on this lock.
    private val lock = Any()

    private var spsPps: ByteArray? = null          // SPS+PPS in Annex-B, cached from codec-config
    private var seg = java.io.ByteArrayOutputStream(256 * 1024)
    private var segIndex = 0
    private var segHasData = false
    private var segStartPtsUs = 0L
    private var lastPtsUs = 0L

    /** Feed the H.264 codec-config (SPS+PPS, Annex-B) once, before any frames. */
    fun setCodecConfig(annexB: ByteArray) { spsPps = annexB.copyOf() }

    /**
     * Feed one access unit (Annex-B, with start codes) at [ptsUs] microseconds. [keyframe] true for an
     * IDR. Cuts a new segment at each keyframe (flushing the previous one through [onSegment]).
     */
    fun feed(annexB: ByteArray, ptsUs: Long, keyframe: Boolean) = synchronized(lock) {
        if (keyframe && segHasData) flushLocked()
        if (!segHasData) {               // opening a fresh segment: lead with PAT + PMT
            seg.reset()
            writePat(); writePmt()
            segStartPtsUs = ptsUs
            segHasData = true
        }
        // Build the elementary-stream payload: an AUD, SPS+PPS on keyframes, then the access unit.
        val es = java.io.ByteArrayOutputStream(annexB.size + 64)
        es.write(AUD)
        if (keyframe) spsPps?.let { es.write(it) }
        es.write(annexB)
        writePes(es.toByteArray(), ptsUs, keyframe)
        lastPtsUs = ptsUs
    }

    /**
     * Feed one AAC access unit in ADTS framing at [ptsUs] (same wall-clock epoch as the video, so A/V
     * stay aligned). Dropped until the first video keyframe has opened a segment — audio only ever lands
     * inside a segment the video started, which keeps each segment independently decodable.
     */
    fun feedAudio(adts: ByteArray, ptsUs: Long) = synchronized(lock) {
        if (!segHasData) return@synchronized      // no open segment yet (waiting for the first keyframe)
        writeAudioPes(adts, ptsUs)
    }

    /** Emit the current segment (if any) through [onSegment]. Call when a segment ends or on stop. */
    fun flush() = synchronized(lock) { flushLocked() }

    private fun flushLocked() {
        if (!segHasData) return
        val dur = ((lastPtsUs - segStartPtsUs).coerceAtLeast(0) / 1_000_000.0).let { if (it <= 0.0) 0.1 else it }
        onSegment(segIndex++, seg.toByteArray(), dur)
        segHasData = false
    }

    // ---- TS packet writers ----

    private fun writePat() {
        // 16 bytes: table_id + 2 length bytes + 13 body bytes (section_length = 13, incl. the 4 CRC).
        val sect = ByteArray(16)
        sect[0] = 0x00                      // table_id (PAT)
        sect[1] = 0xB0.toByte(); sect[2] = 0x0D   // section_syntax=1, length=13
        sect[3] = 0x00; sect[4] = 0x01      // transport_stream_id
        sect[5] = 0xC1.toByte()             // version 0, current_next=1
        sect[6] = 0x00; sect[7] = 0x00      // section_number, last
        sect[8] = 0x00; sect[9] = 0x01      // program_number 1
        sect[10] = (0xE0 or (pmtPid shr 8)).toByte(); sect[11] = (pmtPid and 0xFF).toByte()  // program_map_PID
        putCrc(sect, 12)                    // CRC over bytes [0..11], written at [12..15]
        writeSection(0x0000, sect, ::ccPatGet, ::ccPatSet)
    }

    private fun writePmt() {
        // PMT body: PCR_PID + program_info_len(0) + two ES entries: H.264 (0x1B) and AAC/ADTS (0x0F).
        // The audio stream is declared from the very first segment and fed continuously (silence when no
        // clip is playing), so the TV never sees an audio track appear or vanish mid-stream.
        val esVideo = byteArrayOf(0x1B,
            (0xE0 or (videoPid shr 8)).toByte(), (videoPid and 0xFF).toByte(), 0xF0.toByte(), 0x00)
        val esAudio = byteArrayOf(0x0F,                    // stream_type AAC with ADTS
            (0xE0 or (audioPid shr 8)).toByte(), (audioPid and 0xFF).toByte(), 0xF0.toByte(), 0x00)
        val esInfo = esVideo + esAudio
        val len = 9 + esInfo.size + 4                      // from after length field through CRC
        val sect = ByteArray(3 + len)
        sect[0] = 0x02                                     // table_id (PMT)
        sect[1] = (0xB0 or ((len shr 8) and 0x0F)).toByte(); sect[2] = (len and 0xFF).toByte()
        sect[3] = 0x00; sect[4] = 0x01                     // program_number
        sect[5] = 0xC1.toByte(); sect[6] = 0x00; sect[7] = 0x00
        sect[8] = (0xE0 or (videoPid shr 8)).toByte(); sect[9] = (videoPid and 0xFF).toByte()  // PCR_PID
        sect[10] = 0xF0.toByte(); sect[11] = 0x00          // program_info_length 0
        System.arraycopy(esInfo, 0, sect, 12, esInfo.size)
        putCrc(sect, 12 + esInfo.size)
        writeSection(pmtPid, sect, ::ccPmtGet, ::ccPmtSet)
    }

    /** Write a PSI section (PAT/PMT) as a single TS packet with pointer_field. */
    private fun writeSection(pid: Int, section: ByteArray, ccGet: () -> Int, ccSet: (Int) -> Unit) {
        val pkt = ByteArray(188) { 0xFF.toByte() }
        pkt[0] = 0x47
        pkt[1] = (0x40 or (pid shr 8)).toByte()            // PUSI=1
        pkt[2] = (pid and 0xFF).toByte()
        pkt[3] = (0x10 or (ccGet() and 0x0F)).toByte()     // payload only
        ccSet((ccGet() + 1) and 0x0F)
        pkt[4] = 0x00                                      // pointer_field
        System.arraycopy(section, 0, pkt, 5, section.size)
        seg.write(pkt)
    }

    /** Packetize one PES (a full access unit) onto the video PID, PCR+RAI on keyframes. */
    private fun writePes(es: ByteArray, ptsUs: Long, keyframe: Boolean) {
        val pts = (ptsUs * 90 / 1000) and 0x1FFFFFFFFL      // 33-bit, 90kHz
        val pesHeader = java.io.ByteArrayOutputStream(32)
        pesHeader.write(byteArrayOf(0x00, 0x00, 0x01, 0xE0.toByte()))  // start code + stream_id (video)
        // PES_packet_length = 0 (unbounded) — required for video, whose access units routinely exceed
        // the 16-bit length field (a 720p IDR is tens of KB). Flags byte then PTS-only.
        pesHeader.write(byteArrayOf(0x00, 0x00))
        pesHeader.write(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x05)) // '10', PTS_DTS=10, hdr_len=5
        pesHeader.write(encodePts(0x2, pts))
        val pes = java.io.ByteArrayOutputStream(es.size + 32)
        pes.write(pesHeader.toByteArray()); pes.write(es)
        val payload = pes.toByteArray()

        var off = 0
        var first = true
        while (off < payload.size) {
            val pkt = ByteArray(188)
            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0x00) or (videoPid shr 8)).toByte()
            pkt[2] = (videoPid and 0xFF).toByte()
            var afFlag = 0x10                                // payload present
            var idx = 4
            val remaining = payload.size - off
            val needAf = first && keyframe                   // PCR + random-access on the first packet
            // Decide adaptation field: on the first keyframe packet (PCR), or to stuff a short tail.
            if (needAf) {
                afFlag = afFlag or 0x20
                val af = buildAdaptation(pcr = pts, randomAccess = true, stuffTo = -1)
                pkt[3] = (afFlag or (ccVideo and 0x0F)).toByte(); ccVideo = (ccVideo + 1) and 0x0F
                System.arraycopy(af, 0, pkt, idx, af.size); idx += af.size
            } else {
                // If the remaining payload won't fill the packet, pad with an adaptation field.
                val space = 188 - 4
                if (remaining < space) {
                    afFlag = afFlag or 0x20
                    val stuff = space - remaining
                    val af = buildAdaptation(pcr = -1L, randomAccess = false, stuffTo = stuff)
                    pkt[3] = (afFlag or (ccVideo and 0x0F)).toByte(); ccVideo = (ccVideo + 1) and 0x0F
                    System.arraycopy(af, 0, pkt, idx, af.size); idx += af.size
                } else {
                    pkt[3] = (afFlag or (ccVideo and 0x0F)).toByte(); ccVideo = (ccVideo + 1) and 0x0F
                }
            }
            val space = 188 - idx
            val n = minOf(space, payload.size - off)
            System.arraycopy(payload, off, pkt, idx, n); off += n; idx += n
            // Any leftover bytes in this packet were pre-zeroed; TS requires 0xFF stuffing only inside
            // the adaptation field, which buildAdaptation already handled, so a full packet needs none.
            seg.write(pkt)
            first = false
        }
    }

    /** One AAC (ADTS) frame as a bounded PES on the audio PID, PTS only, no PCR (PCR stays on video). */
    private fun writeAudioPes(adts: ByteArray, ptsUs: Long) {
        val pts = (ptsUs * 90 / 1000) and 0x1FFFFFFFFL
        val header = java.io.ByteArrayOutputStream(16)
        header.write(byteArrayOf(0x00, 0x00, 0x01, 0xC0.toByte()))   // start code + stream_id (audio)
        val pesLen = 3 + 5 + adts.size                               // flags(2)+hdrlen(1) + PTS(5) + payload
        header.write(byteArrayOf(((pesLen shr 8) and 0xFF).toByte(), (pesLen and 0xFF).toByte()))
        header.write(byteArrayOf(0x80.toByte(), 0x80.toByte(), 0x05))  // '10', PTS_DTS=10, hdr_len=5
        header.write(encodePts(0x2, pts))
        val pes = java.io.ByteArrayOutputStream(adts.size + 16)
        pes.write(header.toByteArray()); pes.write(adts)
        packetizeAudio(pes.toByteArray())
    }

    /** Packetize an audio PES onto the audio PID (no PCR; tail padded with an adaptation field). */
    private fun packetizeAudio(payload: ByteArray) {
        var off = 0; var first = true
        while (off < payload.size) {
            val pkt = ByteArray(188)
            pkt[0] = 0x47
            pkt[1] = ((if (first) 0x40 else 0x00) or (audioPid shr 8)).toByte()
            pkt[2] = (audioPid and 0xFF).toByte()
            var idx = 4
            val remaining = payload.size - off
            val space = 188 - 4
            if (remaining < space) {                       // pad the final packet with a stuffing AF
                val af = buildAdaptation(pcr = -1L, randomAccess = false, stuffTo = space - remaining)
                pkt[3] = (0x30 or (ccAudio and 0x0F)).toByte(); ccAudio = (ccAudio + 1) and 0x0F
                System.arraycopy(af, 0, pkt, idx, af.size); idx += af.size
            } else {
                pkt[3] = (0x10 or (ccAudio and 0x0F)).toByte(); ccAudio = (ccAudio + 1) and 0x0F
            }
            val n = minOf(188 - idx, payload.size - off)
            System.arraycopy(payload, off, pkt, idx, n); off += n
            seg.write(pkt)
            first = false
        }
    }

    /** Adaptation field: optional PCR, optional random_access_indicator, optional stuffing. */
    private fun buildAdaptation(pcr: Long, randomAccess: Boolean, stuffTo: Int): ByteArray {
        val hasPcr = pcr >= 0
        var bodyLen = 1                                      // the flags byte
        if (hasPcr) bodyLen += 6
        var stuffing = 0
        if (stuffTo >= 0) {
            // Total adaptation bytes (incl. length byte) must equal stuffTo; length byte + body.
            val target = stuffTo
            val base = 1 + bodyLen                           // length byte + flags(+pcr)
            stuffing = (target - base).coerceAtLeast(0)
        }
        val total = 1 + bodyLen + stuffing                  // length byte + content
        val af = ByteArray(total)
        af[0] = (bodyLen + stuffing).toByte()                // adaptation_field_length
        var flags = 0
        if (randomAccess) flags = flags or 0x40
        if (hasPcr) flags = flags or 0x10
        af[1] = flags.toByte()
        var p = 2
        if (hasPcr) {
            val base = pcr and 0x1FFFFFFFFL
            af[p++] = ((base shr 25) and 0xFF).toByte()
            af[p++] = ((base shr 17) and 0xFF).toByte()
            af[p++] = ((base shr 9) and 0xFF).toByte()
            af[p++] = ((base shr 1) and 0xFF).toByte()
            af[p++] = (((base and 0x1L) shl 7) or 0x7E).toByte()   // 6 reserved bits + ext high
            af[p++] = 0x00                                   // PCR_ext low
        }
        while (p < af.size) af[p++] = 0xFF.toByte()          // stuffing
        return af
    }

    private fun encodePts(guardBits: Int, pts: Long): ByteArray {
        val b = ByteArray(5)
        b[0] = ((guardBits shl 4) or (((pts shr 30) and 0x07).toInt() shl 1) or 0x01).toByte()
        b[1] = (((pts shr 22) and 0xFF).toInt()).toByte()
        b[2] = ((((pts shr 15) and 0x7F).toInt() shl 1) or 0x01).toByte()
        b[3] = (((pts shr 7) and 0xFF).toInt()).toByte()
        b[4] = ((((pts and 0x7F).toInt()) shl 1) or 0x01).toByte()
        return b
    }

    // CRC32/MPEG-2 over the section (excluding the 4 CRC bytes), written into the last 4 bytes.
    private fun putCrc(section: ByteArray, crcPos: Int) {
        var crc = -1   // 0xFFFFFFFF
        for (i in 0 until crcPos) {
            crc = crc xor ((section[i].toInt() and 0xFF) shl 24)
            for (k in 0 until 8) {
                crc = if (crc and 0x80000000.toInt() != 0) (crc shl 1) xor 0x04C11DB7 else crc shl 1
            }
        }
        section[crcPos] = ((crc shr 24) and 0xFF).toByte()
        section[crcPos + 1] = ((crc shr 16) and 0xFF).toByte()
        section[crcPos + 2] = ((crc shr 8) and 0xFF).toByte()
        section[crcPos + 3] = (crc and 0xFF).toByte()
    }

    private fun ccPatGet() = ccPat; private fun ccPatSet(v: Int) { ccPat = v }
    private fun ccPmtGet() = ccPmt; private fun ccPmtSet(v: Int) { ccPmt = v }

    companion object {
        // Access Unit Delimiter NAL (primary_pic_type any), Annex-B.
        private val AUD = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x09, 0xF0.toByte())
    }
}
