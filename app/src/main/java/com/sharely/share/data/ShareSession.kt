package com.sharely.share.data

import com.sharely.share.server.BrowserPresence
import com.sharely.share.server.TransferProgress

enum class NetworkKind { WIFI, HOTSPOT }

enum class ShareFailure { NO_NETWORK, PORT_UNAVAILABLE, START_FAILED, NETWORK_CHANGED, TIMED_OUT }

internal sealed interface ShareSession {
    data object Idle : ShareSession
    data object Starting : ShareSession
    data object Stopping : ShareSession
    data class Active(
        val url: String,
        val network: NetworkKind,
        val transfers: TransferProgress,
        val browsers: BrowserPresence,
    ) : ShareSession {
        val address: String get() = url.removePrefix("http://")
    }
    data class Failed(val reason: ShareFailure) : ShareSession
}
