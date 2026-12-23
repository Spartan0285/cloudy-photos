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
        /** A still was received (JPEG bytes) — the slideshow shows it on the frame. */
        fun onPhotoReceived(jpeg: ByteArray) {}
        /** The sender ended the AirPlay session (POST /stop) — e.g. dismiss the received-photo overlay. */
        fun onSessionEnded() {}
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
        /**
         * The live receiver: [AirPlayPhotoReceiver] — a pure-Kotlin legacy-AirPlay photo receiver
         * (mDNS advertise + embedded HTTP server + `PUT /photo`). No NDK/FairPlay (that's only needed
         * for mirroring/video — see `docs/airplay-research.md` §9).
         */
        fun create(context: Context): AirPlayReceiver = AirPlayPhotoReceiver(context.applicationContext)
    }
}

/**
 * Original compile-only placeholder, kept for reference. Superseded by [AirPlayPhotoReceiver]; no
 * longer returned by [AirPlayReceiver.create].
 */
@Suppress("unused")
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
