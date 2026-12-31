package com.adam.photoframe.airplay

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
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
 *  - uses the receiver name from Settings (the only mDNS advertisement — the old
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
    private val displayName: String,
    private val root: ViewGroup,
    /** Show an AirPlay'd still full-screen over the slideshow. Called on the main thread. */
    private val onPhoto: (Bitmap) -> Unit,
    /** Clear a still the sender removed, or that the session ended. Called on the main thread. */
    private val onPhotoCleared: () -> Unit,
    private val onVideo: (Boolean) -> Unit = {}
) {

    private var receiver: PhairReceiver? = null

    /** Black backing (letterbox bars) that holds the decode SurfaceView while a video/mirror runs. */
    private var videoContainer: FrameLayout? = null
    private var videoView: SurfaceView? = null
    @Volatile private var videoSurface: Surface? = null

    private val ui = Handler(Looper.getMainLooper())

    /** The aspect-fit size currently applied to the decode view (-1 until the first fit lands). */
    private var fittedW = -1
    private var fittedH = -1
    /** The most recent fit the ticker *observed* but has not yet applied — used to debounce the
     *  decoder's provisional→refined size change down to a single resize (see [applyAspectFit]). */
    private var observedW = -1
    private var observedH = -1

    /** Re-fits the decode view to the source aspect a few times a second while a session is on screen
     *  (the authoritative SPS size in [StreamStats] can arrive a beat after the surface does). It does
     *  NOT drive overlay visibility off decoded-frame cadence: a static mirrored screen produces no new
     *  video frames for seconds while the session is perfectly alive, so the slideshow is restored only
     *  on a genuine session-end signal (see [onState]/[onVideoSession]/[onPhotoBytes]), never a stall. */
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
                displayName = displayName,
                mirrorWidth = w,
                mirrorHeight = h,
                // Audio MUST be enabled. When iOS mirrors a PLAYING video it opens BOTH the video
                // stream (type 110) and a media/audio stream (type 96, isMedia=true), and it GATES the
                // video frames on that media stream being accepted and serviced. With audio disabled we
                // rejected type 96, so iOS withheld the video (frames in= stuck, 0fps) — exactly the
                // Photos-video stall. PhairPlay runs with audio on and plays. Accepting type 96 (ports
                // opened + data drained via the ported AudioStreamServer) is what keeps the video flowing.
                audioEnabled = true,
                pinAuthEnabled = false,     // open frame — no PIN
                videoSurfaceProvider = { videoSurface },
                onStateChanged = { state -> onState(state) },
                onVideoSessionChanged = { hasVideo -> onVideoSession(hasVideo) },
                onPhotoReceived = { bytes, type -> onPhotoBytes(bytes, type) },
                onPhotoCleared = { activity.runOnUiThread { runCatching { onPhotoCleared() } } },
                onActualNameRegistered = { Log.i(TAG, "Receiver advertised") }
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
        activity.runOnUiThread { runCatching { endVideoSession(); removeVideoView() } }
    }

    // ─── Callbacks from the receiver ─────────────────────────────────────────

    private fun onPhotoBytes(bytes: ByteArray, type: PhotoImageType) {
        val bmp = try {
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (t: Throwable) {
            Log.w(TAG, "photo decode failed (${type.mimeType})", t); null
        } ?: return
        // A still takes over the screen: end any video/mirror session first so the full-screen photo
        // (brought to front by the host Activity) can never sit behind the zOrderOnTop decode view.
        activity.runOnUiThread { runCatching { endVideoSession(); onPhoto(bmp) } }
    }

    private fun onState(state: ProtocolState) {
        // A session ending (back to ADVERTISING) or erroring ends the session and restores the
        // slideshow. These fire on RTSP TEARDOWN / socket close — the reliable session-end signals.
        if (state == ProtocolState.ADVERTISING || state == ProtocolState.ERROR) {
            activity.runOnUiThread { runCatching { endVideoSession() } }
        }
    }

    private fun onVideoSession(hasVideo: Boolean) {
        activity.runOnUiThread { runCatching { if (hasVideo) startVideoSession() else endVideoSession() } }
    }

    // ─── Overlay management (main thread) ────────────────────────────────────

    private fun ensureVideoView() {
        if (videoContainer != null) return
        activity.runOnUiThread {
            if (videoContainer != null) return@runOnUiThread
            // Belt-and-suspenders against the launcher's onPause→onResume bounce at start-up, which
            // can construct a second host: drop any overlay a prior host left behind so exactly one
            // black container ever lives in the tree.
            runCatching {
                for (i in root.childCount - 1 downTo 0) {
                    if (root.getChildAt(i)?.tag == OVERLAY_TAG) root.removeViewAt(i)
                }
            }
            val tv = SurfaceView(activity).apply {
                // Centred in the black container and sized to the source aspect (see applyAspectFit),
                // so the decoder fills it with no stretch and the container shows as letterbox bars.
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER)
                // A SurfaceView composites the decoder's output on its own display layer, which the
                // frame's Allwinner A133 / Mali GPU draws reliably — a TextureView decoded frames
                // (present= climbed) but never recomposited to the display here. ZOrderOnTop lifts
                // that layer above the slideshow (which lives in the ordinary view hierarchy); it also
                // sits above the still-photo overlay, which is fine because a photo force-hides this.
                setZOrderOnTop(true)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) {
                        videoSurface = h.surface
                        applyAspectFit()
                        Log.i(TAG, "video surface created id=${System.identityHashCode(h.surface)}")
                    }
                    override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                        videoSurface = h.surface
                        // id= lets a retest tell whether a resize REPLACES the Surface (new id → the
                        // decoder rebuilds + waits for a keyframe) or keeps the same object (same id →
                        // no rebuild). Drives whether the single-resize debounce is enough.
                        Log.i(TAG, "video surface changed ${width}x$height id=${System.identityHashCode(h.surface)}")
                    }
                    override fun surfaceDestroyed(h: SurfaceHolder) {
                        // The holder owns the Surface; just drop our reference so the decoder's
                        // surface-change check (MirrorStreamServer) re-attaches to the next one.
                        videoSurface = null
                    }
                })
            }
            // Black backing gives genuine letterbox/pillarbox bars (not slideshow bleed-through).
            val container = FrameLayout(activity).apply {
                tag = OVERLAY_TAG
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
        // The SurfaceView's holder owns its Surface and releases it on detach; just drop our ref.
        videoSurface = null
        videoView = null
        videoContainer = null
        fittedW = -1; fittedH = -1; observedW = -1; observedH = -1
    }

    /** A video/mirror session connected: show the overlay and arm the per-session aspect-fit ticker. */
    private fun startVideoSession() {
        if (videoContainer?.visibility != View.VISIBLE) onVideo(true)
        showOverlay()
        ui.removeCallbacks(aspectTick)
        ui.post(aspectTick)
        Log.i(TAG, "video session started -> overlay to front")
    }

    /** The session ended (clean teardown, error, or a still takes over): stop the ticker and reveal
     *  the slideshow. Idempotent — safe to call for an end signal that arrives more than once. */
    private fun endVideoSession() {
        ui.removeCallbacks(aspectTick)
        if (videoContainer?.visibility == View.VISIBLE) onVideo(false)
        hideOverlay()
    }

    private fun showOverlay() {
        val c = videoContainer ?: return
        c.visibility = View.VISIBLE
        c.bringToFront()
    }

    private fun hideOverlay() {
        val c = videoContainer ?: return
        // GONE reveals the slideshow and releases input. The SurfaceView's Surface is torn down with
        // it; a later showOverlay re-creates it and the decoder re-attaches (MirrorStreamServer polls
        // for a changed live surface). The view itself stays in the tree for reuse.
        c.visibility = View.GONE
    }

    /**
     * Sizes the decode [SurfaceView] to the source aspect ratio (the size from [StreamStats]) centred
     * in the full-screen black container, so the decoder fills it without stretching and the remainder
     * reads as genuine black letterbox/pillarbox bars. A SurfaceView has no scale matrix, so aspect-fit
     * must size the VIEW — and a view resize recreates the Surface, which makes [MirrorStreamServer]
     * rebuild the codec and drop frames to the next keyframe. The decoder publishes its size TWICE (a
     * provisional SPS size, then the refined INFO_OUTPUT_FORMAT_CHANGED size), so a naive resize churned
     * the Surface two or more times per session → repeated freezes. This therefore DEBOUNCES: it resizes
     * only once the computed fit has held steady across two ticks, collapsing provisional→refined into a
     * SINGLE resize at the settled size, after which the Surface is left untouched for the session.
     */
    private fun applyAspectFit() {
        val tv = videoView ?: return
        val cw = videoContainer?.width ?: 0
        val ch = videoContainer?.height ?: 0
        val srcW = StreamStats.videoWidth
        val srcH = StreamStats.videoHeight
        if (cw <= 0 || ch <= 0 || srcW <= 0 || srcH <= 0) return
        val srcRatio = srcW.toFloat() / srcH
        val viewRatio = cw.toFloat() / ch
        val (fw, fh) = if (srcRatio > viewRatio) cw to (cw / srcRatio).toInt()   // fill width, bars top/bottom
                       else (ch * srcRatio).toInt() to ch                        // fill height, bars left/right
        if (fw == fittedW && fh == fittedH) return                 // already applied at this size
        if (fw != observedW || fh != observedH) {                  // first sighting — wait for it to settle
            observedW = fw; observedH = fh
            return
        }
        // Seen the same fit twice running → the decoder's size has settled. Resize exactly once.
        fittedW = fw; fittedH = fh
        runCatching {
            tv.layoutParams = FrameLayout.LayoutParams(fw.coerceAtLeast(1), fh.coerceAtLeast(1), Gravity.CENTER)
            tv.requestLayout()
            Log.i(TAG, "video fit ${srcW}x$srcH -> ${fw}x$fh in ${cw}x$ch (settled; single resize)")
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
        private const val ASPECT_REFRESH_MS = 200L
        private const val OVERLAY_TAG = "airplay_video_overlay"
    }
}
