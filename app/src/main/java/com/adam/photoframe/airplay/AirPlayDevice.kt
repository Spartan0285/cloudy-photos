package com.adam.photoframe.airplay

/**
 * AirPlay support — FORWARD-LOOKING SCAFFOLD (v-next). Nothing in this package is referenced by any
 * Activity yet; it compiles against the existing SDK only (no new Gradle deps, no manifest changes).
 * See `docs/airplay-research.md` for the protocol background, licensing, and the real-implementation
 * cost (dependencies / permissions / native build) that this scaffold deliberately does NOT add.
 */

/** Which AirPlay role a [AirPlayDevice] can act as, relative to this frame. */
enum class AirPlayRole {
    /** A device the frame can send stills/video to (e.g. an Apple TV). Advertises `_airplay._tcp`. */
    SENDER_TARGET,
    /** A source that would send to the frame if it ran a receiver (e.g. an iPhone). */
    RECEIVER_SOURCE,
    /** Role not yet determined from the service's TXT/feature bits. */
    UNKNOWN,
}

/**
 * One AirPlay-capable device discovered on the LAN via mDNS/Bonjour (`_airplay._tcp` / `_raop._tcp`).
 *
 * Kept deliberately small and SDK-only — this is the shared currency between [AirPlayDiscovery],
 * [AirPlaySender] and [AirPlayReceiver]. Richer fields (the `features`/`flags` bitfield, `model`,
 * `srcvers`, pairing public key `pk`) come from the service TXT records; parsing those robustly
 * typically needs a real mDNS lib (see research doc §1.1 / §7) and is left as a TODO.
 */
data class AirPlayDevice(
    /** Bonjour instance name, e.g. "Living Room" (from the mDNS service name). */
    val name: String,
    /** Resolved host/IP; null until the service has been resolved. */
    val host: String? = null,
    /** Resolved TCP port of the device's AirPlay HTTP server; null until resolved. */
    val port: Int = 0,
    /** The mDNS service type this was found under, e.g. "_airplay._tcp" or "_raop._tcp". */
    val serviceType: String = SERVICE_AIRPLAY,
    /** Best guess at how the frame could interact with this device. */
    val role: AirPlayRole = AirPlayRole.UNKNOWN,
    /** Raw TXT key/value pairs from the mDNS record (e.g. "features", "model", "srcvers", "pk"). */
    val txt: Map<String, String> = emptyMap(),
) {
    /** True once we have enough to open an HTTP connection. */
    val isResolved: Boolean get() = !host.isNullOrEmpty() && port > 0

    /**
     * A video/photo receiver (Apple TV, Mac, AirPlay-capable TV) rather than an audio-only speaker
     * (HomePod, AirPlay speaker). Judged from the TXT `model` and the `features` bitfield. Deliberately
     * conservative: a device is hidden only when it clearly identifies as audio-only, so a real screen is
     * never filtered out just because its TXT is sparse or uses an unexpected format.
     */
    val isScreen: Boolean
        get() {
            // Model is the reliable signal: the audio-only AirPlay families are HomePod (AudioAccessory*)
            // and AirPort Express (AirPort*); everything else (Apple TV, Mac, AirPlay-capable TVs) is a
            // screen. The features bitfield does NOT carry a dependable photo/screen bit across tvOS
            // versions — modern Apple TVs clear the legacy photo bit, so testing it hides real screens.
            val model = (txt["model"] ?: txt["am"] ?: "")
            val audioOnly = model.startsWith("AudioAccessory", ignoreCase = true) ||
                model.startsWith("AirPort", ignoreCase = true)
            return !audioOnly
        }

    /** Base URL of the device's AirPlay HTTP server, or null if unresolved. */
    val baseUrl: String? get() = if (isResolved) "http://$host:$port" else null

    companion object {
        const val SERVICE_AIRPLAY = "_airplay._tcp"
        const val SERVICE_RAOP = "_raop._tcp"
    }
}
