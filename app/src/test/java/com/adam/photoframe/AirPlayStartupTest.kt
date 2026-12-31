package com.adam.photoframe

import com.adam.photoframe.AirPlay2Caster.Result
import com.adam.photoframe.airplay.LiveHls
import com.phairplay.airplay.MdnsServiceName
import org.junit.Assert.*
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

class AirPlayStartupTest {
    @Test fun pinCompletionResumesWithTheOriginalImage() {
        val jpeg = byteArrayOf(1, 2, 3)
        var complete: (() -> Unit)? = null
        var attempts = 0
        val results = mutableListOf<Result>()
        startWithPairing(jpeg, { image, done ->
            assertSame(jpeg, image)
            done(if (++attempts == 1) Result.NEEDS_PAIRING else Result.OK)
        }, { complete = it }, { results.add(it) })
        assertTrue(results.isEmpty())
        complete!!()
        assertEquals(2, attempts)
        assertEquals(listOf(Result.OK), results)
    }

    @Test fun failedVerificationDoesNotLoopOrSilentlyDiscardErrors() {
        var prompts = 0
        var result: Result? = null
        startWithPairing(byteArrayOf(1), { _, done -> done(Result.NEEDS_PAIRING) },
            { prompts++; it() }, { result = it })
        assertEquals(1, prompts)
        assertEquals(Result.NEEDS_PAIRING, result)
        startWithPairing(byteArrayOf(1), { _, done -> done(Result.UNREACHABLE) },
            { fail("Unexpected PIN") }, { result = it })
        assertEquals(Result.UNREACHABLE, result)
    }

    @Test fun noPhotoDoesNotTriggerPairingOrBlameTheReceiver() {
        startWithPairing(null, { _, _ -> fail() }, { fail() }, { assertEquals(Result.NO_IMAGE, it) })
    }

    @Test fun receiverNameIsLocalAndFitsDiscovery() {
        assertEquals("Cloudy Photos", Prefs.receiverName("  "))
        assertEquals("Den Frame", Prefs.receiverName(" Den Frame\n"))
        assertEquals("Den Frame (AirPlay)", MdnsServiceName.airPlayInstanceName(Prefs.receiverName("Den Frame")))
        assertEquals(63, MdnsServiceName.airPlayInstanceName(Prefs.receiverName("x".repeat(100))).length)
    }

    @Test(timeout = 5000) fun onlyActualVideoTransferConfirmsPlaybackRequest() {
        val hls = LiveHls()
        try {
            val port = hls.start(0)
            hls.addSegment(0, byteArrayOf(1, 2, 3), 0.5)
            val url = "http://127.0.0.1:$port"
            assertTrue(URL("$url/live.m3u8?v=0").readText().contains("seg0.ts"))
            val head = URL("$url/seg0.ts").openConnection() as HttpURLConnection
            head.requestMethod = "HEAD"
            assertEquals(200, head.responseCode)
            head.disconnect()
            assertFalse(hls.servedVideo)
            assertArrayEquals(byteArrayOf(1, 2, 3), URL("$url/seg0.ts").readBytes())
            assertTrue(hls.servedVideo)
        } finally { hls.stop() }
    }
}
