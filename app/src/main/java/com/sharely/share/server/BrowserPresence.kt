package com.sharely.share.server

import java.util.Locale
import java.util.concurrent.TimeUnit

/** A coarse label, not a verified identity. Never display or persist the raw header. */
internal fun browserSessionLabel(userAgent: String?): String {
    val agent = userAgent.orEmpty().take(1024).lowercase(Locale.ROOT)
    val device = when {
        "ipad" in agent || ("macintosh" in agent && "mobile/" in agent) -> "iPad"
        "iphone" in agent || "ipod" in agent -> "iPhone"
        "windows phone" in agent -> "Windows Phone"
        "android" in agent -> "Android"
        "windows" in agent -> "Windows"
        "macintosh" in agent || "mac os x" in agent -> "Mac"
        "cros" in agent -> "ChromeOS"
        "linux" in agent -> "Linux"
        else -> null
    }
    val browser = when {
        "edg/" in agent || "edga/" in agent || "edgios/" in agent || "edge/" in agent -> "Edge"
        "samsungbrowser/" in agent -> "Samsung Internet"
        "opr/" in agent || "opios/" in agent || "opera/" in agent -> "Opera"
        "firefox/" in agent || "fxios/" in agent -> "Firefox"
        "chrome/" in agent || "crios/" in agent || "chromium/" in agent -> "Chrome"
        "version/" in agent && "safari/" in agent -> "Safari"
        else -> null
    }
    return if (browser == null) device?.let { "$it Browser" } ?: "Local Browser"
        else device?.let { "$it $browser" } ?: browser
}

/** Estimates presence from authorized workspace polls. No addresses or auth tokens are retained. */
internal class BrowserPresence(
    private val revisionSource: () -> Long = { 0L },
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private data class Seen(val label: String, val at: Long)

    private val tabs = LinkedHashMap<String, Seen>()
    private var revision: Long? = null

    fun currentRevision(): Long = revisionSource()

    @Synchronized
    fun note(tabId: String?, userAgent: String?, authorizedRevision: Long) {
        if (tabId?.length != 24 || tabId.any { it !in '0'..'9' && it !in 'a'..'f' }) return
        val now = nowNanos()
        refresh(now)
        if (authorizedRevision != revision) return
        tabs.remove(tabId) // Appending moves a refreshed tab past the oldest one.
        if (tabs.size >= MAX_TABS) tabs.remove(tabs.keys.first())
        tabs[tabId] = Seen(browserSessionLabel(userAgent), now)
    }

    @Synchronized
    fun recent(): List<String> {
        refresh(nowNanos())
        return tabs.values.map(Seen::label)
    }

    private fun refresh(now: Long) {
        val current = currentRevision()
        if (revision != current) {
            revision = current
            tabs.clear()
        }
        val iterator = tabs.values.iterator()
        while (iterator.hasNext() && now - iterator.next().at >= RECENT_FOR) iterator.remove()
    }

    companion object {
        const val TAB_HEADER = "X-SmartShare-Tab"
        private const val MAX_TABS = 32
        private val RECENT_FOR = TimeUnit.SECONDS.toNanos(12)
    }
}
