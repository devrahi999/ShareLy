package com.sharely.share.nearby

import java.net.Inet4Address
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class NearbyPeer(
    val deviceId: String,
    val deviceName: String,
    val address: Inet4Address,
    val port: Int,
    val pinRequired: Boolean,
) {
    fun sameEndpoint(other: NearbyPeer) = deviceId == other.deviceId && address == other.address && port == other.port
}

/** Updated on the main thread for one Local session, independently of the current tab or picker. */
internal class NearbyTargets {
    private val _peers = MutableStateFlow<List<NearbyPeer>>(emptyList())
    val peers = _peers.asStateFlow()
    private val _selectedNearbyTarget = MutableStateFlow<NearbyPeer?>(null)
    val selectedNearbyTarget = _selectedNearbyTarget.asStateFlow()

    fun updatePeers(peers: List<NearbyPeer>) {
        _peers.value = peers.toList()
        _selectedNearbyTarget.value = _selectedNearbyTarget.value?.let(::currentPeer)
    }

    fun currentPeer(expected: NearbyPeer): NearbyPeer? = _peers.value.firstOrNull(expected::sameEndpoint)

    fun select(expected: NearbyPeer): Boolean {
        val peer = currentPeer(expected) ?: return false
        _selectedNearbyTarget.value = peer
        return true
    }

    fun clear() { _selectedNearbyTarget.value = null }

    /** A stale direct-send button must never start a different transfer or fall back to publishing. */
    fun sendSelected(expected: NearbyPeer, start: (NearbyPeer) -> Boolean): Boolean {
        val selected = _selectedNearbyTarget.value?.takeIf(expected::sameEndpoint) ?: return false
        val peer = currentPeer(selected) ?: return false
        if (!start(peer)) return false
        _selectedNearbyTarget.compareAndSet(selected, null)
        return true
    }
}
