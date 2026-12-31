package com.adam.photoframe

import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Reads PUBLIC iCloud shared albums.
 *
 * iOS 27 moved public shared albums ("Anyone with the Link") onto CloudKit Web
 * Services. Links look like:
 *   https://photos.icloud.com/shared/album/<KEY>
 * Flow:
 *   1) POST .../public/records/resolve  {shortGUIDs:[{value:KEY}]}
 *        -> anonymousPublicAccess.token (TTL ~20 min), databasePartition, zoneID
 *   2) POST {partition}/.../shared/records/query  (CPLAssetAndMaster...)
 *        -> CPLMaster records with resJPEGMedRes.downloadURL (a ${f} placeholder
 *           we blank out), dimensions, originalCreationDate; CPLAsset carries captions.
 *
 * Older "Public Website" links (https://www.icloud.com/sharedalbum/#B0...) used
 * the legacy "webstream" API, still supported here as a fallback.
 */
/** Lightweight album info for the Settings gallery: title, owner initials, cover file. */
data class AlbumMeta(val token: String, val name: String, val initials: String, val coverPath: String?)

/** Whether a shared-album link can currently be loaded. */
enum class AlbumStatus { OK, UNAVAILABLE, LOGIN_REQUIRED, NETWORK_ERROR }

object ICloudSharedAlbum {
    private const val TAG = "ICloudAlbum"
    private const val CK_HOST = "ckdatabasews.icloud.com"
    private const val CONTAINER = "com.apple.photos.cloud"
    private const val BUILD = "2646Build24"
    private const val PAGE = 100
    // Cap high enough that realistic family albums are fetched in full. The query has no explicit sort
    // direction, so a partial fetch could keep the OLDEST photos and never show recent additions; the
    // repository sorts the fetched set newest-first, so fetching the whole album is what guarantees the
    // newest show. (At ~50 masters/page, 2000 ≈ 40 pages; guard caps the loop.)
    private const val MAX_PHOTOS = 2000

    // legacy webstream
    private const val WS_START_HOST = "p01-sharedstreams.icloud.com"
    private const val WS_ASSET_BATCH = 20

    fun extractToken(link: String): String? {
        val s = link.trim()
        if (s.isEmpty()) return null
        // bare token
        if (!s.contains("/") && !s.contains("#")) return s
        // legacy public-website: www.icloud.com/sharedalbum/#TOKEN
        s.substringAfter("#", "").takeIf { it.isNotEmpty() }?.let { return it }
        // iOS 27: photos.icloud.com/shared/album/TOKEN
        if (s.contains("/shared/album/"))
            return s.substringAfter("/shared/album/").substringBefore("?").trim('/').substringBefore("/")
        // share.icloud.com/photos/TOKEN
        if (s.contains("/photos/"))
            return s.substringAfter("/photos/").substringBefore("?").substringBefore("/")
        // www.icloud.com/sharedalbum/TOKEN (no #)
        if (s.contains("/sharedalbum/"))
            return s.substringAfter("/sharedalbum/").substringBefore("?").trim('/').substringBefore("/")
        return null
    }

    /** Photos with resolved https download URLs (reactions attached) plus the album's comments, in
     *  ONE network pass. Either list is empty on failure. */
    fun fetchAlbum(link: String, withActivity: Boolean = true): Pair<List<Photo>, List<AlbumComment>> {
        val token = extractToken(link) ?: run { Log.w(TAG, "Missing shared album identifier"); return emptyList<Photo>() to emptyList() }
        // New CloudKit flow first; fall back to legacy webstream for old # links (no comments there).
        val ck = try { fetchViaCloudKit(token, withActivity) } catch (e: Exception) { Log.w(TAG, "CloudKit failed", e); emptyList<Photo>() to emptyList() }
        if (ck.first.isNotEmpty()) return ck
        val ws = try { fetchViaWebstream(token) } catch (e: Exception) { Log.w(TAG, "webstream failed", e); emptyList() }
        return ws to emptyList()
    }

    /** Require a complete asset listing before replacing a known-good playlist. */
    internal fun fetchPlaylist(token: String): List<Photo>? {
        val cloud = runCatching { fetchViaCloudKit(token, true, strict = true).first }.getOrNull()
        if (cloud != null) return cloud
        return runCatching { fetchViaWebstream(token, strict = true) }.getOrNull()
    }

    /** Returns photos with resolved https download URLs, or empty on failure. */
    fun fetch(link: String, withActivity: Boolean = true): List<Photo> = fetchAlbum(link, withActivity).first

    /**
     * Whether [link] can be loaded right now. Lets the UI tell an empty-because-revoked album
     * (show "unavailable", offer Remove) apart from an empty-because-offline one (offer Retry).
     */
    fun resolveStatus(link: String): AlbumStatus {
        val token = extractToken(link) ?: return AlbumStatus.UNAVAILABLE
        return try {
            val url = URL(
                "https://$CK_HOST/database/1/$CONTAINER/production/public/records/resolve" +
                    "?remapEnums=true&clientBuildNumber=$BUILD&clientMasteringNumber=$BUILD&sharing_url_key=${enc(token)}"
            )
            val body = JSONObject().put("shortGUIDs", JSONArray().put(JSONObject().put("value", token)))
            val resp = postJson(url, body.toString()) ?: return AlbumStatus.NETWORK_ERROR
            val result = resp.optJSONArray("results")?.optJSONObject(0) ?: return AlbumStatus.NETWORK_ERROR
            when {
                result.optJSONObject("anonymousPublicAccess")?.optString("token")?.isNotEmpty() == true -> AlbumStatus.OK
                result.optBoolean("requireAppleLogin", false) -> AlbumStatus.LOGIN_REQUIRED
                else -> AlbumStatus.UNAVAILABLE   // e.g. serverErrorCode NOT_FOUND (revoked/changed link)
            }
        } catch (e: Exception) { Log.w(TAG, "resolveStatus failed", e); AlbumStatus.NETWORK_ERROR }
    }

    /** Album-level comments (iCloud's public data does not tie comments to a single photo). */
    fun fetchComments(link: String): List<AlbumComment> = fetchAlbum(link).second

    /**
     * Resolve-only metadata for one album: title, owner initials and an embedded JPEG
     * cover thumbnail (all present in the CloudKit resolve response). Cheap, one request.
     */
    fun fetchMeta(link: String, coverDir: File): AlbumMeta? {
        val token = extractToken(link) ?: return null
        // CloudKit (new-style) albums: title + optional embedded thumbnail.
        fetchMetaCloudKit(token, coverDir)?.let { ck ->
            if (ck.coverPath != null) return ck
            // No embedded thumbnail — fall back to the album's first photo.
            val uri = try { fetch(link).firstOrNull()?.uri } catch (_: Exception) { null }
            return ck.copy(coverPath = uri?.let { saveCover(it, coverDir, token) })
        }
        // Legacy "Public Website" (#token) albums handle their own cover cheaply.
        return fetchMetaWebstream(token, coverDir)
    }

    private fun coverFile(coverDir: File, token: String): File {
        val fn = token.filter { it.isLetterOrDigit() }.takeLast(32).ifEmpty { "cover" }
        return File(coverDir, "$fn.jpg")
    }

    private fun saveCover(uri: String, coverDir: File, token: String): String? {
        val bytes = downloadBytes(uri) ?: return null
        return try {
            val f = coverFile(coverDir, token); f.parentFile?.mkdirs(); f.writeBytes(bytes); f.absolutePath
        } catch (_: Exception) { null }
    }

    private fun fetchMetaCloudKit(token: String, coverDir: File): AlbumMeta? {
        return try {
            val url = URL(
                "https://$CK_HOST/database/1/$CONTAINER/production/public/records/resolve" +
                    "?remapEnums=true&clientBuildNumber=$BUILD&clientMasteringNumber=$BUILD" +
                    "&sharing_url_key=${enc(token)}"
            )
            val body = JSONObject().put("shortGUIDs", JSONArray().put(JSONObject().put("value", token)))
            val resp = postJson(url, body.toString()) ?: return null
            val result = resp.optJSONArray("results")?.optJSONObject(0) ?: return null
            val fields = result.optJSONObject("share")?.optJSONObject("fields")
            // No CloudKit title → this is a legacy #-link album; let the webstream path handle it.
            val name = fields?.optJSONObject("cloudkit.title")?.optString("value")
                ?.takeIf { it.isNotBlank() } ?: return null

            val nc = nameComponents(result.optJSONObject("ownerIdentity"))
            val gi = nc?.optString("givenName")?.firstOrNull()?.uppercaseChar()?.toString() ?: ""
            val fi = nc?.optString("familyName")?.firstOrNull()?.uppercaseChar()?.toString() ?: ""
            val initials = (gi + fi).ifEmpty { name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "□" }

            var coverPath: String? = null
            val b64 = fields?.optJSONObject("cloudkit.thumbnailImageData")?.optString("value")
            if (!b64.isNullOrEmpty()) {
                try {
                    val bytes = Base64.decode(b64, Base64.DEFAULT)
                    val f = coverFile(coverDir, token); f.parentFile?.mkdirs()
                    f.writeBytes(bytes)
                    coverPath = f.absolutePath
                } catch (_: Exception) {}
            }
            AlbumMeta(token, name, initials, coverPath)
        } catch (e: Exception) { Log.w(TAG, "fetchMetaCloudKit failed", e); null }
    }

    /** Name + first-photo cover for a legacy "Public Website" (#token) album. */
    private fun fetchMetaWebstream(token: String, coverDir: File): AlbumMeta? {
        return try {
            val (host, stream) = fetchWebstream(token) ?: return null
            val name = stream.optString("streamName").ifBlank { "Shared Album" }
            val first = parseWebstreamPhotos(stream).firstOrNull()
            val cover = first?.let {
                resolveWebstreamUrls(host, token, listOf(it.guid))[it.checksum]?.let { u -> saveCover(u, coverDir, token) }
            }
            AlbumMeta(token, name, "", cover)
        } catch (e: Exception) { Log.w(TAG, "fetchMetaWebstream failed", e); null }
    }

    private fun downloadBytes(urlStr: String): ByteArray? = try {
        val conn = URL(urlStr).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 20000
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15")
        if (conn.responseCode in 200..299) conn.inputStream.use { it.readBytes() } else null
    } catch (_: Exception) { null }

    // ---------------- iOS 27 CloudKit Web Services ----------------

    /** Anonymous access context for one resolved public share. */
    private data class SharedCtx(
        val partition: String, val pubToken: String, val zoneID: JSONObject,
        /** The album owner's user record name + first name. iCloud's public access only exposes the
         *  OWNER's name, so a reaction/comment is named only when its author matches [ownerUrn]. */
        val ownerUrn: String?, val ownerName: String?
    )

    /** Resolve a share key -> anonymous token + partition + zone, or null if not public/reachable. */
    private fun resolveShared(key: String): SharedCtx? {
        val resolveUrl = URL(
            "https://$CK_HOST/database/1/$CONTAINER/production/public/records/resolve" +
                "?remapEnums=true&clientBuildNumber=$BUILD&clientMasteringNumber=$BUILD" +
                "&sharing_url_key=${enc(key)}"
        )
        val resolveBody = JSONObject().put("shortGUIDs", JSONArray().put(JSONObject().put("value", key)))
        val resolveResp = postJson(resolveUrl, resolveBody.toString()) ?: return null
        val result = resolveResp.optJSONArray("results")?.optJSONObject(0) ?: return null
        if (result.optBoolean("requireAppleLogin", false)) {
            Log.w(TAG, "album requires Apple login (not public)"); return null
        }
        val access = result.optJSONObject("anonymousPublicAccess") ?: return null
        val token = access.optString("token").ifEmpty { return null }
        val partition = access.optString("databasePartition").ifEmpty { "https://$CK_HOST" }
        val zoneID = result.optJSONObject("zoneID") ?: return null
        val owner = result.optJSONObject("ownerIdentity")
        val ownerUrn = owner?.optString("userRecordName")?.ifEmpty { null }
        val ownerName = nameComponents(owner)?.optString("givenName")?.ifEmpty { null }
        return SharedCtx(partition, token, zoneID, ownerUrn, ownerName)
    }

    /** CloudKit's resolve response sometimes nests the owner's name fields under a "value" object and
     *  sometimes exposes them directly on "nameComponents". Return whichever actually holds the fields,
     *  so the owner name/initials resolve regardless of which shape iCloud sends. */
    private fun nameComponents(ownerIdentity: JSONObject?): JSONObject? {
        val nc = ownerIdentity?.optJSONObject("nameComponents") ?: return null
        return nc.optJSONObject("value") ?: nc
    }

    private fun fetchViaCloudKit(key: String, withActivity: Boolean, strict: Boolean = false): Pair<List<Photo>, List<AlbumComment>> {
        val ctx = resolveShared(key) ?: error("No shared context")

        // Page through the asset records.
        val queryUrl = URL(
            "${ctx.partition}/database/1/$CONTAINER/production/shared/records/query" +
                "?remapEnums=true&clientBuildNumber=$BUILD&clientMasteringNumber=$BUILD" +
                "&sharing_url_key=${enc(key)}&publicAccessAuthToken=${enc(ctx.pubToken)}"
        )
        val masters = ArrayList<JSONObject>()
        val captions = HashMap<String, String>()
        val assetToMaster = HashMap<String, String>()   // CPLAsset recordName -> CPLMaster recordName
        var marker: String? = null
        var guard = 0
        do {
            val body = JSONObject()
                .put("query", JSONObject().put("recordType", "CPLAssetAndMasterByAssetDateWithoutHiddenOrDeleted"))
                .put("zoneID", ctx.zoneID)
                .put("resultsLimit", PAGE)
            if (marker != null) body.put("continuationMarker", marker)
            val resp = postJson(queryUrl, body.toString())
            if (resp == null) {
                if (strict) error("Incomplete album page")
                break
            }
            if (strict) check(resp.has("records") && !resp.has("serverErrorCode"))
            val records = resp.optJSONArray("records") ?: JSONArray()
            for (i in 0 until records.length()) {
                val rec = records.optJSONObject(i) ?: continue
                when (rec.optString("recordType")) {
                    "CPLMaster" -> masters.add(rec)
                    "CPLAsset" -> {
                        val f = rec.optJSONObject("fields") ?: continue
                        val masterName = f.optJSONObject("masterRef")?.optJSONObject("value")?.optString("recordName")
                        if (!masterName.isNullOrEmpty()) {
                            rec.optString("recordName").takeIf { it.isNotEmpty() }?.let { assetToMaster[it] = masterName }
                            val capEnc = f.optJSONObject("captionEnc")?.optString("value")
                            if (!capEnc.isNullOrEmpty())
                                decodeB64(capEnc)?.takeIf { it.isNotBlank() }?.let { captions[masterName] = it }
                        }
                    }
                }
            }
            marker = resp.optString("continuationMarker", "").ifEmpty { null }
            guard++
        } while (marker != null && masters.size < MAX_PHOTOS && guard < 60)

        val photos = masters.mapNotNull { masterToPhoto(it, captions) }
        if (strict && masters.isNotEmpty() && photos.isEmpty()) error("No usable assets")
        if (!withActivity || photos.isEmpty()) return photos to emptyList()

        // Best-effort: one activity pass yields BOTH reactions (attached per photo) and the
        // album's comments — so callers that want both don't paginate changes/zone twice.
        return try {
            val activity = fetchActivity(ctx, key)
            val byAsset = activity.reactionsByAsset
            if (byAsset.isEmpty()) return photos to activity.comments
            val byMaster = HashMap<String, MutableList<Reaction>>()
            for ((asset, rx) in byAsset) {
                val master = assetToMaster[asset] ?: continue
                byMaster.getOrPut(master) { ArrayList() }.addAll(rx)
            }
            val withRx = photos.map { p ->
                val rx = byMaster[p.id.removePrefix("icloud:")]
                if (rx.isNullOrEmpty()) p else p.copy(reactions = rx)
            }
            withRx to activity.comments
        } catch (e: Exception) { Log.w(TAG, "activity failed", e); photos to emptyList() }
    }

    // ---------------- Shared-album activity: reactions (per photo) + comments (album) ----------------

    private data class Activity(val reactionsByAsset: Map<String, List<Reaction>>, val comments: List<AlbumComment>)

    /**
     * Reactions (CPLReact: an emoji + associatedAssetRef) and comments (CPLPost: a caption) live in
     * the shared zone and are only returned by the changes/zone endpoint, not the record query.
     */
    private fun fetchActivity(ctx: SharedCtx, key: String): Activity {
        val url = URL(
            "${ctx.partition}/database/1/$CONTAINER/production/shared/changes/zone" +
                "?clientBuildNumber=$BUILD&clientMasteringNumber=$BUILD" +
                "&sharing_url_key=${enc(key)}&publicAccessAuthToken=${enc(ctx.pubToken)}"
        )
        val reactions = HashMap<String, MutableList<Reaction>>()
        val comments = ArrayList<AlbumComment>()
        var sync: String? = null
        var more: Boolean
        var guard = 0
        // The record's author (created.userRecordName); we can name them only if they're the owner.
        fun authorName(rec: JSONObject): String? {
            val urn = rec.optJSONObject("created")?.optString("userRecordName")?.ifEmpty { null }
            return if (urn != null && urn == ctx.ownerUrn) ctx.ownerName else null
        }
        do {
            more = false
            val zoneReq = JSONObject().put("zoneID", ctx.zoneID).put("reverse", false)
            if (sync != null) zoneReq.put("syncToken", sync)
            val body = JSONObject().put("zones", JSONArray().put(zoneReq))
            val resp = postJson(url, body.toString()) ?: break
            val z = resp.optJSONArray("zones")?.optJSONObject(0) ?: break
            val recs = z.optJSONArray("records") ?: JSONArray()
            for (i in 0 until recs.length()) {
                val rec = recs.optJSONObject(i) ?: continue
                if (rec.optBoolean("deleted", false)) continue
                val f = rec.optJSONObject("fields") ?: continue
                when (rec.optString("recordType")) {
                    "CPLReact" -> {
                        val emoji = decodeEmoji(f.optJSONObject("emojiStringEnc")?.optString("value")) ?: continue
                        val asset = f.optJSONObject("associatedAssetRef")?.optJSONObject("value")?.optString("recordName")
                        if (!asset.isNullOrEmpty()) reactions.getOrPut(asset) { ArrayList() }.add(Reaction(emoji, authorName(rec)))
                    }
                    "CPLPost" -> {
                        val text = f.optJSONObject("caption")?.optString("value")?.takeIf { it.isNotBlank() } ?: continue
                        val t = f.optJSONObject("postTimestamp")?.optLong("value") ?: 0L
                        comments.add(AlbumComment(text, t, authorName(rec)))
                    }
                }
            }
            sync = z.optString("syncToken", "").ifEmpty { null }
            more = z.optBoolean("moreComing", false)
            guard++
        } while (more && sync != null && guard < 12)

        return Activity(reactions, comments.sortedByDescending { it.time })
    }

    /** CPLReact emojiStringEnc is normally the raw emoji; tolerate a base64-wrapped one too. */
    private fun decodeEmoji(raw: String?): String? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (s.length % 4 == 0 && s.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }) {
            decodeB64(s)?.takeIf { it.isNotBlank() }?.let { return it }
        }
        return s
    }

    private fun masterToPhoto(rec: JSONObject, captions: Map<String, String>): Photo? {
        val name = rec.optString("recordName").ifEmpty { return null }
        val f = rec.optJSONObject("fields") ?: return null

        // Videos carry a playable derivative; fall back smallest→largest for the frame's decoder.
        val vidUrl = assetUrl(f, "resVidMedRes")
            ?: assetUrl(f, "resVidSmallRes")
            ?: assetUrl(f, "resOriginalVidComplRes")
        val isVideo = vidUrl != null

        // Still image (also the poster/backdrop for a video). For a photo, prefer the FULL-RES
        // original (crisp on a 1280x800 frame; the onn decodes HEIC/HEIF), falling back to the
        // medium JPEG. Video posters stay on the lighter medium derivative.
        val medUrl = assetUrl(f, "resJPEGMedRes")
        val thumbUrl = assetUrl(f, "resJPEGThumbRes")
        val origType = f.optJSONObject("resOriginalFileType")?.optString("value") ?: ""
        val origIsImage = origType.contains("jpeg", true) || origType.contains("heic", true) ||
            origType.contains("heif", true) || origType.contains("png", true)
        val origStill = if (!isVideo && origIsImage) assetUrl(f, "resOriginalRes") else null
        val still = origStill ?: medUrl ?: thumbUrl
        // An image with no usable still is unusable; a video can still play without a poster.
        val url = still ?: vidUrl ?: return null
        // Lower-res fallback if the full-res original fails to load.
        val fallback = if (origStill != null) (medUrl ?: thumbUrl) else thumbUrl

        // Use the MEDIUM derivative's dimensions, NOT the original's. resOriginalWidth/Height is the RAW
        // sensor size, which for an EXIF-rotated photo carries the un-rotated orientation (landscape
        // numbers for a portrait shot). The decoded pixels are fine, but those wrong metadata dims were
        // flipping the zoom-mask crop and the bento tile aspect. The medium derivative is already
        // EXIF-oriented and is what we display (fallbackUri), so its dims match the pixels.
        val w = f.optJSONObject("resJPEGMedWidth")?.optInt("value")
            ?: f.optJSONObject("resOriginalWidth")?.optInt("value") ?: 0
        val h = f.optJSONObject("resJPEGMedHeight")?.optInt("value")
            ?: f.optJSONObject("resOriginalHeight")?.optInt("value") ?: 0
        val date = f.optJSONObject("originalCreationDate")?.optLong("value")
            ?: f.optJSONObject("importDate")?.optLong("value") ?: 0L

        return Photo(
            id = "icloud:$name",
            uri = url,
            fallbackUri = fallback,
            width = w,
            height = h,
            dateTaken = date,
            caption = captions[name],
            source = "iCloud",
            isVideo = isVideo,
            videoUrl = vidUrl
        )
    }

    /** A CloudKit ASSETID field's downloadURL, with the ${f} placeholder blanked. */
    private fun assetUrl(fields: JSONObject, key: String): String? {
        val dl = fields.optJSONObject(key)?.optJSONObject("value")?.optString("downloadURL") ?: return null
        if (dl.isEmpty()) return null
        return dl.replace("\${f}", "")
    }

    // ---------------- Legacy webstream (old "Public Website" links) ----------------

    private fun fetchViaWebstream(token: String, strict: Boolean = false): List<Photo> {
        val (host, stream) = fetchWebstream(token) ?: error("Stream unavailable")
        if (strict) check(stream.optJSONArray("photos") != null)
        val photos = parseWebstreamPhotos(stream)
        if (photos.isEmpty()) return emptyList()
        val urls = resolveWebstreamUrls(host, token, photos.map { it.guid })
        if (strict) check(photos.all { it.checksum in urls })
        return photos.mapNotNull { p ->
            val u = urls[p.checksum] ?: return@mapNotNull null
            Photo(id = "icloud:${p.guid}", uri = u, width = p.width, height = p.height,
                dateTaken = p.date, caption = p.caption, source = "iCloud")
        }
    }

    private data class RawPhoto(
        val guid: String, val checksum: String,
        val width: Int, val height: Int, val date: Long, val caption: String?
    )

    private fun fetchWebstream(token: String): Pair<String, JSONObject>? {
        var host = WS_START_HOST
        repeat(4) {
            val conn = openPost(URL("https://$host/$token/sharedstreams/webstream"), """{"streamCtag":null}""")
            val code = conn.responseCode
            if (code == 330) {
                val newHost = JSONObject(readBody(conn)).optString("X-Apple-MMe-Host", "")
                conn.disconnect()
                if (newHost.isNotEmpty() && newHost != host) { host = newHost; return@repeat }
            }
            if (code in 200..299) { val b = readBody(conn); conn.disconnect(); return host to JSONObject(b) }
            conn.disconnect()
            if (code != 330) return null
        }
        return null
    }

    private fun parseWebstreamPhotos(stream: JSONObject): List<RawPhoto> {
        val arr = stream.optJSONArray("photos") ?: return emptyList()
        val out = ArrayList<RawPhoto>(arr.length())
        for (i in 0 until arr.length()) {
            val po = arr.optJSONObject(i) ?: continue
            val derivs = po.optJSONObject("derivatives") ?: continue
            var bestChecksum: String? = null; var bw = -1; var bh = 0
            val keys = derivs.keys()
            while (keys.hasNext()) {
                val d = derivs.optJSONObject(keys.next()) ?: continue
                val w = d.optString("width", "0").toIntOrNull() ?: 0
                val cs = d.optString("checksum", "")
                if (cs.isNotEmpty() && w > bw) { bw = w; bh = d.optString("height","0").toIntOrNull() ?: 0; bestChecksum = cs }
            }
            val cs = bestChecksum ?: continue
            out.add(RawPhoto(
                po.optString("photoGuid", cs), cs, bw.coerceAtLeast(0), bh,
                parseIsoDate(po.optString("dateCreated").ifEmpty { po.optString("batchDateCreated") }),
                po.optString("caption").ifEmpty { null }
            ))
        }
        return out
    }

    // Apple's webasseturls expects photo GUIDs and returns URLs keyed by derivative checksum.
    private fun resolveWebstreamUrls(host: String, token: String, photoGuids: List<String>): Map<String, String> {
        val result = HashMap<String, String>()
        // The asset partition can differ from the stream partition, so webasseturls may answer 330
        // just like webstream does. Follow it (and reuse the discovered host for later batches) instead
        // of skipping the batch — otherwise every photo on a redirected host is silently dropped.
        var assetHost = host
        photoGuids.chunked(WS_ASSET_BATCH).forEach { batch ->
            val body = """{"photoGuids":[${batch.joinToString(",") { "\"$it\"" }}]}"""
            var tries = 0
            while (tries < 4) {
                tries++
                val conn = openPost(URL("https://$assetHost/$token/sharedstreams/webasseturls"), body)
                val code = conn.responseCode
                if (code == 330) {
                    val newHost = JSONObject(readBody(conn)).optString("X-Apple-MMe-Host", "")
                    conn.disconnect()
                    if (newHost.isNotEmpty() && newHost != assetHost) { assetHost = newHost; continue }
                    break   // 330 without a usable host — give up on this batch
                }
                if (code in 200..299) {
                    val items = JSONObject(readBody(conn)).optJSONObject("items") ?: JSONObject()
                    val it = items.keys()
                    while (it.hasNext()) {
                        val checksum = it.next()
                        val item = items.optJSONObject(checksum) ?: continue
                        val loc = item.optString("url_location"); val path = item.optString("url_path")
                        if (loc.isNotEmpty() && path.isNotEmpty()) result[checksum] = "https://$loc$path"
                    }
                }
                conn.disconnect()
                break   // success or a non-330 error: done with this batch
            }
        }
        return result
    }

    // ---------------- HTTP helpers ----------------

    private fun postJson(url: URL, json: String): JSONObject? {
        val conn = openPost(url, json)
        return try {
            if (conn.responseCode in 200..299) JSONObject(readBody(conn))
            else { Log.w(TAG, "POST ${url.host} -> ${conn.responseCode}"); null }
        } catch (e: Exception) {
            // A malformed page must not throw out of the pagination loop and discard the pages already
            // collected — return null so the caller stops cleanly and keeps what it has.
            Log.w(TAG, "POST ${url.host} parse failed", e); null
        } finally { conn.disconnect() }
    }

    private fun openPost(url: URL, json: String): HttpURLConnection {
        val conn = url.openConnection() as HttpURLConnection
        try {
            conn.requestMethod = "POST"
            conn.instanceFollowRedirects = false
            conn.connectTimeout = 15000
            conn.readTimeout = 20000
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "text/plain")
            conn.setRequestProperty("Accept", "*/*")
            conn.setRequestProperty("Origin", "https://www.icloud.com")
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15")
            // getOutputStream() triggers connect(); on flaky Wi-Fi it throws. Disconnect before
            // rethrowing so a failed POST doesn't leak a socket/fd — on a 24/7 frame these would
            // otherwise accumulate until all networking stalls.
            conn.outputStream.use { it.write(json.toByteArray()) }
            return conn
        } catch (t: Throwable) {
            conn.disconnect()
            throw t
        }
    }

    private fun readBody(conn: HttpURLConnection): String {
        val stream = if (conn.responseCode in 200..299) conn.inputStream else (conn.errorStream ?: conn.inputStream)
        return stream.bufferedReader().use(BufferedReader::readText)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    private fun decodeB64(s: String): String? = try {
        String(Base64.decode(s, Base64.DEFAULT), Charsets.UTF_8)
    } catch (_: Exception) { null }

    private fun parseIsoDate(s: String?): Long {
        if (s.isNullOrEmpty()) return 0L
        val fmts = listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ssZ", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
        for (p in fmts) {
            try {
                val f = java.text.SimpleDateFormat(p, java.util.Locale.US)
                f.timeZone = java.util.TimeZone.getTimeZone("UTC")
                return f.parse(s)?.time ?: 0L
            } catch (_: Exception) {}
        }
        return 0L
    }
}
