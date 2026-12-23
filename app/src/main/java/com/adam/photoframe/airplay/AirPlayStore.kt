package com.adam.photoframe.airplay

import android.content.Context
import java.util.UUID

/**
 * Persistent AirPlay pairing state, kept in a private SharedPreferences file (never committed; lives
 * only on the device). Holds this frame's stable HAP controller identity (a pairing id + an Ed25519
 * long-term secret key, created once) and, per receiver, the accessory credentials returned by a
 * successful pair-setup so later sessions can pair-verify without asking for the PIN again.
 */
object AirPlayStore {
    private const val FILE = "airplay_pairings"
    private const val KEY_CLIENT_ID = "client_id"
    private const val KEY_CLIENT_LTSK = "client_ltsk"      // hex of the 32-byte Ed25519 seed
    private const val PAIR_PREFIX = "pair_"                // pair_<deviceId> → "<accessoryId>|<ltpkHex>"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    /** This frame's stable controller pairing id (a UUID string), created on first use. */
    fun clientId(ctx: Context): String {
        val p = prefs(ctx)
        return p.getString(KEY_CLIENT_ID, null) ?: UUID.randomUUID().toString().also {
            p.edit().putString(KEY_CLIENT_ID, it).apply()
        }
    }

    /** This frame's Ed25519 long-term secret (32-byte seed), created on first use. */
    fun clientLtsk(ctx: Context): ByteArray {
        val p = prefs(ctx)
        p.getString(KEY_CLIENT_LTSK, null)?.let { return unhex(it) }
        val seed = Ed25519Util.newSeed()
        p.edit().putString(KEY_CLIENT_LTSK, hex(seed)).apply()
        return seed
    }

    fun pairing(ctx: Context, deviceId: String): PairCreds? {
        val raw = prefs(ctx).getString(PAIR_PREFIX + deviceId, null) ?: return null
        val sep = raw.indexOf('|')
        if (sep <= 0) return null
        return PairCreds(raw.substring(0, sep), unhex(raw.substring(sep + 1)))
    }

    fun savePairing(ctx: Context, deviceId: String, creds: PairCreds) {
        prefs(ctx).edit()
            .putString(PAIR_PREFIX + deviceId, creds.accessoryId + "|" + hex(creds.accessoryLtpk))
            .apply()
    }

    fun forgetPairing(ctx: Context, deviceId: String) {
        prefs(ctx).edit().remove(PAIR_PREFIX + deviceId).apply()
    }

    private fun unhex(s: String): ByteArray =
        ByteArray(s.length / 2) { ((s[2 * it].digitToInt(16) shl 4) or s[2 * it + 1].digitToInt(16)).toByte() }
}
