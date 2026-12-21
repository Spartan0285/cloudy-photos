package com.adam.photoframe

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/** Current weather from Open-Meteo (no API key required). */
object WeatherService {
    private const val TAG = "Weather"

    data class Weather(val tempC: Double, val code: Int) {
        fun tempDisplay(fahrenheit: Boolean): String {
            val t = if (fahrenheit) tempC * 9 / 5 + 32 else tempC
            return "${Math.round(t)}\u00B0"
        }
        /** Small emoji glyph for the WMO weather code. */
        fun glyph(): String = when (code) {
            0 -> "\u2600\uFE0F"                 // clear
            1, 2 -> "\uD83C\uDF24\uFE0F"        // mostly clear
            3 -> "\u2601\uFE0F"                 // overcast
            45, 48 -> "\uD83C\uDF2B\uFE0F"      // fog
            in 51..67 -> "\uD83C\uDF26\uFE0F"   // drizzle/rain
            in 71..77 -> "\uD83C\uDF28\uFE0F"   // snow
            in 80..82 -> "\uD83C\uDF27\uFE0F"   // showers
            in 95..99 -> "\u26C8\uFE0F"         // thunderstorm
            else -> ""
        }
    }

    fun fetch(lat: Double, lon: Double): Weather? {
        if (lat.isNaN() || lon.isNaN()) return null
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code")
            conn = (url.openConnection() as HttpURLConnection).apply { connectTimeout = 10000; readTimeout = 10000 }
            if (conn.responseCode in 200..299) {
                val body = conn.inputStream.bufferedReader().use { it.readText() }
                val cur = JSONObject(body).optJSONObject("current") ?: return null
                Weather(cur.optDouble("temperature_2m", Double.NaN), cur.optInt("weather_code", -1))
                    .takeIf { !it.tempC.isNaN() }
            } else {
                try { conn.errorStream?.close() } catch (_: Exception) {}
                null
            }
        } catch (e: Exception) {
            Log.w(TAG, "weather fetch failed", e); null
        } finally {
            // Always release the connection; this runs every 30 min for weeks and would otherwise
            // leak sockets / file descriptors on flaky Wi-Fi until networking stalls.
            try { conn?.disconnect() } catch (_: Exception) {}
        }
    }
}
