package com.sharely.share.server

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserPresenceTest {
    @Test
    fun labelsCommonDeviceAndBrowserCombinationsWithoutKeepingRawUserAgents() {
        val safari = "AppleWebKit/605.1.15 Version/18.0 Safari/605.1.15"
        val chrome = "AppleWebKit/537.36 Chrome/145.0.0.0 Safari/537.36"
        val examples = mapOf(
            "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X) $safari Mobile/15E148" to "iPhone Safari",
            "Mozilla/5.0 (iPad; CPU OS 18_0 like Mac OS X) $safari Mobile/15E148" to "iPad Safari",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15) $safari Mobile/15E148" to "iPad Safari",
            "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15) $safari" to "Mac Safari",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) $chrome" to "Windows Chrome",
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) $chrome Edg/145.0" to "Windows Edge",
            "Mozilla/5.0 (Linux; Android 16; K) $chrome Mobile" to "Android Chrome",
            "Mozilla/5.0 (Linux; Android 16) $chrome SamsungBrowser/29.0" to "Android Samsung Internet",
            "Non-browser sender" to "Local Browser",
        )
        examples.forEach { (agent, label) -> assertEquals(label, browserSessionLabel(agent)) }
        assertEquals("Local Browser", browserSessionLabel(null))
    }

    @Test
    fun validatesTabIdsAndExpiresUnseenTabs() {
        var now = 0L
        val registry = BrowserPresence(nowNanos = { now })
        registry.note("not-a-tab-id", null, 0L)
        assertTrue(registry.recent().isEmpty())

        val edge = "a".repeat(24)
        registry.note(edge, "Chrome/145.0 Edg/145.0", 0L)
        registry.note("b".repeat(24), "FxiOS/120 Safari/605", 0L)
        assertEquals(listOf("Edge", "Firefox"), registry.recent())

        now = TimeUnit.SECONDS.toNanos(10)
        registry.note(edge, "Chrome/145.0 Edg/145.0", 0L)
        now = TimeUnit.SECONDS.toNanos(12)
        assertEquals(listOf("Edge"), registry.recent())
        now = TimeUnit.SECONDS.toNanos(22)
        assertTrue(registry.recent().isEmpty())
    }

    @Test
    fun boundsRecentTabsAndIgnoresPollsFromOldPolicy() {
        var policy = 0L
        val registry = BrowserPresence(revisionSource = { policy })
        repeat(40) { index -> registry.note(index.toString(16).padStart(24, '0'), null, 0L) }
        assertEquals(32, registry.recent().size)
        policy = 1L
        registry.note("a".repeat(24), null, 0L)
        assertTrue(registry.recent().isEmpty())
        registry.note("a".repeat(24), null, 1L)
        assertEquals(listOf("Local Browser"), registry.recent())
    }
}
