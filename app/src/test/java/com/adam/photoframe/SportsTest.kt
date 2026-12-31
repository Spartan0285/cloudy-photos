package com.adam.photoframe

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SportsTest {
    @Test fun rostersAreComplete() {
        assertEquals(32, SportsTeams.nfl.map { it.id }.distinct().size)
        assertEquals(30, SportsTeams.mlb.map { it.id }.distinct().size)
        assertEquals("Yankees", SportsTeams.mlb.single { it.id == 147 }.name)
    }

    private fun event(state: String, period: Int = 4, type: String = "STATUS_SCHEDULED") = """
        {"date":"2026-12-25T20:00Z","competitions":[{
          "competitors":[{"id":"12","homeAway":"away","score":"17"},
                         {"id":"27","homeAway":"home","score":{"value":21}}],
          "status":{"displayClock":"1:42","period":$period,
            "type":{"state":"$state","completed":${state == "post"},"name":"$type"}},
          "situation":{"shortDownDistanceText":"3rd & 2","possessionText":"TB 6","possession":"12",
                       "lastPlay":{"text":"Eight-yard run."}}
        }]}
    """.trimIndent()

    private fun game(vararg events: String) = Nfl.parse("""{"events":[${events.joinToString()}]}""", 12)!!

    @Test fun liveWinsAndKeepsPossessionIndependentOfHomeOrder() {
        val g = game(event("pre"), event("in"), event("post"))
        assertEquals("LIVE", g.state)
        assertEquals("4th 1:42", g.statusLine)
        assertEquals("3rd & 2 · TB 6", g.downAndDistance)
        assertEquals("Eight-yard run.", g.lastPlay)
        assertEquals("KC", g.possession)
        assertFalse(g.homeIsFollowed)
        assertEquals(21, g.homeScore)
        assertEquals(17, g.awayScore)
        assertTrue(g.awayLogo.endsWith("/kc.png"))
    }

    @Test fun breaksAndSchedule() {
        assertEquals("NONE", game(event("pre", 0, "STATUS_POSTPONED")).state)
        assertEquals("NONE", game(event("post", 0, "STATUS_CANCELED")).state)
        assertEquals("Halftime", game(event("in", 2, "STATUS_HALFTIME")).statusLine)
        assertEquals("OT 1:42", game(event("in", 5)).statusLine)
        assertEquals("FINAL", game(event("post")).state)
        val upcoming = game(event("post"), event("pre"))
        assertEquals("UPCOMING", upcoming.state)
        assertTrue(upcoming.timeLine.isNotBlank())
        assertEquals("NONE", game().state)
        assertNull(Nfl.parse("invalid", 12))
    }

    @Test fun coldWifiScanWaitsForResultsAndStopsOncePopulated() = runBlocking {
        var reads = 0
        val network = WifiController.Net("Test", -52, true)
        val result = WifiController.awaitResults { if (++reads == 1) emptyList() else listOf(network) }
        assertEquals(listOf(network), result)
        assertEquals(2, reads)
    }
}
