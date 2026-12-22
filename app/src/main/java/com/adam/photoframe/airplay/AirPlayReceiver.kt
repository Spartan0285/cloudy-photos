package com.adam.photoframe.airplay

import android.content.Context

/**
 * Receiver side — the frame RECEIVES what an iPhone/iPad sends (AirPlay photos/video, ideally
 * screen mirroring). FORWARD-LOOKING SCAFFOLD (v-next): interface + lifecycle + a no-op default.
 * Not wired into any Activity; compiles against the existing SDK only.
 *
 * This is the hard direction. A real receiver advertises `_airplay._tcp`, runs an embedded HTTP
 * server, completes a FairPlay / AirPlay-2 handshake, and (for mirroring) decrypts + decodes an
 * H.264 stream via `MediaCodec`. The credible path is an NDK port of the UxPlay/RPiPlay (GPL-3.0)
 * C core with a `MediaCodec`/`AudioTrack` sink — a substantial effort documented in
 * `docs/airplay-research.md` §2/§5. Mirroring is a stretch goal, not a promise.
 */
interface AirPlayReceiver {

    /** Capability the receiver is willing to accept, mirroring the AirPlay `features` bits. */
    enum class Feature { PHOTO, VIDEO, AUDIO, MIRRORING }

    enum class State { STOPPED, ADVERTISING, SESSION_ACTIVE, ERROR }

    /** Observe incoming sessions / media. Callbacks may arrive on a background thread. */
    interface Listener {
        fun onStateChanged(state: State) {}
        /** A still was received (JPEG bytes) — a future version would hand this to the slideshow. */
        fun onPhotoReceived(jpeg: ByteArray) {}
        fun onError(message: String) {}
    }

    /**
     * Start advertising the frame as an AirPlay receiver and begin accepting the given [features].
     * The service name is how the frame appears in the iPhone's AirPlay picker.
     */
    fun start(
        displayName: String,
        features: Set<Feature> = setOf(Feature.PHOTO),
        listener: Listener? = null,
    )

    /** Stop advertising and tear down any active session. Safe to call when stopped. */
    fun stop()

    val state: State

    companion object {
        fun create(context: Context): AirPlayReceiver = StubAirPlayReceiver(context.applicationContext)
    }
}

/**
 * Compile-ready placeholder. Advertising/serving are TODOs; this exists only so the package builds
 * and a future NDK-backed implementation has a stable Kotlin-facing seam.
 */
internal class StubAirPlayReceiver(
    @Suppress("unused") private val appContext: Context,
) : AirPlayReceiver {

    private var listener: AirPlayReceiver.Listener? = null
    override var state: AirPlayReceiver.State = AirPlayReceiver.State.STOPPED
        private set

    override fun start(
        displayName: String,
        features: Set<AirPlayReceiver.Feature>,
        listener: AirPlayReceiver.Listener?,
    ) {
        this.listener = listener
        // TODO(v-next): acquire a WifiManager.MulticastLock; register `_airplay._tcp` via NsdManager
        //  with a correct `features`/`flags` TXT (likely needs jmDNS — see research doc §7); start an
        //  embedded HTTP server handling POST /reverse (PTTH/1.0), PUT /photo, POST /play,
        //  GET /playback-info. Mirroring additionally needs the FairPlay/AirPlay-2 handshake and a
        //  MediaCodec H.264 decode path — the UxPlay/RPiPlay NDK port (research doc §2/§5).
        transition(AirPlayReceiver.State.ERROR)
        listener?.onError("AirPlay receiver not yet implemented (scaffold).")
    }

    override fun stop() {
        listener = null
        transition(AirPlayReceiver.State.STOPPED)
    }

    private fun transition(next: AirPlayReceiver.State) {
        state = next
        listener?.onStateChanged(next)
    }
}
