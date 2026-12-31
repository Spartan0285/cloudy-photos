package com.adam.photoframe

import org.json.JSONObject

/** ESPN's weekly scoreboard carries the live situation. The schedule also covers bye weeks. */
internal object Nfl {
    private const val BASE = "https://site.api.espn.com/apis/site/v2/sports/football/nfl"

    private val schedules = ScheduleCache()

    fun game(teamId: Int): WidgetData.SportsGame? {
        val week = WidgetData.get("$BASE/scoreboard")?.let { parse(it, teamId) } ?: return null
        if (week.state != "NONE") return week
        return schedules.get(teamId) {
            WidgetData.get("$BASE/teams/$teamId/schedule")?.let { parse(it, teamId) }
        }
    }

    internal fun parse(body: String, teamId: Int): WidgetData.SportsGame? = runCatching {
        val events = JSONObject(body).getJSONArray("events")
        val games = (0 until events.length()).mapNotNull { i ->
            val event = events.optJSONObject(i) ?: return@mapNotNull null
            val game = event.optJSONArray("competitions")?.optJSONObject(0) ?: return@mapNotNull null
            val sides = game.optJSONArray("competitors") ?: return@mapNotNull null
            fun side(key: String) = (0 until sides.length()).mapNotNull { sides.optJSONObject(it) }
                .firstOrNull { it.optString("homeAway") == key }
            val home = side("home") ?: return@mapNotNull null
            val away = side("away") ?: return@mapNotNull null
            fun team(side: JSONObject) = SportsTeams.nfl.firstOrNull { it.id == side.optInt("id") }
            val h = team(home) ?: return@mapNotNull null
            val a = team(away) ?: return@mapNotNull null
            if (h.id != teamId && a.id != teamId) return@mapNotNull null
            val status = game.optJSONObject("status") ?: event.optJSONObject("status") ?: return@mapNotNull null
            val type = status.optJSONObject("type") ?: return@mapNotNull null
            if (type.optString("name") in setOf("STATUS_POSTPONED", "STATUS_CANCELED", "STATUS_CANCELLED"))
                return@mapNotNull null
            val state = when (type.optString("state")) {
                "in" -> "LIVE"
                "post" -> if (type.optBoolean("completed")) "FINAL" else return@mapNotNull null
                "pre" -> if (type.optString("name") == "STATUS_SCHEDULED") "UPCOMING" else return@mapNotNull null
                else -> return@mapNotNull null
            }
            val date = event.optString("date")
            val period = status.optInt("period")
            val quarter = when (period) {
                1 -> "1st"
                2 -> "2nd"
                3 -> "3rd"
                4 -> "4th"
                5 -> "OT"
                else -> if (period > 5) "${period - 4}OT" else "Live"
            }
            val line = when (state) {
                "UPCOMING" -> WidgetData.dateLine(date)
                "FINAL" -> type.optString("shortDetail").ifBlank { "Final" }
                else -> when (type.optString("name")) {
                    "STATUS_HALFTIME" -> "Halftime"
                    "STATUS_END_PERIOD" -> "End $quarter"
                    else -> "$quarter ${status.optString("displayClock")}".trim()
                }
            }
            val situation = game.optJSONObject("situation")
            val down = situation?.optString("shortDownDistanceText").orEmpty()
            val field = situation?.optString("possessionText").orEmpty()
            val detail = listOf(down, field).filter { it.isNotBlank() }.joinToString(" · ")
            val possession = SportsTeams.nfl.find { it.id == situation?.optInt("possession") }
            fun score(side: JSONObject) = side.optJSONObject("score")?.optInt("value") ?: side.optInt("score")
            date to WidgetData.SportsGame(
                state, h.abbreviation, a.abbreviation, h.name, a.name, score(home), score(away),
                line, if (state == "UPCOMING") WidgetData.timeLineOf(date) else "",
                situation?.optJSONObject("lastPlay")?.optString("text").orEmpty(),
                h.nflLogo, a.nflLogo, h.id == teamId,
                downAndDistance = if (down.isBlank()) situation?.optString("downDistanceText").orEmpty().ifBlank { detail } else detail,
                possession = possession?.abbreviation.orEmpty()
            )
        }.sortedBy { it.first }.map { it.second }
        games.firstOrNull { it.state == "LIVE" } ?: games.firstOrNull { it.state == "UPCOMING" }
            ?: games.lastOrNull() ?: WidgetData.SportsGame("NONE", "", "", "", "", 0, 0,
                "No games scheduled", "", "", "", "", true)
    }.getOrNull()
}
