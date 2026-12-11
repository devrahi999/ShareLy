package com.sharely.share.data

import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.nearby.NearbyPairing
import com.sharely.share.nearby.NearbyTransferClient
import com.sharely.share.server.BrowserPresence
import com.sharely.share.server.LanAddress
import com.sharely.share.server.LocalIdleTracker
import com.sharely.share.server.PairingGate
import com.sharely.share.server.TransferProgress

enum class NetworkKind { WIFI, HOTSPOT }

enum class ShareFailure { NO_NETWORK, PORT_UNAVAILABLE, START_FAILED, NETWORK_CHANGED, TIMED_OUT }

internal sealed interface ShareSession {
    data object Idle : ShareSession
    data object Starting : ShareSession
    data object Stopping : ShareSession
    data class Active(
        val lan: LanAddress,
        val port: Int,
        val transfers: TransferProgress,
        val browsers: BrowserPresence,
        val browserPairing: PairingGate,
        val nearbyPairing: NearbyPairing,
        val nearbySender: NearbyTransferClient,
        val privateMedia: PrivateMediaStore.Session,
        val idleActivity: LocalIdleTracker,
    ) : ShareSession {
        val url: String get() = lan.url(port)
        val network: NetworkKind get() = lan.kind
        val address: String get() = url.removePrefix("http://")
    }
    data class Failed(val reason: ShareFailure) : ShareSession
}
