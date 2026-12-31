package com.adam.photoframe

import android.content.Context
import androidx.preference.PreferenceManager

/** All user settings, stored in default SharedPreferences. */
class Prefs(context: Context) {
    private val sp = PreferenceManager.getDefaultSharedPreferences(context.applicationContext)

    var libraryColumns: Int
        get() = sp.getInt("library_columns", 5).coerceIn(3, 5)
        set(value) { sp.edit().putInt("library_columns", value.coerceIn(3, 5)).apply() }

    var cardSync: Long
        get() = sp.getLong("card_sync", 0L)
        set(value) { sp.edit().putLong("card_sync", value).apply() }

    val sourceVersion: Long get() = sp.getLong("source_revision", 0L)

    private fun setSources(key: String, values: List<String>) {
        val text = values.joinToString("\n")
        if (text == sp.getString(key, null)) return
        sp.edit().putString(key, text).putLong("source_revision", sourceVersion + 1)
            .remove("card_sync").remove(KEY_W_LASTFRAME).apply()
    }

    /** Newline-separated public iCloud shared-album links. */
    var icloudAlbums: List<String>
        get() = sp.getString(KEY_ICLOUD, DEFAULT_ICLOUD)!!
            .split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = setSources(KEY_ICLOUD, v)

    /** Local folders to scan for images. */
    var localFolders: List<String>
        get() = sp.getString(KEY_LOCAL, DEFAULT_LOCAL)!!
            .split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        set(v) = setSources(KEY_LOCAL, v)

    /** Seconds each photo is shown. */
    var slideSeconds: Int
        get() = sp.getInt(KEY_SLIDE_SECS, 8)
        set(v) = sp.edit().putInt(KEY_SLIDE_SECS, v).apply()

    /** Play videos in the slideshow. Off = the frame shows photos only (videos still appear in Library). */
    var playVideos: Boolean
        get() = sp.getBoolean(KEY_PLAY_VIDEOS, true)
        set(v) = sp.edit().putBoolean(KEY_PLAY_VIDEOS, v).apply()

    var airPlayReceiving: Boolean
        get() = sp.getBoolean("airplay_receiving", true)
        set(v) = sp.edit().putBoolean("airplay_receiving", v).apply()

    var airPlayName: String
        get() = sp.getString("airplay_name", DEFAULT_AIRPLAY_NAME) ?: DEFAULT_AIRPLAY_NAME
        set(v) = sp.edit().putString("airplay_name", receiverName(v)).apply()

    var clock24Hour: Boolean
        get() = sp.getBoolean(KEY_CLOCK_24_HOUR, false)
        set(v) = sp.edit().putBoolean(KEY_CLOCK_24_HOUR, v).apply()

    var showClock: Boolean
        get() = sp.getBoolean(KEY_CLOCK, true)
        set(v) = sp.edit().putBoolean(KEY_CLOCK, v).apply()

    var showWeather: Boolean
        get() = sp.getBoolean(KEY_WEATHER, true)
        set(v) = sp.edit().putBoolean(KEY_WEATHER, v).apply()

    /** Show shared-album reactions & comments, animated over the photo/video (duration permitting). */
    var showActivity: Boolean
        get() = sp.getBoolean(KEY_ACTIVITY, true)
        set(v) = sp.edit().putBoolean(KEY_ACTIVITY, v).apply()

    /** Blurred fill behind letterboxed (portrait) photos. */
    var blurredFill: Boolean
        get() = sp.getBoolean(KEY_BLUR_FILL, true)
        set(v) = sp.edit().putBoolean(KEY_BLUR_FILL, v).apply()

    /** Shuffle order vs chronological. */
    var shuffle: Boolean
        get() = sp.getBoolean(KEY_SHUFFLE, true)
        set(v) = sp.edit().putBoolean(KEY_SHUFFLE, v).apply()

    /** Light mode for the Settings / Library chrome (slideshow stays photo-first). */
    var lightMode: Boolean
        get() = sp.getBoolean(KEY_LIGHT, false)
        set(v) = sp.edit().putBoolean(KEY_LIGHT, v).apply()

    /** Whether we've already sent the user to grant all-files access (ask once, not every launch). */
    var askedStorageAccess: Boolean
        get() = sp.getBoolean(KEY_ASKED_STORAGE, false)
        set(v) = sp.edit().putBoolean(KEY_ASKED_STORAGE, v).apply()

    /** Epoch millis of the last GitHub update check (throttle to once/day). */
    var lastUpdateCheck: Long
        get() = sp.getLong(KEY_UPDATE_CHECK, 0L)
        set(v) = sp.edit().putLong(KEY_UPDATE_CHECK, v).apply()

    /** Auto-install updates during the overnight window (silent where root is available). */
    var lastInstallAttempt: Long
        get() = sp.getLong("last_install_attempt", 0L)
        set(value) = sp.edit().putLong("last_install_attempt", value).apply()

    var autoUpdate: Boolean
        get() = sp.getBoolean(KEY_AUTO_UPDATE, true)
        set(v) = sp.edit().putBoolean(KEY_AUTO_UPDATE, v).apply()

    /** Overnight auto-update window, 24h hours. Default 2:00–6:00. */
    var updateWindowStart: Int
        get() = sp.getInt(KEY_UPD_START, 2)
        set(v) = sp.edit().putInt(KEY_UPD_START, v).apply()

    var updateWindowEnd: Int
        get() = sp.getInt(KEY_UPD_END, 6)
        set(v) = sp.edit().putInt(KEY_UPD_END, v).apply()

    /** Version string of a detected-but-not-yet-installed update; drives the red badge. "" = none. */
    var pendingUpdateVersion: String
        get() = sp.getString(KEY_PENDING_UPD, "")!!
        set(v) = sp.edit().putString(KEY_PENDING_UPD, v).apply()

    /** Bias the Ken Burns pan/zoom toward detected faces (on-device, offline). */
    var faceKenBurns: Boolean
        get() = sp.getBoolean(KEY_FACE_KB, true)
        set(v) = sp.edit().putBoolean(KEY_FACE_KB, v).apply()

    /** Show a banner when new photos arrive in a shared album. */
    var newPhotoBanner: Boolean
        get() = sp.getBoolean(KEY_NEW_BANNER, true)
        set(v) = sp.edit().putBoolean(KEY_NEW_BANNER, v).apply()

    /** Photo ids already seen by the frame — used to detect newly-added photos. */
    var knownPhotoIds: Set<String>
        get() = sp.getStringSet(KEY_KNOWN, emptySet())!!.toSet()
        set(v) = sp.edit().putStringSet(KEY_KNOWN, v).apply()

    var weatherLat: Double
        get() = java.lang.Double.longBitsToDouble(sp.getLong(KEY_LAT, 0L)).let { if (it == 0.0) Double.NaN else it }
        set(v) = sp.edit().putLong(KEY_LAT, java.lang.Double.doubleToRawLongBits(v)).apply()

    var weatherLon: Double
        get() = java.lang.Double.longBitsToDouble(sp.getLong(KEY_LON, 0L)).let { if (it == 0.0) Double.NaN else it }
        set(v) = sp.edit().putLong(KEY_LON, java.lang.Double.doubleToRawLongBits(v)).apply()

    /** Master switch for night dimming. */
    var nightDimEnabled: Boolean
        get() = sp.getBoolean(KEY_NIGHT_DIM_ON, true)
        set(v) = sp.edit().putBoolean(KEY_NIGHT_DIM_ON, v).apply()

    /** Night dim: dim the screen between these hours (24h). -1 disables. */
    var nightStartHour: Int
        get() = sp.getInt(KEY_NIGHT_START, 22)
        set(v) = sp.edit().putInt(KEY_NIGHT_START, v).apply()

    var nightEndHour: Int
        get() = sp.getInt(KEY_NIGHT_END, 7)
        set(v) = sp.edit().putInt(KEY_NIGHT_END, v).apply()

    /** Minute component of the night-dim window (the hour fields above hold the hour). */
    var nightStartMinute: Int
        get() = sp.getInt(KEY_NIGHT_START_MIN, 0)
        set(v) = sp.edit().putInt(KEY_NIGHT_START_MIN, v).apply()

    var nightEndMinute: Int
        get() = sp.getInt(KEY_NIGHT_END_MIN, 0)
        set(v) = sp.edit().putInt(KEY_NIGHT_END_MIN, v).apply()

    /** The frame's time zone (an IANA id like "America/New_York"); "" = follow the device. The frame's
     *  clock and the night-dim window are evaluated in this zone, so a wrong/un-set OS time zone (common
     *  on these cheap frames) can be corrected in-app without root — the night window then fires at the
     *  real local time instead of the device's. */
    var frameTimeZoneId: String
        get() = sp.getString(KEY_TZ, "") ?: ""
        set(v) = sp.edit().putString(KEY_TZ, v).apply()

    /** The effective zone: the in-app override if set, otherwise the device default. */
    val timeZone: java.util.TimeZone
        get() = frameTimeZoneId.takeIf { it.isNotEmpty() }
            ?.let { java.util.TimeZone.getTimeZone(it) } ?: java.util.TimeZone.getDefault()

    var useFahrenheit: Boolean
        get() = sp.getBoolean(KEY_FAHRENHEIT, true)
        set(v) = sp.edit().putBoolean(KEY_FAHRENHEIT, v).apply()

    /** Weather location as typed (ZIP or city); geocoded to lat/lon on save. */
    var weatherPlace: String
        get() = sp.getString(KEY_PLACE, "")!!
        set(v) = sp.edit().putString(KEY_PLACE, v).apply()

    /** Clock position on screen: 0 top-center,1 top-left,2 top-right,3 center,4 bottom-left,5 bottom-right. */
    var clockPosition: Int
        get() = sp.getInt(KEY_CLOCK_POS, 0)
        set(v) = sp.edit().putInt(KEY_CLOCK_POS, v).apply()

    /** Hide the clock/date until the screen is tapped. */
    var clockHideUntilTap: Boolean
        get() = sp.getBoolean(KEY_HIDE_CLOCK, false)
        set(v) = sp.edit().putBoolean(KEY_HIDE_CLOCK, v).apply()

    /** Transition style: 0 Ken Burns+fade,1 Crossfade,2 Dissolve,3 Slide,4 None. */
    var transition: Int
        get() = sp.getInt(KEY_TRANSITION, 0)
        set(v) = sp.edit().putInt(KEY_TRANSITION, v).apply()

    /** Screen brightness for the frame, 0..1 (applied as the window brightness). Default full. */
    var brightness: Float
        get() = sp.getFloat(KEY_BRIGHTNESS, 1f)
        set(v) = sp.edit().putFloat(KEY_BRIGHTNESS, v).apply()

    /** Cached album gallery info (token -> name/initials/cover), as JSON. */
    fun cachedAlbumMeta(): List<AlbumMeta> {
        val raw = sp.getString(KEY_ALBUM_META, "") ?: ""
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                AlbumMeta(o.optString("t"), o.optString("n"), o.optString("i"),
                    o.optString("c").ifBlank { null })
            }
        } catch (_: Exception) { emptyList() }
    }

    fun cacheAlbumMeta(list: List<AlbumMeta>) {
        val arr = org.json.JSONArray()
        list.forEach { m ->
            arr.put(org.json.JSONObject()
                .put("t", m.token).put("n", m.name).put("i", m.initials).put("c", m.coverPath ?: ""))
        }
        sp.edit().putString(KEY_ALBUM_META, arr.toString()).apply()
    }

    /** Photo ids the user has hidden from the slideshow rotation. */
    var hiddenPhotos: Set<String>
        get() = sp.getStringSet(KEY_HIDDEN, emptySet())!!.toSet()
        set(v) = sp.edit().putStringSet(KEY_HIDDEN, v).apply()

    /** Wipe every stored preference so the app returns to its first-run defaults. */
    fun clearAll() = sp.edit().clear().putLong("source_revision", sourceVersion + 1).apply()

    fun isHidden(id: String) = hiddenPhotos.contains(id)

    fun setHidden(id: String, hidden: Boolean) {
        val cur = hiddenPhotos.toMutableSet()
        if (hidden) cur.add(id) else cur.remove(id)
        hiddenPhotos = cur
    }

    // ---------------- Widgets dashboard ----------------
    var widgetStock: String
        get() = sp.getString(KEY_W_STOCK, "AAPL")!!
        set(v) = sp.edit().putString(KEY_W_STOCK, v).apply()
    /** Weather widget location (US ZIP or city). Blank → reuse the frame's weather location. */
    var widgetZip: String
        get() = sp.getString(KEY_W_ZIP, "")!!
        set(v) = sp.edit().putString(KEY_W_ZIP, v).apply()
    var widgetNfl: Boolean
        get() = sp.getBoolean("widget_nfl", false)
        set(v) = sp.edit().putBoolean("widget_nfl", v).apply()
    internal val widgetTeams get() = if (widgetNfl) SportsTeams.nfl else SportsTeams.mlb
    internal var followedTeam: SportsTeam
        get() {
            val id = if (widgetNfl) sp.getInt("widget_nfl_team", 12) else sp.getInt(KEY_W_TEAM, 147)
            return widgetTeams.firstOrNull { it.id == id } ?: widgetTeams.first()
        }
        set(team) {
            if (widgetNfl) sp.edit().putInt("widget_nfl_team", team.id).apply()
            else sp.edit().putInt(KEY_W_TEAM, team.id).putString(KEY_W_TEAMNAME, team.name).apply()
        }
    var widgetCity: String
        get() = sp.getString(KEY_W_CITY, "London")!!
        set(v) = sp.edit().putString(KEY_W_CITY, v).apply()
    var widgetCityTz: String
        get() = sp.getString(KEY_W_CITYTZ, "Europe/London")!!
        set(v) = sp.edit().putString(KEY_W_CITYTZ, v).apply()
    var widgetCityLabel: String
        get() = sp.getString(KEY_W_CITYLABEL, "London")!!
        set(v) = sp.edit().putString(KEY_W_CITYLABEL, v).apply()
    /** Id of the last NON-VIDEO photo the slideshow displayed — used as the Widgets screen background. */
    var lastFrameId: String
        get() = sp.getString(KEY_W_LASTFRAME, "")!!
        set(v) = sp.edit().putString(KEY_W_LASTFRAME, v).apply()
    /** MLB widget: true = home team on the left (default); false = your followed team always on the left. */
    var widgetHomeLeft: Boolean
        get() = sp.getBoolean(KEY_W_HOMELEFT, true)
        set(v) = sp.edit().putBoolean(KEY_W_HOMELEFT, v).apply()
    /** Calendar widget: start each week on Monday instead of Sunday. */
    var weekStartMonday: Boolean
        get() = sp.getBoolean(KEY_W_WEEKMON, false)
        set(v) = sp.edit().putBoolean(KEY_W_WEEKMON, v).apply()
    /** News widget: NYT RSS section (HomePage, World, Business, Technology, Sports, …). */
    var widgetNewsTopic: String
        get() = sp.getString(KEY_W_NEWSTOPIC, "HomePage")!!
        set(v) = sp.edit().putString(KEY_W_NEWSTOPIC, v).apply()
    /** News widget: auto-refresh interval in minutes (how often the story list is re-fetched). */
    var widgetNewsIntervalMin: Int
        get() = sp.getInt(KEY_W_NEWSINT, 30)
        set(v) = sp.edit().putInt(KEY_W_NEWSINT, v).apply()
    /** News widget: how often the card fades to the next story, in seconds. */
    var widgetNewsRotateSec: Int
        get() = sp.getInt(KEY_W_NEWSROT, 12)
        set(v) = sp.edit().putInt(KEY_W_NEWSROT, v).apply()
    /** Bumped when the thumbnail format/orientation handling changes, to force a one-time cache reset
     *  so stale (e.g. wrong-oriented) local thumbnails are regenerated. */
    var thumbCacheVersion: Int
        get() = sp.getInt(KEY_THUMB_CACHE_VER, 0)
        set(v) = sp.edit().putInt(KEY_THUMB_CACHE_VER, v).apply()

    companion object {
        const val DEFAULT_AIRPLAY_NAME = "Cloudy Photos"
        internal fun receiverName(input: String): String {
            val names = com.phairplay.airplay.MdnsServiceName
            return names.sanitize(input, DEFAULT_AIRPLAY_NAME)
                .take(names.MAX_LENGTH - names.AIRPLAY_SUFFIX.length).trimEnd()
        }

        private const val KEY_ICLOUD = "icloud_albums"
        private const val KEY_LOCAL = "local_folders"
        private const val KEY_SLIDE_SECS = "slide_seconds"
        private const val KEY_PLAY_VIDEOS = "play_videos"
        private const val KEY_CLOCK_24_HOUR = "clock_24_hour"
        private const val KEY_CLOCK = "show_clock"
        private const val KEY_WEATHER = "show_weather"
        private const val KEY_ACTIVITY = "show_activity"
        private const val KEY_BLUR_FILL = "blurred_fill"
        private const val KEY_SHUFFLE = "shuffle"
        private const val KEY_LIGHT = "light_mode"
        private const val KEY_ASKED_STORAGE = "asked_storage"
        private const val KEY_UPDATE_CHECK = "last_update_check"
        private const val KEY_AUTO_UPDATE = "auto_update"
        private const val KEY_UPD_START = "update_window_start"
        private const val KEY_UPD_END = "update_window_end"
        private const val KEY_PENDING_UPD = "pending_update_version"
        private const val KEY_FACE_KB = "face_ken_burns"
        private const val KEY_NEW_BANNER = "new_photo_banner"
        private const val KEY_KNOWN = "known_photos"
        private const val KEY_LAT = "weather_lat"
        private const val KEY_LON = "weather_lon"
        private const val KEY_NIGHT_DIM_ON = "night_dim_on"
        private const val KEY_NIGHT_START = "night_start"
        private const val KEY_NIGHT_END = "night_end"
        private const val KEY_NIGHT_START_MIN = "night_start_min"
        private const val KEY_NIGHT_END_MIN = "night_end_min"
        private const val KEY_TZ = "frame_timezone"
        private const val KEY_FAHRENHEIT = "use_fahrenheit"
        private const val KEY_PLACE = "weather_place"
        private const val KEY_CLOCK_POS = "clock_position"
        private const val KEY_HIDE_CLOCK = "clock_hide_until_tap"
        private const val KEY_TRANSITION = "transition_style"
        private const val KEY_BRIGHTNESS = "screen_brightness"
        private const val KEY_ALBUM_META = "album_meta_cache"
        private const val KEY_HIDDEN = "hidden_photos"
        private const val KEY_W_STOCK = "widget_stock"
        private const val KEY_W_ZIP = "widget_zip"
        private const val KEY_W_TEAM = "widget_team_id"
        private const val KEY_W_TEAMNAME = "widget_team_name"
        private const val KEY_W_CITY = "widget_city"
        private const val KEY_W_CITYTZ = "widget_city_tz"
        private const val KEY_W_CITYLABEL = "widget_city_label"
        private const val KEY_W_LASTFRAME = "widget_last_frame_id"
        private const val KEY_W_HOMELEFT = "widget_home_left"
        private const val KEY_W_WEEKMON = "widget_week_monday"
        private const val KEY_W_NEWSTOPIC = "widget_news_topic"
        private const val KEY_W_NEWSINT = "widget_news_interval_min"
        private const val KEY_W_NEWSROT = "widget_news_rotate_sec"
        private const val KEY_THUMB_CACHE_VER = "thumb_cache_version"
        /** Current thumbnail-cache generation; bump to force a one-time regeneration. */
        const val THUMB_CACHE_VERSION = 2

        // Default local folder: drop photos here over Wi-Fi/ADB/SD card.
        private const val DEFAULT_LOCAL = "/sdcard/PhotoFrame"
        private const val DEFAULT_ICLOUD = ""
    }
}
