package com.adam.photoframe

import android.util.Log
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Data sources for the Widgets dashboard — all free, no API key:
 *   Stock  → Yahoo Finance chart endpoint
 *   News   → Google News RSS
 *   MLB    → MLB StatsAPI (live/next game + team list)
 * Each fetcher is blocking; call from a background dispatcher. Failures return null (the card then
 * shows a gentle placeholder) rather than throwing.
 */
object WidgetData {
    private const val TAG = "WidgetData"

    private fun get(urlStr: String, accept: String = "application/json"): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000; readTimeout = 15000
                setRequestProperty("User-Agent", "Mozilla/5.0 (PhotoFrame)")
                setRequestProperty("Accept", accept)
            }
            if (conn.responseCode !in 200..299) { try { conn.errorStream?.close() } catch (_: Exception) {}; return null }
            conn.inputStream.bufferedReader().use { it.readText() }
        } catch (e: Exception) { Log.w(TAG, "GET failed: $urlStr", e); null }
        finally { try { conn?.disconnect() } catch (_: Exception) {} }
    }

    // ---------------- Stocks (Yahoo Finance) ----------------

    data class Stock(
        val symbol: String, val name: String, val price: Double, val change: Double,
        val changePct: Double, val spark: List<Float>, val asOfEpochSec: Long
    ) { val up get() = change >= 0 }

    fun stock(symbol: String): Stock? {
        val sym = symbol.trim().uppercase().ifBlank { return null }
        val body = get("https://query1.finance.yahoo.com/v8/finance/chart/" +
            URLEncoder.encode(sym, "UTF-8") + "?range=1d&interval=5m") ?: return null
        return try {
            val res = JSONObject(body).optJSONObject("chart")?.optJSONArray("result")?.optJSONObject(0) ?: return null
            val meta = res.optJSONObject("meta") ?: return null
            val price = meta.optDouble("regularMarketPrice", Double.NaN)
            val prev = meta.optDouble("chartPreviousClose", meta.optDouble("previousClose", Double.NaN))
            if (price.isNaN() || prev.isNaN()) return null
            val name = meta.optString("shortName").ifBlank { meta.optString("longName").ifBlank { sym } }
            val closes = res.optJSONObject("indicators")?.optJSONArray("quote")?.optJSONObject(0)?.optJSONArray("close")
            val spark = ArrayList<Float>()
            if (closes != null) for (i in 0 until closes.length()) { val v = closes.optDouble(i, Double.NaN); if (!v.isNaN()) spark.add(v.toFloat()) }
            val change = price - prev
            Stock(sym, name, price, change, if (prev != 0.0) change / prev * 100 else 0.0, spark, meta.optLong("regularMarketTime", 0L))
        } catch (e: Exception) { Log.w(TAG, "stock parse", e); null }
    }

    // ---------------- News (Google News RSS) ----------------

    data class Headline(val title: String, val source: String, val image: String? = null, val link: String = "")

    // The News widget needs a real article image, which Google News RSS doesn't expose (its links are
    // redirects whose og:image is Google's own logo). A mainstream feed that embeds <media:content>
    // gives a reliable, high-res photo per story. Easily swappable.
    private const val NEWS_FEED = "https://rss.nytimes.com/services/xml/rss/nyt/HomePage.xml"
    private const val NEWS_SOURCE = "The New York Times"

    /** News topics the user can pick; each maps to a per-section feed on several outlets. */
    val NEWS_TOPICS = listOf("HomePage", "World", "Business", "Technology", "Science", "Sports", "Arts")
    private fun feedFor(topic: String) =
        "https://rss.nytimes.com/services/xml/rss/nyt/${topic.ifBlank { "HomePage" }}.xml"

    data class NewsSource(val name: String, val url: String)

    /** Image-bearing RSS feeds per topic, across a mix of outlets. A source that returns nothing
     *  (blocked, empty, no image) is simply skipped, so the card still fills from the others. */
    private fun sourcesFor(topic: String): List<NewsSource> {
        val t = topic.ifBlank { "HomePage" }
        val nyt = NewsSource("The New York Times", "https://rss.nytimes.com/services/xml/rss/nyt/$t.xml")
        val bbcPath = when (t) {
            "World" -> "news/world"; "Business" -> "news/business"; "Technology" -> "news/technology"
            "Science" -> "news/science_and_environment"; "Sports" -> "sport"; "Arts" -> "news/entertainment_and_arts"
            else -> "news"
        }
        val bbc = NewsSource("BBC News", "https://feeds.bbci.co.uk/$bbcPath/rss.xml")
        val gPath = when (t) {
            "World" -> "world"; "Business" -> "business"; "Technology" -> "technology"
            "Science" -> "science"; "Sports" -> "sport"; "Arts" -> "culture"; else -> "international"
        }
        val guardian = NewsSource("The Guardian", "https://www.theguardian.com/$gPath/rss")
        return listOf(nyt, bbc, guardian)
    }

    /** BBC's RSS images are tiny thumbnails (e.g. .../standard/240/...); bump the width token so the
     *  full-card background is sharp. No-op for other hosts. */
    private fun upscale(url: String): String =
        if (url.contains("ichef.bbci.co.uk")) url.replace(Regex("/(\\d{2,4})/"), "/1024/") else url

    /** Top image-bearing stories for a topic, blended across sources and interleaved so the card
     *  fades between outlets. Each story is guaranteed to have an image. */
    fun topHeadlines(topic: String, perSource: Int = 3, max: Int = 9): List<Headline> {
        val bySource = LinkedHashMap<String, MutableList<Headline>>()
        val seen = HashSet<String>()
        for (src in sourcesFor(topic)) {
            val xml = get(src.url, "application/rss+xml, application/xml, text/xml") ?: continue
            val bucket = bySource.getOrPut(src.name) { ArrayList() }
            try {
                for (m in Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
                    val block = m.groupValues[1]
                    val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL)
                        .find(block)?.groupValues?.get(1)?.let { unescape(it).trim() } ?: continue
                    if (title.isBlank()) continue
                    val img = largestMedia(block)?.let { upscale(it) } ?: continue   // need a photo for the card
                    if (!seen.add(title.lowercase())) continue
                    bucket.add(Headline(title, src.name, img, ""))
                    if (bucket.size >= perSource) break
                }
            } catch (e: Exception) { Log.w(TAG, "topHeadlines ${src.name}", e) }
        }
        // Round-robin across sources so consecutive cards come from different outlets.
        val out = ArrayList<Headline>()
        val iters = bySource.values.map { it.iterator() }
        var added = true
        while (added && out.size < max) {
            added = false
            for (it in iters) if (it.hasNext() && out.size < max) { out.add(it.next()); added = true }
        }
        return out
    }

    /** The single top story with a high-res lead image, for the News widget background. */
    fun topHeadline(topic: String = ""): Headline? {
        val xml = get(feedFor(topic), "application/rss+xml, application/xml, text/xml") ?: return news(topic).firstOrNull()
        return try {
            val items = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
            for (m in items) {
                val block = m.groupValues[1]
                val title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(block)?.groupValues?.get(1)?.let { unescape(it).trim() } ?: continue
                if (title.isBlank()) continue
                val img = largestMedia(block)
                return Headline(title, NEWS_SOURCE, img, "")
            }
            news(topic).firstOrNull()
        } catch (e: Exception) { Log.w(TAG, "topHeadline", e); news(topic).firstOrNull() }
    }

    /** Pick the highest-resolution <media:content>/<media:thumbnail>/<enclosure> image URL in an item. */
    private fun largestMedia(block: String): String? {
        var best: String? = null; var bestW = -1
        val tag = Regex("<(?:media:content|media:thumbnail|enclosure)[^>]*>", RegexOption.IGNORE_CASE)
        for (t in tag.findAll(block)) {
            val s = t.value
            val url = Regex("url=\"([^\"]+)\"").find(s)?.groupValues?.get(1)?.let { unescape(it) } ?: continue
            if (!url.startsWith("http")) continue
            if (!Regex("\\.(jpg|jpeg|png)", RegexOption.IGNORE_CASE).containsMatchIn(url) &&
                !url.contains("image", true)) continue
            val w = Regex("(?:width|w)=[\"']?(\\d+)", RegexOption.IGNORE_CASE).find(s)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            if (w > bestW) { bestW = w; best = url }
        }
        return best
    }

    fun news(topic: String = "", max: Int = 4): List<Headline> {
        val url = if (topic.isBlank())
            "https://news.google.com/rss?hl=en-US&gl=US&ceid=US:en"
        else "https://news.google.com/rss/search?q=" + URLEncoder.encode(topic, "UTF-8") + "&hl=en-US&gl=US&ceid=US:en"
        val xml = get(url, "application/rss+xml, application/xml, text/xml") ?: return emptyList()
        return try {
            val out = ArrayList<Headline>()
            // Each <item> has <title>…</title> often as "Headline - Source"; capture both.
            val items = Regex("<item>(.*?)</item>", RegexOption.DOT_MATCHES_ALL).findAll(xml)
            for (m in items) {
                val block = m.groupValues[1]
                var title = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(block)?.groupValues?.get(1) ?: continue
                title = unescape(title).trim()
                var source = Regex("<source[^>]*>(.*?)</source>", RegexOption.DOT_MATCHES_ALL).find(block)?.groupValues?.get(1)?.let { unescape(it).trim() } ?: ""
                val link = Regex("<link>(.*?)</link>", RegexOption.DOT_MATCHES_ALL).find(block)?.groupValues?.get(1)?.let { unescape(it).trim() } ?: ""
                // Google often appends " - Source" to the title; split it off for a clean headline.
                if (source.isNotBlank() && title.endsWith(" - $source")) title = title.removeSuffix(" - $source").trim()
                else if (source.isBlank()) { val idx = title.lastIndexOf(" - "); if (idx > 0) { source = title.substring(idx + 3).trim(); title = title.substring(0, idx).trim() } }
                if (title.isNotBlank()) out.add(Headline(title, source, null, link))
                if (out.size >= max) break
            }
            out
        } catch (e: Exception) { Log.w(TAG, "news parse", e); emptyList() }
    }

    private fun unescape(s: String) = s
        .replace("<![CDATA[", "").replace("]]>", "")
        .replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        .replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'")
        .replace(Regex("<[^>]+>"), "")

    // ---------------- MLB (StatsAPI) ----------------

    data class MlbTeam(val id: Int, val name: String, val abbrev: String)

    fun mlbTeams(): List<MlbTeam> {
        val body = get("https://statsapi.mlb.com/api/v1/teams?sportId=1&activeStatus=Y") ?: return emptyList()
        return try {
            val arr = JSONObject(body).optJSONArray("teams") ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                MlbTeam(o.optInt("id"), o.optString("teamName").ifBlank { o.optString("name") }, o.optString("abbreviation"))
            }.filter { it.id > 0 }.sortedBy { it.name }
        } catch (e: Exception) { Log.w(TAG, "teams parse", e); emptyList() }
    }

    /** A game to show for a followed team: LIVE (with last play), the NEXT scheduled, or the LAST final. */
    data class MlbGame(
        val state: String,          // "LIVE" | "UPCOMING" | "FINAL" | "NONE"
        val homeAbbrev: String, val awayAbbrev: String,
        val homeName: String, val awayName: String,
        val homeScore: Int, val awayScore: Int,
        val statusLine: String,     // "6th • Top" | "Final" | "Mon, Apr 6"
        val timeLine: String,       // upcoming only: "7:05 PM" (local)
        val lastPlay: String,       // live only
        val homeLogo: String, val awayLogo: String,
        val homeIsFollowed: Boolean,
        // Live-game detail (all live only)
        val inningOrdinal: String = "",   // "6th"
        val isTop: Boolean = true,        // top (▲) vs bottom (▼) of the inning
        val balls: Int = 0, val strikes: Int = 0, val outs: Int = 0,
        val onFirst: Boolean = false, val onSecond: Boolean = false, val onThird: Boolean = false
    )

    private data class LiveDetail(
        val lastPlay: String, val inningOrdinal: String, val isTop: Boolean,
        val balls: Int, val strikes: Int, val outs: Int,
        val onFirst: Boolean, val onSecond: Boolean, val onThird: Boolean
    )

    /** MLB official "cap on dark" logo (white/dark-optimized, detail preserved) by team id. SVG. */
    fun mlbCapLogo(teamId: Int): String =
        if (teamId <= 0) "" else "https://www.mlbstatic.com/team-logos/team-cap-on-dark/$teamId.svg"

    fun mlbGame(teamId: Int): MlbGame? {
        // Window: a few days back (to catch a just-finished / live game) through next season's opener.
        val dayFmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.DAY_OF_YEAR, -3); val start = dayFmt.format(cal.time)
        cal.add(java.util.Calendar.DAY_OF_YEAR, 333); val end = dayFmt.format(cal.time)
        val body = get("https://statsapi.mlb.com/api/v1/schedule?sportId=1&teamId=$teamId&startDate=$start&endDate=$end&hydrate=linescore,team") ?: return null
        return try {
            val dates = JSONObject(body).optJSONArray("dates") ?: return MlbGame("NONE","","","","",0,0,"No games scheduled","","","","",true)
            val games = ArrayList<JSONObject>()
            for (i in 0 until dates.length()) {
                val g = dates.optJSONObject(i)?.optJSONArray("games") ?: continue
                for (j in 0 until g.length()) g.optJSONObject(j)?.let { games.add(it) }
            }
            if (games.isEmpty()) return MlbGame("NONE","","","","",0,0,"No games scheduled","","","","",true)
            // Prefer a live game; else the next scheduled (earliest in the future); else the last final.
            val live = games.firstOrNull { it.optJSONObject("status")?.optString("abstractGameState") == "Live" }
            val upcoming = games.firstOrNull { it.optJSONObject("status")?.optString("abstractGameState") == "Preview" }
            val finals = games.filter { it.optJSONObject("status")?.optString("abstractGameState") == "Final" }
            val g = live ?: upcoming ?: finals.lastOrNull() ?: games.first()
            parseGame(g, teamId)
        } catch (e: Exception) { Log.w(TAG, "game parse", e); null }
    }

    private fun parseGame(g: JSONObject, teamId: Int): MlbGame {
        val teams = g.optJSONObject("teams")
        val home = teams?.optJSONObject("home"); val away = teams?.optJSONObject("away")
        val homeT = home?.optJSONObject("team"); val awayT = away?.optJSONObject("team")
        val abstractState = g.optJSONObject("status")?.optString("abstractGameState") ?: ""
        val state = when (abstractState) { "Live" -> "LIVE"; "Final" -> "FINAL"; "Preview" -> "UPCOMING"; else -> "UPCOMING" }
        val ls = g.optJSONObject("linescore")
        val gameDate = g.optString("gameDate")
        val statusLine = when (state) {
            "LIVE" -> {
                val inning = ls?.optInt("currentInning", 0) ?: 0
                val half = ls?.optString("inningState", "") ?: ""
                if (inning > 0) "${ordinal(inning)} \u2022 $half" else (g.optJSONObject("status")?.optString("detailedState") ?: "Live")
            }
            "FINAL" -> "Final"
            else -> dateLine(gameDate)          // e.g. "Mon, Apr 6"
        }
        val timeLine = if (state == "UPCOMING") timeLineOf(gameDate) else ""   // e.g. "7:05 PM" (local)
        val live = if (state == "LIVE") liveDetail(g.optLong("gamePk", 0L)) else null
        val homeAb = homeT?.optString("abbreviation") ?: ""
        val awayAb = awayT?.optString("abbreviation") ?: ""
        return MlbGame(
            state,
            homeAb, awayAb,
            homeT?.optString("teamName") ?: homeT?.optString("name") ?: "", awayT?.optString("teamName") ?: awayT?.optString("name") ?: "",
            home?.optInt("score", 0) ?: 0, away?.optInt("score", 0) ?: 0,
            statusLine, timeLine, live?.lastPlay ?: "",
            mlbCapLogo(homeT?.optInt("id") ?: 0), mlbCapLogo(awayT?.optInt("id") ?: 0),
            homeT?.optInt("id") == teamId,
            live?.inningOrdinal ?: "", live?.isTop ?: true,
            live?.balls ?: 0, live?.strikes ?: 0, live?.outs ?: 0,
            live?.onFirst ?: false, live?.onSecond ?: false, live?.onThird ?: false
        )
    }

    /** One live-feed fetch → last play plus the current count, outs, bases and inning half. */
    private fun liveDetail(gamePk: Long): LiveDetail? {
        if (gamePk <= 0) return null
        val body = get("https://statsapi.mlb.com/api/v1.1/game/$gamePk/feed/live") ?: return null
        return try {
            val liveData = JSONObject(body).optJSONObject("liveData")
            val lastPlay = liveData?.optJSONObject("plays")?.optJSONObject("currentPlay")
                ?.optJSONObject("result")?.optString("description") ?: ""
            val ls = liveData?.optJSONObject("linescore")
            val off = ls?.optJSONObject("offense")
            LiveDetail(
                lastPlay,
                ls?.optString("currentInningOrdinal", "") ?: "",
                ls?.optBoolean("isTopInning", true) ?: true,
                ls?.optInt("balls", 0) ?: 0, ls?.optInt("strikes", 0) ?: 0, ls?.optInt("outs", 0) ?: 0,
                off?.has("first") == true, off?.has("second") == true, off?.has("third") == true
            )
        } catch (_: Exception) { null }
    }

    private fun parseIso(iso: String): java.util.Date? = try {
        val parse = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
        parse.timeZone = java.util.TimeZone.getTimeZone("UTC")   // StatsAPI gameDate is UTC
        parse.parse(iso)
    } catch (_: Exception) { null }

    /** Full local date, e.g. "Mon, Apr 6". Formatter uses the device's local zone (no tz set). */
    private fun dateLine(iso: String): String {
        val d = parseIso(iso) ?: return "Upcoming"
        return java.text.SimpleDateFormat("EEE, MMM d", java.util.Locale.US).format(d)
    }

    /** Local start time, e.g. "7:05 PM". */
    private fun timeLineOf(iso: String): String {
        val d = parseIso(iso) ?: return ""
        return java.text.SimpleDateFormat("h:mm a", java.util.Locale.US).format(d)
    }

    private fun ordinal(n: Int): String {
        val s = when { n % 100 in 11..13 -> "th"; n % 10 == 1 -> "st"; n % 10 == 2 -> "nd"; n % 10 == 3 -> "rd"; else -> "th" }
        return "$n$s"
    }

    // ---------------- Weather detail (for the widget's H/L + condition) ----------------

    data class WeatherDetail(val tempF: Int, val code: Int, val hiF: Int, val loF: Int, val condition: String, val isDay: Boolean)

    fun weatherDetail(lat: Double, lon: Double): WeatherDetail? {
        if (lat.isNaN() || lon.isNaN()) return null
        val body = get("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
            "&current=temperature_2m,weather_code,is_day&daily=temperature_2m_max,temperature_2m_min" +
            "&temperature_unit=fahrenheit&timezone=auto") ?: return null
        return try {
            val j = JSONObject(body)
            val cur = j.optJSONObject("current") ?: return null
            val daily = j.optJSONObject("daily")
            val code = cur.optInt("weather_code", -1)
            WeatherDetail(
                Math.round(cur.optDouble("temperature_2m", Double.NaN)).toInt(),
                code,
                Math.round(daily?.optJSONArray("temperature_2m_max")?.optDouble(0, Double.NaN) ?: Double.NaN).toInt(),
                Math.round(daily?.optJSONArray("temperature_2m_min")?.optDouble(0, Double.NaN) ?: Double.NaN).toInt(),
                conditionText(code),
                cur.optInt("is_day", 1) == 1
            )
        } catch (e: Exception) { Log.w(TAG, "weather detail", e); null }
    }

    fun conditionText(code: Int): String = when (code) {
        0 -> "Clear"; 1 -> "Mostly Clear"; 2 -> "Partly Cloudy"; 3 -> "Cloudy"
        45, 48 -> "Fog"; in 51..57 -> "Drizzle"; in 61..67 -> "Rain"
        in 71..77 -> "Snow"; in 80..82 -> "Showers"; in 85..86 -> "Snow Showers"
        in 95..99 -> "Thunderstorms"; else -> "\u2014"
    }

    // ---------------- City → timezone (world clock) ----------------

    data class CityTz(val label: String, val timeZoneId: String)

    fun cityTimeZone(city: String): CityTz? {
        val q = city.trim().ifBlank { return null }
        val body = get("https://geocoding-api.open-meteo.com/v1/search?count=1&language=en&format=json&name=" +
            URLEncoder.encode(q, "UTF-8")) ?: return null
        return try {
            val r = JSONObject(body).optJSONArray("results")?.optJSONObject(0) ?: return null
            val tz = r.optString("timezone").ifBlank { return null }
            val label = listOfNotNull(r.optString("name").ifBlank { null }, r.optString("country_code").ifBlank { null })
                .joinToString(", ").ifBlank { q }
            CityTz(label, tz)
        } catch (e: Exception) { Log.w(TAG, "citytz", e); null }
    }
}
