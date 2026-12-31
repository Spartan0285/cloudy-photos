package com.adam.photoframe

/**
 * In-app Wi-Fi control for the (rooted) frame. Android 11+ forbids a normal app from joining an
 * arbitrary password-protected network, so the picker is only truly functional with root: we drive
 * the framework's own `cmd wifi` shell over `su`. Everything here is pure process I/O (no network,
 * no context) and must be called off the main thread.
 *
 * On a non-rooted device [available] is false and the caller falls back to the system Wi-Fi panel.
 */
object WifiController {

    /** One scanned network, already de-duplicated to the strongest BSSID for its SSID. */
    data class Net(val ssid: String, val rssi: Int, val secured: Boolean) {
        /** 0..3 filled arcs, iOS-style thresholds. */
        val bars: Int get() = when {
            rssi >= -60 -> 3
            rssi >= -70 -> 2
            rssi >= -80 -> 1
            else -> 0
        }
    }

    /**
     * Runs [cmd] (argv) as root. These frames carry an AOSP-style `su` (`su <uid> <cmd> [args]`,
     * which execs the command directly so args with spaces survive); some rooted builds only have
     * the Magisk-style `su -c "<cmd>"`. Try both; return combined stdout+stderr on a clean run.
     */
    private fun su(vararg cmd: String): String? {
        val forms = listOf(
            listOf("su", "0") + cmd,
            listOf("su", "root") + cmd,
            listOf("su", "-c", cmd.joinToString(" "))   // last resort; breaks on spaces
        )
        for (full in forms) {
            try {
                val p = ProcessBuilder(full).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().use { it.readText() }
                val code = p.waitFor()
                if (code == 0 && !out.contains("invalid uid") && !out.contains("not permitted") &&
                    !out.contains("inaccessible or not found")) return out
            } catch (_: Exception) { /* try next form */ }
        }
        return null
    }

    /** True if the app can obtain root — i.e. the in-app picker can actually join networks. */
    fun available(): Boolean = su("id")?.contains("uid=0") == true

    /** SSID of the currently-connected Wi-Fi, or null if none/unknown. */
    fun currentSsid(): String? {
        val out = su("cmd", "wifi", "status") ?: return null
        val m = Regex("""connected to "([^"]*)"""").find(out) ?: return null
        return m.groupValues[1].ifBlank { null }
    }

    /**
     * Triggers a scan and parses `cmd wifi list-scan-results`. The columns BSSID / Frequency / RSSI
     * / Age are space-free; the trailing Flags token (e.g. `[WPA2-PSK-CCMP][ESS]`) has no internal
     * spaces, so the SSID is whatever sits between the Age field and that last token — which lets
     * SSIDs with spaces ("Apple Network 37ae79") survive. Hidden (blank-SSID) rows are dropped.
     * De-duplicated by SSID keeping the strongest signal; connected network sorted first.
     */
    suspend fun scan(): List<Net> {
        su("cmd", "wifi", "start-scan")
        return awaitResults { readResults() }
    }

    // start-scan only enqueues work. Keep "Scanning…" visible on a cold cache.
    internal suspend fun awaitResults(read: () -> List<Net>): List<Net> {
        for (wait in listOf(0L, 350L, 650L, 1000L, 1500L, 2000L)) {
            kotlinx.coroutines.delay(wait)
            val networks = read()
            if (networks.isNotEmpty()) return networks
        }
        return emptyList()
    }

    private fun readResults(): List<Net> {
        val out = su("cmd", "wifi", "list-scan-results") ?: return emptyList()
        val line = Regex("""^\s*(\S+)\s+(\d+)\s+(-?\d+)\s+([\d.]+)\s+(.*)$""")
        val best = LinkedHashMap<String, Net>()
        for (raw in out.lineSequence()) {
            val m = line.find(raw) ?: continue
            val rssi = m.groupValues[3].toIntOrNull() ?: continue
            val tail = m.groupValues[5].trim()
            if (tail.isEmpty()) continue
            // Peel the flags: the final whitespace-delimited token when it looks like bracket flags.
            // A flags-only tail (no space) means the SSID is hidden — skip it.
            val lastSp = tail.lastIndexOf(' ')
            val flags = if (lastSp >= 0) tail.substring(lastSp + 1) else tail
            if (flags.startsWith("[") && lastSp < 0) continue   // hidden network (blank SSID)
            val ssid = (if (flags.startsWith("[")) tail.substring(0, lastSp) else tail).trim()
            if (ssid.isEmpty()) continue
            val secured = Regex("WPA|RSN|PSK|SAE|WEP").containsMatchIn(flags)
            val prev = best[ssid]
            if (prev == null || rssi > prev.rssi) best[ssid] = Net(ssid, rssi, secured)
        }
        if (best.isEmpty()) return emptyList()
        val current = currentSsid()
        return best.values.sortedWith(
            compareByDescending<Net> { it.ssid == current }.thenByDescending { it.rssi }
        )
    }

    /** Security type keyword for `connect-network`. */
    private fun kind(net: Net): String = if (net.secured) "wpa2" else "open"

    /**
     * Joins [net], supplying [password] for a secured network. Returns true if, shortly afterward,
     * the frame reports it as the connected SSID. Blocks up to a few seconds while the link forms.
     */
    fun connect(net: Net, password: String): Boolean {
        val args = mutableListOf("cmd", "wifi", "connect-network", net.ssid, kind(net))
        if (net.secured) args.add(password)
        su(*args.toTypedArray()) ?: return false
        repeat(12) {
            Thread.sleep(600)
            if (currentSsid() == net.ssid) return true
        }
        return currentSsid() == net.ssid
    }
}
