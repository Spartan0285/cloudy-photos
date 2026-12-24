package com.phairplay.service

/**
 * ProtocolState — state of the AirPlay receiver protocol.
 *
 * Ported from PhairPlay (Apache-2.0). In PhairPlay this lived in service/ServiceState.kt alongside
 * the TV service's ActiveConnection/Protocol types; the ported AirPlay receiver subtree imports
 * only this enum, so Cloudy Photos keeps just the enum and drops the rest of the service shell.
 */
enum class ProtocolState {
    /** Protocol is disabled. */
    DISABLED,

    /** Enabled and advertising over mDNS — waiting for a sender. */
    ADVERTISING,

    /** A sender is actively connected and streaming. */
    CONNECTED,

    /** The protocol hit an error (e.g. port already in use). */
    ERROR
}
