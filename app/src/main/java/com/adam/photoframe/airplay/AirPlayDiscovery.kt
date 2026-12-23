package com.adam.photoframe.airplay

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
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

    private val appContext = context.applicationContext
    private val nsd = appContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private val found = ConcurrentHashMap<String, AirPlayDevice>()
    private var listener: Listener? = null
    private var discoveryListener: NsdManager.DiscoveryListener? = null
    /** This frame's own AirPlay-receiver device id, so discovery hides the frame's own advertisement
     *  (the frame runs [AirPlayPhotoReceiver], which NsdManager would otherwise report back to us). */
    private var selfDeviceId: String? = null
    /** Held while discovering so the OS keeps delivering mDNS multicast to this app (needed on this
     *  frame's Wi-Fi stack — see `docs/airplay-research.md` §4). Released in [stop]. */
    private var multicastLock: WifiManager.MulticastLock? = null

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
        selfDeviceId = try { AirPlayPhotoReceiver.localDeviceId(appContext) } catch (_: Throwable) { null }

        // mDNS arrives over multicast; some OEM Wi-Fi stacks (this frame included) drop it unless a
        // MulticastLock is held. Acquire before browsing; released in stop(). Needs the manifest's
        // CHANGE_WIFI_MULTICAST_STATE permission.
        try {
            multicastLock = wifi?.createMulticastLock("cloudy-airplay")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MulticastLock acquire failed: ${t.message}")
        }

        val dl = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.d(TAG, "discovery started: $serviceType")
            }

            override fun onServiceFound(info: NsdServiceInfo) {
                // Resolve to get host/port/TXT. NsdManager allows only ONE resolveService in flight at
                // a time (a second overlapping call fails with FAILURE_ALREADY_ACTIVE=3), so queue them.
                enqueueResolve(info)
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
        try { multicastLock?.takeIf { it.isHeld }?.release() } catch (t: Throwable) {
            Log.w(TAG, "MulticastLock release failed: ${t.message}")
        }
        multicastLock = null
        synchronized(resolveLock) {
            resolveQueue.clear()
            resolveInFlight = false
            retryCounts.clear()
        }
        listener = null
        found.clear()
        selfDeviceId = null
        running = false
    }

    /** Snapshot of currently-known devices. */
    fun devices(): List<AirPlayDevice> = found.values.toList()

    /** True when a resolved service is the frame's OWN AirPlay receiver (so it isn't listed as a cast
     *  target). Primary match is the advertised `deviceid`; the instance name is a backstop for when
     *  NsdManager fails to surface our TXT. */
    private fun isSelf(info: NsdServiceInfo, device: AirPlayDevice): Boolean {
        val id = selfDeviceId
        val txtId = device.txt["deviceid"]
        if (id != null && txtId != null && txtId.equals(id, ignoreCase = true)) return true
        return info.serviceName == AirPlayPhotoReceiver.SERVICE_NAME
    }

    // ---------------- Serialized resolution ----------------
    // NsdManager.resolveService accepts only one request at a time; overlapping calls fail with
    // FAILURE_ALREADY_ACTIVE (3). We therefore pump a single resolution at a time through a queue,
    // starting the next from each listener callback, with a bounded retry for the ALREADY_ACTIVE race.

    private val resolveLock = Any()
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    private var resolveInFlight = false
    private val retryCounts = HashMap<String, Int>()
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    private fun enqueueResolve(info: NsdServiceInfo) {
        synchronized(resolveLock) {
            // De-dupe: if it's already queued for this service name, skip.
            if (resolveQueue.any { it.serviceName == info.serviceName }) return
            resolveQueue.addLast(info)
        }
        pumpResolve()
    }

    private fun pumpResolve() {
        val next: NsdServiceInfo
        synchronized(resolveLock) {
            if (!running || resolveInFlight) return
            next = resolveQueue.removeFirstOrNull() ?: return
            resolveInFlight = true
        }
        resolve(next)
    }

    /** Mark the current resolution finished and start the next queued one. */
    private fun finishResolve() {
        synchronized(resolveLock) { resolveInFlight = false }
        pumpResolve()
    }

    private fun resolve(info: NsdServiceInfo) {
        val resolveListener = object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                val name = serviceInfo.serviceName ?: ""
                // ALREADY_ACTIVE (3) means we raced the platform's single-resolver limit: re-queue
                // with a short backoff (bounded) and move on to the next in the meantime.
                if (errorCode == NsdManager.FAILURE_ALREADY_ACTIVE && running) {
                    val tries = synchronized(resolveLock) {
                        val n = (retryCounts[name] ?: 0) + 1; retryCounts[name] = n; n
                    }
                    if (tries <= MAX_RESOLVE_RETRIES) {
                        handler.postDelayed({ enqueueResolve(serviceInfo) }, RESOLVE_RETRY_MS)
                    } else {
                        Log.w(TAG, "resolve gave up for $name after $tries tries")
                    }
                } else {
                    Log.w(TAG, "resolve failed $name ($errorCode)")
                }
                finishResolve()
            }

            override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                synchronized(resolveLock) { retryCounts.remove(serviceInfo.serviceName) }
                val device = serviceInfo.toAirPlayDevice()
                if (isSelf(serviceInfo, device)) {
                    Log.d(TAG, "ignoring own advertisement: ${serviceInfo.serviceName}")
                    finishResolve()
                    return
                }
                found[serviceInfo.serviceName] = device
                listener?.onDeviceFound(device)
                finishResolve()
            }
        }
        try {
            nsd.resolveService(info, resolveListener)
        } catch (t: Throwable) {
            Log.w(TAG, "resolveService threw: ${t.message}")
            finishResolve()
        }
    }

    companion object {
        private const val TAG = "AirPlayDiscovery"
        private const val MAX_RESOLVE_RETRIES = 4
        private const val RESOLVE_RETRY_MS = 250L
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
