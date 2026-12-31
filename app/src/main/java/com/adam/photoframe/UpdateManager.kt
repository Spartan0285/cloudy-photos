package com.adam.photoframe

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Calendar

/**
 * Orchestrates background update checks and the overnight auto-install window.
 *
 * [tick] runs periodically from the always-on slideshow: it checks GitHub at most once every
 * [CHECK_INTERVAL], records any newer version (which lights the Settings / gear badge), and — if
 * auto-update is on and the clock is inside the user's window — downloads and installs it. Installs
 * are silent via root where available (the gift frame); elsewhere the badge stays for a one-tap
 * install from Settings. Only a public GitHub repo is read; no private data ever leaves the device.
 */
object UpdateManager {
    private const val CHECK_INTERVAL = 6 * 60 * 60 * 1000L  // 6h between network checks

    fun currentVersion(ctx: Context): String =
        try { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName ?: "0" }
        catch (_: Exception) { "0" }

    /** True if [hour] (0-23) is within [start, end); handles windows that wrap past midnight. */
    fun inWindow(hour: Int, start: Int, end: Int): Boolean = when {
        start == end -> false
        start < end  -> hour in start until end
        else         -> hour >= start || hour < end
    }

    /** True iff a version newer than the one installed is recorded as pending. Side-effect: clears a
     *  stale [Prefs.pendingUpdateVersion] when it is not actually newer (e.g. right after we updated
     *  to it), so the gear/Settings badge can't linger until the next network check. Local-only — no
     *  network, so the badge self-corrects even offline. */
    fun hasPendingUpdate(ctx: Context, prefs: Prefs): Boolean {
        val pending = prefs.pendingUpdateVersion
        if (pending.isEmpty()) return false
        if (UpdateChecker.isNewer(pending, currentVersion(ctx))) return true
        prefs.pendingUpdateVersion = ""
        return false
    }

    internal fun pendingAfterCheck(previous: String, result: UpdateChecker.ReleaseCheck?) =
        if (result == null) previous else result.update?.version.orEmpty()

    suspend fun check(ctx: Context, prefs: Prefs): UpdateChecker.ReleaseCheck? {
        val result = UpdateChecker.check(currentVersion(ctx)) ?: return null
        val prior = prefs.pendingUpdateVersion
        prefs.pendingUpdateVersion = pendingAfterCheck(prior, result)
        if (prior != prefs.pendingUpdateVersion) prefs.lastInstallAttempt = 0
        prefs.lastUpdateCheck = System.currentTimeMillis()
        return result
    }

    internal fun retryDue(now: Long, last: Long) =
        last == 0L || now < last || now - last >= CHECK_INTERVAL

    fun tick(ctx: Context, prefs: Prefs, scope: CoroutineScope) {
        scope.launch {
            val now = System.currentTimeMillis()
            val fresh = if (retryDue(now, prefs.lastUpdateCheck)) check(ctx, prefs) ?: return@launch else null
            if (!hasPendingUpdate(ctx, prefs) || !retryDue(now, prefs.lastInstallAttempt)) return@launch
            val hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
            if (prefs.autoUpdate && inWindow(hour, prefs.updateWindowStart, prefs.updateWindowEnd)) {
                val update = (fresh ?: check(ctx, prefs))?.update ?: return@launch
                prefs.lastInstallAttempt = now
                installNow(ctx, prefs, update)
            }
        }
    }

    private suspend fun installNow(ctx: Context, prefs: Prefs, upd: UpdateChecker.Update): Boolean = withContext(Dispatchers.IO) {
        val apk = UpdateChecker.download(ctx, upd) ?: return@withContext false
        if (UpdateChecker.rootAvailable() && UpdateChecker.installSilent(apk)) {
            prefs.pendingUpdateVersion = ""   // app will relaunch as the new version
            true
        } else {
            withContext(Dispatchers.Main) { UpdateChecker.install(ctx, apk) }  // system prompt
            false
        }
    }
}
