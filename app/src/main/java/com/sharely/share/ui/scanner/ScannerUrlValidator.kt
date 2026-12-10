package com.sharely.share.ui.scanner

import com.sharely.share.data.SettingsManager
import com.sharely.share.server.NetworkUtils
import java.net.InetAddress

internal object ScannerUrlValidator {
    private val dashboardUrl = Regex("""http://((?:[0-9]{1,3}\.){3}[0-9]{1,3}):([0-9]{1,5})/?""")

    /** Accept only the root HTTP URL shape emitted by ShareLy, with no hostname lookup. */
    fun parseLocalShareUrl(raw: String): String? {
        val (host, portText) = dashboardUrl.matchEntire(raw.trim())?.destructured ?: return null
        val port = portText.toInt()
        if (!SettingsManager.validPort(port)) return null
        val octets = host.split('.').map { part ->
            val value = part.toInt()
            if (value !in 0..255 || value.toString() != part) return null
            value.toByte()
        }
        if (!NetworkUtils.isPrivateIpv4(InetAddress.getByAddress(octets.toByteArray()))) return null
        return "http://$host:$port"
    }
}
