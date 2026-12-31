package com.adam.photoframe

/** Cache only long-range schedules. Live scores always use the current scoreboard. */
internal class ScheduleCache(private val clock: () -> Long = System::currentTimeMillis) {
    private data class Entry(val time: Long, val game: WidgetData.SportsGame)
    private val entries = java.util.concurrent.ConcurrentHashMap<Int, Entry>()

    fun get(team: Int, fetch: () -> WidgetData.SportsGame?): WidgetData.SportsGame? {
        val now = clock()
        entries[team]?.let { if (now - it.time in 0 until 30 * 60_000L) return it.game }
        val result = fetch() ?: return null
        if (result.state != "LIVE") entries[team] = Entry(now, result)
        return result
    }
}

/** Last successful score survives leaving Widgets. Never show another team's stale data. */
internal object SportsCache {
    data class Snapshot(val game: WidgetData.SportsGame, val time: Long)
    private val saved = java.util.concurrent.ConcurrentHashMap<Pair<Boolean, Int>, Snapshot>()

    fun remember(nfl: Boolean, team: Int, game: WidgetData.SportsGame) {
        saved[nfl to team] = Snapshot(game, System.currentTimeMillis())
    }

    fun last(nfl: Boolean, team: Int) = saved[nfl to team]
}
