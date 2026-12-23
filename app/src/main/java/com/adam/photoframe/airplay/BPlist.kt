package com.adam.photoframe.airplay

import java.io.ByteArrayOutputStream

/**
 * A small general Apple binary-plist (bplist00) encoder + decoder — enough for the AirPlay-2 streaming
 * session bodies and responses: dicts, arrays, ASCII/UTF-16 strings, ints, reals, booleans and data.
 * No object de-duplication (not required to parse). Kotlin maps/lists/String/Long/Int/Double/Boolean/
 * ByteArray in, the same types out.
 */
object BPlist {

    // ---------------- encode ----------------

    fun encode(root: Any?): ByteArray {
        val refSize = if (countNodes(root) < 256) 1 else 2
        val objects = ArrayList<ByteArray>()
        val rootIdx = enc(root, objects, refSize)
        val out = ByteArrayOutputStream()
        out.write("bplist00".toByteArray(Charsets.US_ASCII))
        val offsets = IntArray(objects.size)
        var pos = 8
        for (i in objects.indices) { offsets[i] = pos; out.write(objects[i]); pos += objects[i].size }
        val offsetTableOffset = pos
        val offsetIntSize = when { pos < 256 -> 1; pos < 65536 -> 2; else -> 4 }
        for (off in offsets) writeSized(out, off.toLong(), offsetIntSize)
        val trailer = ByteArray(32)
        trailer[6] = offsetIntSize.toByte()
        trailer[7] = refSize.toByte()
        writeU64(trailer, 8, objects.size.toLong())
        writeU64(trailer, 16, rootIdx.toLong())
        writeU64(trailer, 24, offsetTableOffset.toLong())
        out.write(trailer)
        return out.toByteArray()
    }

    private fun countNodes(o: Any?): Int = when (o) {
        is Map<*, *> -> 1 + o.keys.sumOf { countNodes(it) } + o.values.sumOf { countNodes(it) }
        is List<*> -> 1 + o.sumOf { countNodes(it) }
        else -> 1
    }

    private fun enc(o: Any?, objects: ArrayList<ByteArray>, refSize: Int): Int = when (o) {
        is Map<*, *> -> {
            val keyRefs = o.keys.map { enc(it, objects, refSize) }
            val valRefs = o.values.map { enc(it, objects, refSize) }
            val b = ByteArrayOutputStream()
            header(b, 0xD0, o.size)
            keyRefs.forEach { writeSized(b, it.toLong(), refSize) }
            valRefs.forEach { writeSized(b, it.toLong(), refSize) }
            add(objects, b.toByteArray())
        }
        is List<*> -> {
            val refs = o.map { enc(it, objects, refSize) }
            val b = ByteArrayOutputStream()
            header(b, 0xA0, o.size)
            refs.forEach { writeSized(b, it.toLong(), refSize) }
            add(objects, b.toByteArray())
        }
        is String -> {
            val b = ByteArrayOutputStream()
            if (o.all { it.code < 128 }) { header(b, 0x50, o.length); b.write(o.toByteArray(Charsets.US_ASCII)) }
            else { header(b, 0x60, o.length); b.write(o.toByteArray(Charsets.UTF_16BE)) }
            add(objects, b.toByteArray())
        }
        is Boolean -> add(objects, byteArrayOf(if (o) 0x09 else 0x08))
        is Int -> add(objects, intObj(o.toLong()))
        is Long -> add(objects, intObj(o))
        is Double -> {
            val bits = java.lang.Double.doubleToLongBits(o)
            val b = ByteArray(9); b[0] = 0x23
            for (i in 0 until 8) b[1 + i] = ((bits ushr (8 * (7 - i))) and 0xFF).toByte()
            add(objects, b)
        }
        is ByteArray -> { val b = ByteArrayOutputStream(); header(b, 0x40, o.size); b.write(o); add(objects, b.toByteArray()) }
        null -> add(objects, byteArrayOf(0x00))
        else -> throw IllegalArgumentException("bplist encode: unsupported ${o::class.java.name}")
    }

    private fun add(objects: ArrayList<ByteArray>, b: ByteArray): Int { objects.add(b); return objects.size - 1 }

    private fun header(b: ByteArrayOutputStream, base: Int, count: Int) {
        if (count < 15) b.write(base or count)
        else { b.write(base or 0x0F); b.write(intObj(count.toLong())) }
    }

    private fun intObj(v: Long): ByteArray {
        val nbytes = when { v in 0..0xFF -> 1; v in 0..0xFFFF -> 2; v in 0..0xFFFFFFFFL -> 4; else -> 8 }
        val pow = when (nbytes) { 1 -> 0; 2 -> 1; 4 -> 2; else -> 3 }
        val b = ByteArray(1 + nbytes); b[0] = (0x10 or pow).toByte()
        for (i in 0 until nbytes) b[1 + i] = ((v ushr (8 * (nbytes - 1 - i))) and 0xFF).toByte()
        return b
    }

    private fun writeSized(out: ByteArrayOutputStream, v: Long, size: Int) {
        for (i in 0 until size) out.write(((v ushr (8 * (size - 1 - i))) and 0xFF).toInt())
    }
    private fun writeU64(a: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) a[off + i] = ((v ushr (8 * (7 - i))) and 0xFF).toByte()
    }

    // ---------------- decode ----------------

    fun decode(data: ByteArray): Any? {
        val n = data.size
        if (n < 40) return null
        val offsetIntSize = data[n - 26].toInt() and 0xFF
        val refSize = data[n - 25].toInt() and 0xFF
        val numObjects = readU64(data, n - 24).toInt()
        val topObject = readU64(data, n - 16).toInt()
        val offsetTableOffset = readU64(data, n - 8).toInt()
        // Validate the trailer before allocating/indexing: a corrupt or hostile response could
        // otherwise throw NegativeArraySize / OOM / ArrayIndexOutOfBounds here.
        if (numObjects < 0 || offsetIntSize !in 1..8 || offsetTableOffset < 0 ||
            offsetTableOffset.toLong() + numObjects.toLong() * offsetIntSize > n) return null
        val offsets = IntArray(numObjects) { readSized(data, offsetTableOffset + it * offsetIntSize, offsetIntSize).toInt() }
        return parse(data, offsets, refSize, topObject)
    }

    private fun parse(data: ByteArray, offsets: IntArray, refSize: Int, idx: Int): Any? {
        if (idx < 0 || idx >= offsets.size) return null
        val p = offsets[idx]
        val marker = data[p].toInt() and 0xFF
        val hi = marker and 0xF0; val lo = marker and 0x0F
        return when (hi) {
            0x00 -> when (marker) { 0x09 -> true; 0x08 -> false; else -> null }
            0x10 -> readUInt(data, p + 1, 1 shl lo)                       // int
            0x20 -> if (lo == 2) Float.fromBits(readUInt(data, p + 1, 4).toInt()).toDouble()
                    else Double.fromBits(readUInt(data, p + 1, 8))        // real
            0x40 -> { val (len, off) = lenOf(data, p, lo); data.copyOfRange(off, off + len) }   // data
            0x50 -> { val (len, off) = lenOf(data, p, lo); String(data, off, len, Charsets.US_ASCII) }
            0x60 -> { val (len, off) = lenOf(data, p, lo); String(data, off, len * 2, Charsets.UTF_16BE) }
            0xA0 -> {                                                     // array
                val (cnt, off) = lenOf(data, p, lo)
                val list = ArrayList<Any?>(cnt)
                for (i in 0 until cnt) list.add(parse(data, offsets, refSize, readSized(data, off + i * refSize, refSize).toInt()))
                list
            }
            0xD0 -> {                                                     // dict
                val (cnt, off) = lenOf(data, p, lo)
                val map = LinkedHashMap<Any?, Any?>()
                for (i in 0 until cnt) {
                    val k = parse(data, offsets, refSize, readSized(data, off + i * refSize, refSize).toInt())
                    val v = parse(data, offsets, refSize, readSized(data, off + (cnt + i) * refSize, refSize).toInt())
                    map[k] = v
                }
                map
            }
            else -> null
        }
    }

    /** For a container/string/data marker, return (count, dataStartOffset) handling the 0x_F extended length. */
    private fun lenOf(data: ByteArray, p: Int, lo: Int): Pair<Int, Int> {
        if (lo < 0x0F) return lo to (p + 1)
        val intMarker = data[p + 1].toInt() and 0xFF
        val nbytes = 1 shl (intMarker and 0x0F)
        val len = readUInt(data, p + 2, nbytes).toInt()
        return len to (p + 2 + nbytes)
    }

    private fun readUInt(data: ByteArray, off: Int, nbytes: Int): Long {
        var v = 0L
        for (i in 0 until nbytes) v = (v shl 8) or (data[off + i].toLong() and 0xFF)
        return v
    }
    private fun readSized(data: ByteArray, off: Int, size: Int): Long = readUInt(data, off, size)
    private fun readU64(data: ByteArray, off: Int): Long = readUInt(data, off, 8)
}
