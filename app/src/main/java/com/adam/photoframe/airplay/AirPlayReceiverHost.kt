package com.adam.photoframe.airplay

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.phairplay.airplay.PhotoImageType
import com.phairplay.service.ProtocolState
import com.phairplay.airplay.AirPlayReceiver as PhairReceiver

/**
 * AirPlayReceiverHost — drives the ported PhairPlay AirPlay-2 receiver from Cloudy Photos' own
 * (launcher) lifecycle, replacing the old pure-Kotlin [AirPlayReceiver]/`AirPlayPhotoReceiver`.
 *
 * The receiver subsystem itself (mDNS advertising of `_airplay._tcp` + `_raop._tcp` on :7000,
 * the RTSP server, HomeKit pairing, native FairPlay `fp-setup`, and the photo/video/mirror
 * handlers) is the PhairPlay port under `com.phairplay.*`; this class is the thin bridge that:
 *
 *  - gives it a display name of **"Cloudy Photos"** (the only mDNS advertisement — the old
 *    receiver is no longer started, so the frame advertises exactly once),
 *  - routes an AirPlay'd still photo to [onPhoto] → `SlideshowActivity.showReceivedPhoto`,
 *  - provides a full-screen [TextureView] overlay as the decode Surface for screen mirroring and
 *    AirPlay video-URL playback, shown over the slideshow for the duration of the session.
 *
 * Crash-safety is absolute: this Activity is the device HOME launcher, so every call into the
 * receiver and every view/surface operation is wrapped — a receiver failure must never take the
 * launcher down. All UI work hops to the main thread.
 */
class AirPlayReceiverHost(
    private val activity: Activity,
    private val root: ViewGroup,
    /** Show an AirPlay'd still full-screen over the slideshow. Called on the main thread. */
    private val onPhoto: (Bitmap) -> Unit,
    /** Clear a still the sender removed, or that the session ended. Called on the main thread. */
    private val onPhotoCleared: () -> Unit
) {

    private var receiver: PhairReceiver? = null

    /** The decode Surface for mirroring / video-URL mode — a TextureView kept attached while running. */
    private var videoView: TextureView? = null
    @Volatile private var videoSurface: Surface? = null

    /** Start the receiver. Idempotent; any failure is logged, never thrown. */
    fun start() {
        if (receiver != null) return
        try {
            ensureVideoView()
            val (w, h) = displaySize()
            val rx = PhairReceiver(
                context = activity.applicationContext,
                displayName = DISPLAY_NAME,
                mirrorWidth = w,
                mirrorHeight = h,
                audioEnabled = false,       // mirror/URL audio is a later nicety; display first
                pinAuthEnabled = false,     // open frame — no PIN
                videoSurfaceProvider = { videoSurface },
                onStateChanged = { state -> onState(state) },
                onVideoSessionChanged = { hasVideo -> onVideoSession(hasVideo) },
                onPhotoReceived = { bytes, type -> onPhotoBytes(bytes, type) },
                onPhotoCleared = { activity.runOnUiThread { runCatching { onPhotoCleared() } } },
                onActualNameRegistered = { name -> Log.i(TAG, "advertised as \"$name\"") }
            )
            receiver = rx
            rx.start()
            Log.i(TAG, "AirPlay receiver started (display ${w}x$h)")
        } catch (t: Throwable) {
            Log.w(TAG, "start failed", t)
            receiver = null
        }
    }

    /** Stop the receiver and tear down the overlay. Safe to call repeatedly. */
    fun stop() {
        try { receiver?.stop() } catch (t: Throwable) { Log.w(TAG, "stop failed", t) }
        receiver = null
        activity.runOnUiThread { runCatching { hideVideo(); removeVideoView() } }
    }

    // ─── Callbacks from the receiver ─────────────────────────────────────────

    private fun onPhotoBytes(bytes: ByteArray, type: PhotoImageType) {
        val bmp = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (t: Throwable) {
            Log.w(TAG, "photo decode failed (${type.mimeType})", t); null
        } ?: return
        activity.runOnUiThread { runCatching { onPhoto(bmp) } }
    }

    private fun onState(state: ProtocolState) {
        // A session ending (back to ADVERTISING) or erroring restores the slideshow.
        if (state == ProtocolState.ADVERTISING || state == ProtocolState.ERROR) {
            activity.runOnUiThread { runCatching { hideVideo() } }
        }
    }

    private fun onVideoSession(hasVideo: Boolean) {
        activity.runOnUiThread { runCatching { if (hasVideo) showVideo() else hideVideo() } }
    }

    // ─── Overlay management (main thread) ────────────────────────────────────

    private fun ensureVideoView() {
        if (videoView != null) return
        activity.runOnUiThread {
            if (videoView != null) return@runOnUiThread
            val tv = TextureView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                // Kept attached and VISIBLE so its SurfaceTexture exists before RECORD arrives;
                // sits behind the slideshow until a video session brings it to the front.
                visibility = View.VISIBLE
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        videoSurface = Surface(st)
                        Log.i(TAG, "video surface available ${width}x$height")
                    }
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        val old = videoSurface; videoSurface = null
                        runCatching { old?.release() }
                        return true
                    }
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                }
            }
            // index 0 = behind the slideshow and the received-photo overlay.
            runCatching { root.addView(tv, 0) }
            videoView = tv
        }
    }

    private fun removeVideoView() {
        val tv = videoView ?: return
        runCatching { root.removeView(tv) }
        runCatching { videoSurface?.release() }
        videoSurface = null
        videoView = null
    }

    private fun showVideo() {
        val tv = videoView ?: return
        tv.visibility = View.VISIBLE
        tv.bringToFront()
        Log.i(TAG, "video session -> overlay to front")
    }

    private fun hideVideo() {
        // Send the overlay to the back to reveal the slideshow; keep the surface alive for reuse.
        val tv = videoView ?: return
        runCatching {
            (tv.parent as? ViewGroup)?.let { parent ->
                parent.removeView(tv); parent.addView(tv, 0)
            }
        }
    }

    private fun displaySize(): Pair<Int, Int> {
        return try {
            val m = activity.resources.displayMetrics
            val w = m.widthPixels.coerceAtLeast(1)
            val h = m.heightPixels.coerceAtLeast(1)
            if (w >= 320 && h >= 240) w to h else 1920 to 1080
        } catch (_: Throwable) {
            1920 to 1080
        }
    }

    companion object {
        private const val TAG = "AirPlayRx"
        const val DISPLAY_NAME = "Cloudy Photos"
    }
}
