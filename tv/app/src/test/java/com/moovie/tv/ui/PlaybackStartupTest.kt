package com.moovie.tv.ui

import com.moovie.tv.ui.PlaybackStartup.Timeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackStartupTest {
    @Test fun playlistDeadlineDoesNotResetOnPartialBytes() {
        val startup = PlaybackStartup(0, 40_000).apply { requiresPlaylist = true }
        startup.bytesReceived(14_000)
        assertNull(startup.timeout(14_999))
        assertEquals(Timeout.OPENING, startup.timeout(15_000))
    }

    @Test fun bytesExtendTheIdleDeadlineUpToTheHardLimit() {
        val startup = PlaybackStartup(0, 40_000).apply { requiresPlaylist = true }
        startup.playlistLoaded(14_000)
        assertNull(startup.timeout(23_999))
        assertEquals(Timeout.STALLED, startup.timeout(24_000))
        for (time in 23_000L..39_000L step 2_000) {
            startup.bytesReceived(time)
            assertNull(startup.timeout(time))
        }
        assertNull(startup.timeout(39_999))
        assertEquals(Timeout.TOTAL, startup.timeout(40_000))
    }

    @Test fun progressiveStartsItsIdleDeadlineOnFirstBytes() {
        val startup = PlaybackStartup(0, 40_000)
        startup.bytesReceived(14_000)
        assertNull(startup.timeout(15_000))
        assertEquals(Timeout.STALLED, startup.timeout(24_000))
    }

    @Test fun retryCannotExtendOriginalDeadline() {
        val retry = PlaybackStartup(34_000, 40_000)
        assertNull(retry.timeout(39_999))
        assertEquals(Timeout.TOTAL, retry.timeout(40_000))
    }

    @Test fun distinguishesHlsFromVideoAndAmbiguousResponses() {
        assertEquals(true, detectHls("application/octet-stream", "\uFEFF#EXTM3U\r\n#EXTINF:6,"))
        assertEquals(true, detectHls("Application/Vnd.Apple.Mpegurl; charset=utf-8", ""))
        assertEquals(false, detectHls("video/mp4", "ftyp"))
        assertNull(detectHls("text/html", "<html>login</html>"))
        assertNull(detectHls(null, "#EXTM3U something else"))
    }
}
