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
    val videoUrl: String? = null,
    /** Reactions left on this photo in the shared album, newest-ish first. */
    val reactions: List<Reaction> = emptyList(),
    val assetRevision: String = ""
)

/** A reaction left on a photo. [authorName] is only known for the album owner (iCloud's public
 *  access withholds other participants' names), so it's null for everyone else. */
data class Reaction(
    val emoji: String,
    val authorName: String? = null
)

/** A comment left on a shared album (album-level in iCloud's public data). [authorName] is only
 *  known for the album owner (null for other participants). */
data class AlbumComment(
    val text: String,
    val time: Long,
    val authorName: String? = null
)

/** Stable across renewed download URLs, distinct when the source actually changes. */
internal val Photo.cacheId: String get() = if (assetRevision.isEmpty()) id else "$id@$assetRevision"
