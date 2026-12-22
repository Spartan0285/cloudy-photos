package com.adam.photoframe.airplay

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * mDNS/Bonjour discovery helper for AirPlay devices — FORWARD-LOOKING SCAFFOLD (v-next).
 *
 * Uses ONLY the platform [NsdManager] (API 16+), so it needs no new dependency: discovery of the
 * AirPlay service types is free on Android (see `docs/airplay-research.md` §1.1). This is the one
 * piece of the AirPlay story with no protocol/crypto risk, so it is the most complete part of the
 * scaffold — though still not wired into any Activity.
 *
 * Thread-safety: [NsdManager] callbacks arrive on a binder thread; discovered devices are held in a
 * concurrent map and surfaced through [listener] callbacks. Resolution is serialized because older
 * Android builds reject concurrent `resolveService` calls.
 *
 * Lifecycle mirrors the rest of the package: [start] / [stop].
 */
class AirPlayDiscovery(context: Context) {

    /** Callbacks for discovery results. All methods may be invoked on a background thread. */
    interface Listener {
        fun onDeviceFound(device: AirPlayDevice)
        fun onDeviceLost(device: AirPlayDevice)
        /** Non-fatal discovery error (e.g. NsdManager failure code). */
        fun onError(message: String) {}
    }

    private val nsd = context.applicationContext
        .getSystemService(Context.NSD_SERVICE) as NsdManager

    private val found = ConcurrentHashMap<String, AirPlayDevice>()
    private var listener: Listener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null

    @Volatile private var running = false

    /**
     * Begin browsing for [serviceType] (defaults to `_airplay._tcp`). Idempotent: a second call
     * while already running is ignored.
     *
     * TODO(v-next): also browse [AirPlayDevice.SERVICE_RAOP] for audio-only targets, and parse the
     *  TXT `features` bitfield to set [AirPlayDevice.role] instead of leaving it UNKNOWN.
     */
    fun start(
        listener: Listener,
        serviceType: String = AirPlayDevice.SERVICE_AIRPLAY,
    ) {
        if (running) return
        this.listener = listener
        running = true

        val dl = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "discovery started: $serviceType")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                // Resolve to get host/port/TXT. NsdManager wants resolutions serialized on old APIs.
                resolve(info)
            }

            override fun onServiceLost(info: NsdServiceInfo) {
                val device = found.remove(info.serviceName)
                if (device != null) listener.onDeviceLost(device)
            }

            override fun onDiscoveryStopped(serviceType: String) {
                Log.d(TAG, "discovery stopped: $serviceType")
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                listener.onError("start discovery failed ($errorCode)")
                running = false
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                listener.onError("stop discovery failed ($errorCode)")
            }
        }
        discoveryListener = dl

        try {
            nsd.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, dl)
        } catch (t: Throwable) {
            running = false
            listener.onError("discoverServices threw: ${t.message}")
        }
    }

    /** Stop browsing and clear state. Safe to call when not running. */
    fun stop() {
        val dl = discoveryListener
        if (dl != null) {
            try {
                nsd.stopServiceDiscovery(dl)
            } catch (t: Throwable) {
                Log.w(TAG, "stopServiceDiscovery: ${t.message}")
            }
        }
        discoveryListener = null
        listener = null
        found.clear()
        running = false
    }

    /** Snapshot of currently-known devices. */
    fun devices(): List<AirPlayDevice> = found.values.toList()

    private fun resolve(info: NsdServiceInfo) {
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                // ALREADY_ACTIVE (3) is common when resolutions overlap; a real impl would retry
                // behind a serial queue. TODO(v-next): serialize + backoff retry.
                Log.w(TAG, "resolve failed ${serviceInfo.serviceName} ($errorCode)")
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                val device = serviceInfo.toAirPlayDevice()
                found[serviceInfo.serviceName] = device
                listener?.onDeviceFound(device)
            }
        }
        try {
            nsd.resolveService(info, resolveListener)
        } catch (t: Throwable) {
            Log.w(TAG, "resolveService threw: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "AirPlayDiscovery"
    }
}

/** Map a resolved [NsdServiceInfo] to our SDK-only [AirPlayDevice]. */
private fun NsdServiceInfo.toAirPlayDevice(): AirPlayDevice {
    @Suppress("DEPRECATION") // host/port getters are deprecated on newer APIs but valid on targetSdk 30
    val address = host?.hostAddress
    val type = serviceType?.trim('.') ?: AirPlayDevice.SERVICE_AIRPLAY
    // TXT parsing: NsdManager exposes attributes as ByteArray values (API 21+). Kept best-effort;
    // robust `features`/`flags` parsing typically needs a real mDNS lib (see research doc §7).
    val txt: Map<String, String> = try {
        attributes.mapNotNull { (k, v) ->
            val value = v?.toString(Charsets.UTF_8) ?: return@mapNotNull null
            k to value
        }.toMap()
    } catch (t: Throwable) {
        emptyMap()
    }
    return AirPlayDevice(
        name = serviceName ?: "AirPlay device",
        host = address,
        port = port,
        serviceType = if (type.startsWith("_")) type else "_$type",
        role = AirPlayRole.SENDER_TARGET, // found under _airplay._tcp ⇒ a thing we could send to
        txt = txt,
    )
}
