package com.adam.photoframe

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Turns a US ZIP or a city name into latitude/longitude (no API key). */
object GeocodeService {
    private const val TAG = "Geocode"

    data class Place(val lat: Double, val lon: Double, val label: String)

    fun resolve(input: String): Place? {
        val q = input.trim()
        if (q.isEmpty()) return null
        return if (q.matches(Regex("\\d{5}"))) resolveZip(q) ?: resolveName(q)
        else resolveName(q)
    }

    /** US ZIP via zippopotam.us */
    private fun resolveZip(zip: String): Place? { return try {
        val j = getJson(URL("https://api.zippopotam.us/us/$zip")) ?: return null
        val place = j.optJSONArray("places")?.optJSONObject(0) ?: return null
        val lat = place.optString("latitude").toDoubleOrNull() ?: return null
        val lon = place.optString("longitude").toDoubleOrNull() ?: return null
        val city = place.optString("place name")
        val state = place.optString("state abbreviation")
        Place(lat, lon, listOfNotNull(city.ifBlank { null }, state.ifBlank { null }).joinToString(", ").ifBlank { zip })
    } catch (e: Exception) { Log.w(TAG, "zip failed", e); null } }

    /** City/place name via Open-Meteo geocoding */
    private fun resolveName(name: String): Place? { return try {
        val url = URL("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&format=json&name=" +
            URLEncoder.encode(name, "UTF-8"))
        val j = getJson(url) ?: return null
        val r = j.optJSONArray("results")?.optJSONObject(0) ?: return null
        val lat = r.optDouble("latitude", Double.NaN)
        val lon = r.optDouble("longitude", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return null
        val label = listOfNotNull(
            r.optString("name").ifBlank { null },
            r.optString("admin1").ifBlank { null }
        ).joinToString(", ").ifBlank { name }
        Place(lat, lon, label)
    } catch (e: Exception) { Log.w(TAG, "name failed", e); null } }

    private fun getJson(url: URL): JSONObject? {
        val conn = url.openConnection() as HttpURLConnection
        return try {
            conn.connectTimeout = 12000; conn.readTimeout = 15000
            conn.setRequestProperty("User-Agent", "PhotoFrame/1.0")
            if (conn.responseCode !in 200..299) return null
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } catch (e: Exception) { null } finally { conn.disconnect() }
    }
}
