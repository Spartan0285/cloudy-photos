package com.phairplay.util

import android.util.Log

/**
 * Logger — a thin wrapper over android.util.Log for the ported PhairPlay AirPlay receiver.
 *
 * Ported into Cloudy Photos from PhairPlay (github.com/mazer666/PhairPlay, Apache-2.0). The
 * original backed this on Timber (planted in PhairPlayApp.onCreate); Cloudy Photos has no such
 * plant, so this variant logs directly to Logcat under a single fixed tag — "AirPlayRx", the tag
 * the frame's receiver has always used (see docs/airplay-research.md) so the existing
 * `adb logcat -s AirPlayRx` workflow keeps working.
 *
 * EVERY MESSAGE PASSES THROUGH [LogRedactor] (default [LogRedactionMode.REDACT]) so IP/MAC
 * addresses and signed URLs stay out of shared log excerpts. A local debugging session can turn
 * it off with [setRedactionMode].
 */
object Logger {

    private const val TAG = "AirPlayRx"

    @Volatile
    private var redactionMode: LogRedactionMode = LogRedactionMode.REDACT

    fun setRedactionMode(mode: LogRedactionMode) {
        redactionMode = mode
    }

    fun redactionMode(): LogRedactionMode = redactionMode

    fun v(message: String) { Log.v(TAG, redact(message)) }

    fun d(message: String) { Log.d(TAG, redact(message)) }

    fun i(message: String) { Log.i(TAG, redact(message)) }

    fun w(message: String) { Log.w(TAG, redact(message)) }

    fun e(message: String, throwable: Throwable? = null) {
        if (throwable != null) {
            Log.e(TAG, redact(message), LogRedactor.redactThrowable(throwable))
        } else {
            Log.e(TAG, redact(message))
        }
    }

    internal fun redact(message: String): String =
        if (redactionMode == LogRedactionMode.REDACT) LogRedactor.redact(message) else message
}
