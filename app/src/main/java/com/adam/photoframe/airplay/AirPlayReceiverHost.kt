package com.adam.photoframe.airplay

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.phairplay.airplay.PhotoImageType
import com.phairplay.airplay.StreamStats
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
 *  - provides a full-screen decode Surface for screen mirroring and AirPlay video-URL playback,
 *    shown over the slideshow for the session, **aspect-fit with black letterbox/pillarbox bars**
 *    (the decoded source size — e.g. a 590×1280 portrait phone mirror — is scaled to fit the
 *    800×1280 frame without stretching, reading the authoritative SPS size from [StreamStats]).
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

    /** Black backing (letterbox bars) that holds the decode TextureView while a video/mirror runs. */
    private var videoContainer: FrameLayout? = null
    private var videoView: TextureView? = null
    @Volatile private var videoSurface: Surface? = null

    private val ui = Handler(Looper.getMainLooper())

    /** Re-applies the aspect-fit matrix a few times a second while a video session is on screen. */
    private val aspectTick = object : Runnable {
        override fun run() {
            applyAspectFit()
            ui.postDelayed(this, ASPECT_REFRESH_MS)
        }
    }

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
        if (videoContainer != null) return
        activity.runOnUiThread {
            if (videoContainer != null) return@runOnUiThread
            val tv = TextureView(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                // Transparent so the black container shows through as letterbox bars where the
                // aspect-fit matrix leaves the scaled texture short of the full surface.
                isOpaque = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                        videoSurface = Surface(st)
                        applyAspectFit()
                        Log.i(TAG, "video surface available ${width}x$height")
                    }
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                        applyAspectFit()
                    }
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        val old = videoSurface; videoSurface = null
                        runCatching { old?.release() }
                        return true
                    }
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                }
            }
            // Black backing gives genuine letterbox/pillarbox bars (not slideshow bleed-through).
            val container = FrameLayout(activity).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                setBackgroundColor(Color.BLACK)
                visibility = View.GONE   // hidden until a video/mirror session connects
                addView(tv)
            }
            runCatching { root.addView(container, 0) }
            videoView = tv
            videoContainer = container
        }
    }

    private fun removeVideoView() {
        ui.removeCallbacks(aspectTick)
        val c = videoContainer ?: return
        runCatching { root.removeView(c) }
        runCatching { videoSurface?.release() }
        videoSurface = null
        videoView = null
        videoContainer = null
    }

    private fun showVideo() {
        val c = videoContainer ?: return
        c.visibility = View.VISIBLE
        c.bringToFront()
        ui.removeCallbacks(aspectTick)
        ui.post(aspectTick)
        Log.i(TAG, "video session -> overlay to front")
    }

    private fun hideVideo() {
        ui.removeCallbacks(aspectTick)
        val c = videoContainer ?: return
        c.visibility = View.GONE
        // Send to the back to reveal the slideshow; keep the surface alive for the next session.
        runCatching {
            (c.parent as? ViewGroup)?.let { parent -> parent.removeView(c); parent.addView(c, 0) }
        }
    }

    /**
     * Fits the decoded video into the surface without stretching: scales the TextureView's
     * presentation matrix so the source aspect ratio (from the SPS, via [StreamStats]) is
     * preserved and the remainder of the surface is the container's black bars. Matches
     * PhairPlay's StreamingScreen/VideoAspectFit behaviour.
     */
    private fun applyAspectFit() {
        val tv = videoView ?: return
        val vw = tv.width
        val vh = tv.height
        val srcW = StreamStats.videoWidth
        val srcH = StreamStats.videoHeight
        if (vw <= 0 || vh <= 0 || srcW <= 0 || srcH <= 0) return
        val srcRatio = srcW.toFloat() / srcH
        val viewRatio = vw.toFloat() / vh
        val (sx, sy) = if (srcRatio > viewRatio) 1f to (viewRatio / srcRatio)
                       else (srcRatio / viewRatio) to 1f
        runCatching {
            tv.setTransform(Matrix().apply { setScale(sx, sy, vw / 2f, vh / 2f) })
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
        private const val ASPECT_REFRESH_MS = 200L
    }
}
