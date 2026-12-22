package com.adam.photoframe.airplay

import android.content.Context

/**
 * Sender side — the frame casts its slideshow/stills to an AirPlay target (e.g. an Apple TV).
 * FORWARD-LOOKING SCAFFOLD (v-next): interface + lifecycle + a no-op default implementation. Not
 * wired into any Activity; compiles against the existing SDK only.
 *
 * The realistic first target is **photo casting** over the legacy AirPlay HTTP API (`PUT /photo`
 * with JPEG bytes) — see `docs/airplay-research.md` §3/§6. Video (`POST /play`) and AirPlay-2
 * pairing (SRP/X25519/HKDF) are documented there as later, higher-risk steps.
 */
interface AirPlaySender {

    /** State of the sender, surfaced to UI. */
    enum class State { IDLE, CONNECTING, CONNECTED, ERROR }

    /** Observe sender state / errors. Callbacks may arrive on a background thread. */
    interface Listener {
        fun onStateChanged(state: State) {}
        fun onError(message: String) {}
    }

    /** Begin a session to [device]. Discovery is the caller's job (see [AirPlayDiscovery]). */
    fun start(device: AirPlayDevice, listener: Listener? = null)

    /** Tear down the current session. Safe to call when idle. */
    fun stop()

    /**
     * Push a single still image (JPEG bytes) to the connected device.
     * @param transition optional AirPlay transition name ("None", "Dissolve", "SlideLeft", …).
     * @return true if accepted. The stub returns false (not implemented).
     */
    fun sendPhoto(jpeg: ByteArray, transition: String = "None"): Boolean

    val state: State

    companion object {
        /** Factory for the current (stub) implementation. */
        fun create(context: Context): AirPlaySender = StubAirPlaySender(context.applicationContext)
    }
}

/**
 * Compile-ready placeholder. Does no network I/O. Every protocol step is a TODO pointing at the
 * research doc; this exists so the package builds and a future version has a seam to fill.
 */
internal class StubAirPlaySender(
    @Suppress("unused") private val appContext: Context,
) : AirPlaySender {

    private var listener: AirPlaySender.Listener? = null
    override var state: AirPlaySender.State = AirPlaySender.State.IDLE
        private set

    override fun start(device: AirPlayDevice, listener: AirPlaySender.Listener?) {
        this.listener = listener
        // TODO(v-next): open an HTTP/1.1 connection to device.baseUrl; if the target demands
        //  AirPlay-2 pairing, run pair-setup/pair-verify (SRP-6a + X25519 + HKDF, crib from the
        //  MIT-licensed java-airplay-lib) before any /photo. See research doc §1.3 / §3.
        transition(AirPlaySender.State.ERROR)
        listener?.onError("AirPlay sender not yet implemented (scaffold).")
    }

    override fun stop() {
        listener = null
        transition(AirPlaySender.State.IDLE)
    }

    override fun sendPhoto(jpeg: ByteArray, transition: String): Boolean {
        // TODO(v-next): HTTP PUT {baseUrl}/photo with body=jpeg, header X-Apple-Transition=transition,
        //  Content-Type image/jpeg. Handle 200/412(cache-miss)/401(needs pairing). Research doc §1.2.
        return false
    }

    private fun transition(next: AirPlaySender.State) {
        state = next
        listener?.onStateChanged(next)
    }
}
