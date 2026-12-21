package com.adam.photoframe

/** A single photo to display, from any source. */
data class Photo(
    val id: String,
    /** How to load it: a remote https URL, or a local file:// / content:// URI string. */
    val uri: String,
    /** Lower-res derivative to fall back to if [uri] (full res) fails to load. */
    val fallbackUri: String? = null,
    val width: Int = 0,
    val height: Int = 0,
    /** Epoch millis the photo was taken/created, if known. 0 = unknown. */
    val dateTaken: Long = 0L,
    val caption: String? = null,
    val source: String = "",
    /** True when this item is a video; [videoUrl] is then the playable stream and [uri] a poster still. */
    val isVideo: Boolean = false,
    val videoUrl: String? = null
)

/** Memory / title card shown occasionally between photos, Apple "Memories" style. */
data class MemoryCard(
    val title: String,
    val subtitle: String?,
    /** The photo used as the (blurred, dimmed) backdrop for the card. */
    val backdrop: Photo?
)
