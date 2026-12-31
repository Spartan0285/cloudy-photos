package com.adam.photoframe

import com.adam.photoframe.airplay.LiveHls
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.util.Locale

class ReliabilityTest {
    private val a = Photo("a", "local-a")
    private val b = Photo("b", "local-b")
    private val shared = Photo("shared", "shared")
    private val initial = SourcePlaylist(mapOf("one" to listOf(a, shared), "two" to listOf(shared, b)))

    @Test fun majorVersionUpgrade() {
        assertTrue(UpdateChecker.isNewer("2.0", "1.088"))
        assertFalse(UpdateChecker.isNewer("1.088", "2.0"))
        assertFalse(UpdateChecker.isNewer("2.0", "2.0"))
    }

    @Test fun bothPublicLinkFormatsKeepCase() {
        val code = "aBcD0456"
        assertEquals(code, ICloudSharedAlbum.extractToken("https://photos.icloud.com/shared/album/$code"))
        assertEquals(code, ICloudSharedAlbum.extractToken("https://www.icloud.com/sharedalbum/#$code"))
    }

    @Test fun offlineCacheTracksContentInsteadOfTemporaryUrl() {
        val item = Photo("icloud:example", "https://example.com/image", assetRevision = "r1")
        assertEquals(item, PhotoJson.decode(PhotoJson.encode(listOf(item))).single())
        assertEquals(OfflinePhotos.fileName(item), OfflinePhotos.fileName(item.copy(uri = "renewed")))
        assertFalse(OfflinePhotos.fileName(item) == OfflinePhotos.fileName(item.copy(assetRevision = "r2")))
        assertTrue(OfflinePhotos.fileName(item.copy(isVideo = true)).endsWith(".mp4"))
        assertEquals(OfflinePhotos.name(a.id), OfflinePhotos.fileName(a))
    }

    @Test fun chicagoClockFormatsMidnightNoonAndAfternoon() {
        val chicago = java.util.TimeZone.getTimeZone("America/Chicago")
        val twelve = frameClockFormat(false).apply { timeZone = chicago }
        val twentyFour = frameClockFormat(true).apply { timeZone = chicago }
        val utc = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC"))
        for ((hour, expected) in listOf(6 to "12:03", 7 to "1:03", 18 to "12:03", 20 to "2:03")) {
            utc.set(2026, java.util.Calendar.DECEMBER, 31, hour, 3, 0)
            assertEquals(expected, twelve.format(utc.time))
        }
        assertEquals("14:03", twentyFour.format(utc.time))
    }

    @Test fun sharedAlbumsOwnTheFrameEvenOffline() {
        val sources = PhotoRepository.Sources(1, 0, listOf("folder"), listOf("testAlbum"))
        val disk = SourcePlaylist(mapOf("local:folder" to listOf(a), "album:testAlbum" to listOf(b)))
        val restart = SourcePlaylist.decode(disk.encode())
        val frame = restart.select(sources.selectedKeys(false), mapOf("album:testAlbum" to null))
        assertEquals(listOf(b), frame.visible(emptySet()))
        assertTrue(frame.visible(setOf(b.id)).isEmpty())
        assertEquals(listOf(a, b), restart.select(sources.selectedKeys(true)).visible(emptySet()))
        assertFalse(sources.allowDefaults(false))
        val invalid = sources.copy(links = listOf("invalid/link"))
        assertTrue(invalid.selectedKeys(false).isEmpty())
        assertFalse(invalid.allowDefaults(false))
        val removed = sources.copy(links = emptyList())
        assertEquals(listOf(a), restart.select(removed.selectedKeys(false)).visible(emptySet()))
        assertFalse(removed.allowDefaults(false))
        assertTrue(removed.copy(folders = listOf("/sdcard/PhotoFrame")).allowDefaults(false))
        assertFalse(removed.allowDefaults(true))
    }

    @Test fun offlineRemovalSurvivesRestartAndKeepsSharedItems() {
        val restart = SourcePlaylist.decode(initial.encode()).select(listOf("two"))
        assertEquals(listOf(shared, b), restart.visible(emptySet()))
        val removed = SourcePlaylist.decode(restart.select(emptyList()).encode())
        assertTrue(removed.visible(emptySet()).isEmpty())
    }

    @Test fun outageIsDifferentFromEmptyAndHidden() {
        val result = initial.select(listOf("one", "two"), mapOf("one" to null, "two" to emptyList()))
        assertEquals(listOf(a, shared), result.visible(emptySet()))
        assertTrue(result.visible(setOf(a.id, shared.id)).isEmpty())
        assertEquals(listOf(shared), result.visible(setOf(a.id)))
    }

    @Test fun simultaneousRefreshesShareWorkAndRevisionChangesDoNotWait() = runBlocking {
        val refresh = SharedRefresh<Int, Int>(this)
        val gate = CompletableDeferred<Unit>()
        var calls = 0
        val waiting = List(10) { async(start = CoroutineStart.UNDISPATCHED) {
            refresh.run(1) { calls++; gate.await(); 1 }
        } }
        waiting.first().cancel()
        assertEquals(2, refresh.run(2) { 2 })
        gate.complete(Unit)
        assertEquals(List(9) { 1 }, waiting.drop(1).awaitAll())
        assertEquals(1, calls)
    }

    @Test fun pendingCheckSurvivesFailureAndBacksOff() {
        assertEquals("1.085", UpdateManager.pendingAfterCheck("1.085", null))
        assertEquals("", UpdateManager.pendingAfterCheck("1.085", UpdateChecker.ReleaseCheck(null)))
        assertFalse(UpdateManager.retryDue(1_800_001, 1))
        assertTrue(UpdateManager.retryDue(21_600_001, 1))
        assertTrue(UpdateManager.inWindow(1, 22, 3))
        assertFalse(UpdateManager.inWindow(3, 22, 3))
        assertTrue(UpdateChecker.isNewer("1.085", "1.084"))
    }

    @Test fun onlyVerifiedStagedBytesAreReusable() {
        val file = File.createTempFile("staged", ".test")
        try {
            val update = UpdateChecker.Update("2", "", "", 3,
                "sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
            file.writeText("abc")
            assertTrue(UpdateChecker.verified(file, update))
            file.writeText("def")
            assertFalse(UpdateChecker.verified(file, update))
            file.writeText("a")
            assertFalse(UpdateChecker.verified(file, update))
        } finally { file.delete() }
    }

    @Test(timeout = 3000) fun commandTimeoutAndFailureAreBounded() {
        assertNull(BoundedProcess.output(listOf("sleep", "10"), 100))
        assertNull(BoundedProcess.output(listOf("false"), 1000))
        assertEquals("ok", BoundedProcess.output(listOf("printf", "ok"), 1000))
    }

    @Test fun cancellingColdScanStopsReads() = runBlocking {
        var calls = 0
        val worker = launch(start = CoroutineStart.UNDISPATCHED) {
            WifiController.awaitResults { calls++; emptyList() }
        }
        worker.cancelAndJoin()
        assertEquals(1, calls)
    }

    @Test fun hlsDurationsAreIndependentOfDeviceLocale() {
        val old = Locale.getDefault()
        try {
            val hls = LiveHls()
            hls.addSegment(0, byteArrayOf(), 0.5)
            val playlists = listOf(Locale.US, Locale.FRANCE, Locale.GERMANY).map {
                Locale.setDefault(it)
                hls.playlist()
            }
            assertEquals(1, playlists.distinct().size)
            assertTrue(playlists.first().contains("#EXTINF:0.500,"))
        } finally { Locale.setDefault(old) }
    }

    @Test fun scheduleCacheExpiresAndLiveGamesAreNeverReused() {
        val game = WidgetData.SportsGame("UPCOMING", "", "", "", "", 0, 0, "", "", "", "", "", false)
        var now = 0L
        val cache = ScheduleCache { now }
        assertEquals(game, cache.get(2) { game })
        assertEquals(game, cache.get(2) { error("unexpected fetch") })
        now += 1_800_000L
        val live = game.copy(state = "LIVE")
        assertEquals(live, cache.get(2) { live })
        assertNull(cache.get(2) { null })
        SportsCache.remember(true, 2, live)
        assertEquals(live, SportsCache.last(true, 2)?.game)
        assertNull(SportsCache.last(false, 2))
    }

    @Test fun incompleteRostersCannotReplaceOfflineTeams() {
        assertNull(SportsTeams.parse("""{"teams":[]}""", false))
        assertNull(SportsTeams.parse("bad response", true))
    }

    @Test fun stoppingCastTwiceClosesActiveAndLateClients() {
        repeat(20) {
            val clients = com.adam.photoframe.airplay.SessionClients()
            val first = java.net.Socket()
            val late = java.net.Socket()
            assertTrue(clients.add(first))
            clients.close()
            clients.close()
            assertTrue(first.isClosed)
            assertFalse(clients.add(late))
            assertTrue(late.isClosed)
        }
    }

    @Test fun missingSituationStillDisplaysQuarterAndScores() {
        val body = """{"events":[{"competitions":[{"competitors":[
            {"id":"12","homeAway":"home","score":7},{"id":"27","homeAway":"away","score":3}],
            "status":{"period":2,"displayClock":"4:59","type":{"state":"in"}}}]}]}"""
        val result = Nfl.parse(body, 12)!!
        assertEquals("2nd 4:59", result.statusLine)
        assertEquals(7, result.homeScore)
        assertTrue(result.possession.isEmpty() && result.downAndDistance.isEmpty())
    }

    @Test fun completeFeedRefreshesLabelsByPermanentId() {
        val teams = SportsTeams.mlb.joinToString { t ->
            """{"id":${t.id},"teamName":"Team ${t.id}","abbreviation":"${t.abbreviation}"}"""
        }
        val result = SportsTeams.parse("""{"teams":[$teams]}""", false)!!
        assertEquals("Team 147", result.single { it.id == 147 }.name)
    }
}
