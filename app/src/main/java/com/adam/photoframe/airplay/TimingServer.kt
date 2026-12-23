package com.adam.photoframe.airplay

import android.util.Log
import java.net.DatagramPacket
import java.net.DatagramSocket

/**
 * AirPlay/RAOP UDP timing server. SETUP advertises its port as `timingPort` with `timingProtocol: NTP`.
 * The receiver sends 32-byte NTP-style timing *requests* (RTP type 0xD2); the sender must answer with a
 * *response* (type 0xD3) carrying the request's transmit stamp as origin, plus our receive and transmit
 * stamps. Without valid replies the receiver's clock never syncs and playback sits waiting (a spinner).
 */
class TimingServer {
    private var sock: DatagramSocket? = null
    @Volatile private var running = false
    var port = 0; private set

    fun start(): Int {
        val s = DatagramSocket(0); sock = s; port = s.localPort; running = true
        Thread({
            val buf = ByteArray(64)
            var logged = false
            while (running) {
                try {
                    val p = DatagramPacket(buf, buf.size)
                    s.receive(p)
                    val recv = ntpNow()
                    if (!logged) {
                        Log.i(TAG, "timing req from ${p.address.hostAddress}:${p.port} type=0x%02X len=${p.length}".format(buf[1].toInt() and 0xFF))
                        logged = true
                    }
                    if (p.length >= 32 && (buf[1].toInt() and 0xFF) == 0xD2) {
                        val resp = ByteArray(32)
                        resp[0] = 0x80.toByte(); resp[1] = 0xD3.toByte(); resp[2] = 0x00; resp[3] = 0x07
                        System.arraycopy(buf, 24, resp, 8, 8)   // origin = request's transmit stamp
                        writeLong(resp, 16, recv)                // receive stamp
                        writeLong(resp, 24, ntpNow())            // transmit stamp
                        s.send(DatagramPacket(resp, resp.size, p.address, p.port))
                    }
                } catch (_: Exception) { if (!running) break }
            }
        }, "airplay-timing").apply { isDaemon = true }.start()
        Log.i(TAG, "timing udp :$port")
        return port
    }

    fun stop() { running = false; try { sock?.close() } catch (_: Exception) {} }

    private fun ntpNow(): Long {
        val ms = System.currentTimeMillis()
        val secs = ms / 1000 + 2208988800L            // 1900→1970 offset
        val frac = (ms % 1000) * (1L shl 32) / 1000
        return (secs shl 32) or (frac and 0xFFFFFFFFL)
    }
    private fun writeLong(b: ByteArray, off: Int, v: Long) {
        for (i in 0 until 8) b[off + i] = ((v ushr (8 * (7 - i))) and 0xFF).toByte()
    }

    companion object { private const val TAG = "AirPlay2" }
}
