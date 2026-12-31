package com.adam.photoframe

import org.json.JSONArray
import org.json.JSONObject

/**
 * Shared (de)serialization for a list of [Photo]s, used by the on-device caches (the slideshow
 * playlist and per-album lists) so a screen can show its grid instantly from the last saved list and
 * refresh from the network in the background. Reactions/comments are not persisted (they're small,
 * change often, and refresh on the background fetch); everything needed to render a thumbnail is.
 */
object PhotoJson {

    fun encode(list: List<Photo>): String {
        val arr = JSONArray()
        for (p in list) arr.put(JSONObject().apply {
            put("revision", p.assetRevision); put("id", p.id); put("uri", p.uri)
            p.fallbackUri?.let { put("fallbackUri", it) }
            put("width", p.width); put("height", p.height)
            put("dateTaken", p.dateTaken)
            p.caption?.let { put("caption", it) }
            put("source", p.source)
            put("isVideo", p.isVideo)
            p.videoUrl?.let { put("videoUrl", it) }
        })
        return arr.toString()
    }

    fun decode(text: String): List<Photo> = try {
        val arr = JSONArray(text)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = o.optString("id").takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            Photo(
                id = id, assetRevision = o.optString("revision"),
                uri = o.optString("uri"),
                fallbackUri = o.optString("fallbackUri").takeIf { it.isNotEmpty() },
                width = o.optInt("width"),
                height = o.optInt("height"),
                dateTaken = o.optLong("dateTaken"),
                caption = o.optString("caption").takeIf { it.isNotEmpty() },
                source = o.optString("source"),
                isVideo = o.optBoolean("isVideo"),
                videoUrl = o.optString("videoUrl").takeIf { it.isNotEmpty() }
            )
        }
    } catch (_: Exception) { emptyList() }
}
