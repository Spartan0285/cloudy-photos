package com.adam.photoframe

import android.content.Context
import android.graphics.Bitmap
import com.adam.photoframe.airplay.AirPlayDevice
import com.adam.photoframe.airplay.AirPlaySender
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/**
 * Holds ONE live AirPlay photo-cast session (a single receiver) and keeps it fed with the current
 * image. Shared by the Frame and the full-screen viewer so both drive casting identically: pick a
 * receiver, [start] streaming the current still to it, [send] each new still as the slide/photo
 * changes, [stop] to end. This streams the MEDIA only (the legacy AirPlay photo API), never the screen.
 *
 * [casting] flips true synchronously on [start] (so the toolbar's Start/Stop label updates at once) and
 * back to false on [stop] or on a failed start.
 */
class AirPlayCaster(private val ctx: Context, private val scope: CoroutineScope) {

    private var sender: AirPlaySender? = null
    var device: AirPlayDevice? = null
        private set

    val casting: Boolean get() = device != null

    /** Begin casting to [device], pushing [firstJpeg] immediately. [onResult] runs on the main thread;
     *  on anything but OK the session is torn down so the UI falls back to "Start AirPlay". */
    fun start(device: AirPlayDevice, firstJpeg: ByteArray?, onResult: (AirPlaySender.CastResult) -> Unit) {
        stop()
        this.device = device
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    val s = AirPlaySender.create(ctx)
                    s.start(device)
                    sender = s
                    if (firstJpeg != null) s.sendPhoto(firstJpeg, "Dissolve") else AirPlaySender.CastResult.OK
                } catch (_: Throwable) { AirPlaySender.CastResult.UNREACHABLE }
            }
            if (result != AirPlaySender.CastResult.OK) stop()
            onResult(result)
        }
    }

    /** Push a new still to the active receiver (no-op when not casting or [jpeg] is null). */
    fun send(jpeg: ByteArray?) {
        val s = sender ?: return
        val bytes = jpeg ?: return
        scope.launch { withContext(Dispatchers.IO) { try { s.sendPhoto(bytes, "Dissolve") } catch (_: Throwable) {} } }
    }

    fun stop() {
        val s = sender
        sender = null
        device = null
        if (s != null) scope.launch { withContext(Dispatchers.IO) { try { s.stop() } catch (_: Throwable) {} } }
    }

    companion object {
        /** Encode a bitmap to JPEG bytes for casting (off the hot path — callers pass the result to
         *  [send]). Returns null on any failure. */
        fun encode(bmp: Bitmap?): ByteArray? {
            bmp ?: return null
            return try {
                ByteArrayOutputStream().use { bos -> bmp.compress(Bitmap.CompressFormat.JPEG, 90, bos); bos.toByteArray() }
            } catch (_: Throwable) { null }
        }
    }
}
