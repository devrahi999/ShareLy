package com.sharely.share.nearby

import android.content.Context
import android.net.Network
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.MainThread
import com.sharely.share.server.LanAddress
import java.net.Inet4Address
import java.util.UUID
import kotlinx.coroutines.flow.StateFlow

/** Discovery follows the Local session; only the visible dashboard advertises for new approvals. */
@MainThread
internal class NearbyDiscoveryManager(context: Context, model: String?) {
    private val nsd = context.getSystemService(NsdManager::class.java)
    private val main = Handler(Looper.getMainLooper())
    private val deviceId = UUID.randomUUID().toString()
    private val serviceName = "ShareLy-$deviceId"
    private val deviceName = nearbyDeviceName(model)
    private val targets = NearbyTargets()
    val peers = targets.peers
    val selectedNearbyTarget: StateFlow<NearbyPeer?> = targets.selectedNearbyTarget
    private var lan: LanAddress? = null
    private var discovery: NsdManager.DiscoveryListener? = null
    private var registration: NsdManager.RegistrationListener? = null
    private var advertisement: Advertisement? = null
    private val found = LinkedHashMap<ServiceKey, NsdServiceInfo>()
    private val resolved = LinkedHashMap<ServiceKey, NearbyPeer>()
    private val toResolve = LinkedHashMap<ServiceKey, NsdServiceInfo>()
    private var resolution: NsdManager.ResolveListener? = null
    private val retryDiscovery = Runnable(::discover)
    private val retryRegistration = Runnable(::register)

    private data class ServiceKey(val name: String, val network: Network?)
    private data class Advertisement(val lan: LanAddress, val port: Int, val pin: Boolean)

    fun currentPeer(expected: NearbyPeer) = targets.currentPeer(expected)
    fun selectTarget(peer: NearbyPeer) = targets.select(peer)
    fun clearTarget() = targets.clear()
    fun sendSelected(expected: NearbyPeer, start: (NearbyPeer) -> Boolean) = targets.sendSelected(expected, start)

    fun start(address: LanAddress) {
        if (address == lan || address.prefix !in 1..31) return
        stop()
        lan = address
        discover()
    }

    fun stop() {
        lan = null
        stopDiscovery()
        unregister()
        advertisement = null
    }

    fun advertise(port: Int?, pinRequired: Boolean = false) {
        val next = if (port != null) lan?.let { Advertisement(it, port, pinRequired) } else null
        if (next == advertisement) return
        advertisement = next
        unregister()
        register()
    }

    private fun register() {
        val manager = nsd ?: return
        val current = advertisement ?: return
        if (registration != null) return
        val info = NsdServiceInfo().apply {
            serviceName = this@NearbyDiscoveryManager.serviceName
            serviceType = SERVICE_TYPE
            port = current.port
            if (Build.VERSION.SDK_INT >= 33) network = current.lan.network
            setAttribute("deviceId", deviceId)
            setAttribute("deviceName", deviceName)
            setAttribute("port", port.toString())
            setAttribute("pinRequired", if (current.pin) "1" else "0")
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) { main.post {
                if (registration !== this) runCatching { manager.unregisterService(this) }
            } }
            override fun onRegistrationFailed(info: NsdServiceInfo, code: Int) { main.post { failed() } }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, code: Int) = Unit

            fun failed() {
                if (registration !== this) return
                unregister()
                main.postDelayed(retryRegistration, RETRY_MS)
            }
        }
        registration = listener
        runCatching { manager.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { listener.failed() }
    }

    private fun unregister() {
        main.removeCallbacks(retryRegistration)
        val listener = registration ?: return
        registration = null
        runCatching { nsd?.unregisterService(listener) }
    }

    private fun discover() {
        val manager = nsd ?: return
        if (lan == null || discovery != null) return
        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(type: String) = Unit
            override fun onDiscoveryStopped(type: String) = Unit
            override fun onStartDiscoveryFailed(type: String, code: Int) { main.post { failed() } }
            override fun onStopDiscoveryFailed(type: String, code: Int) = Unit
            override fun onServiceFound(info: NsdServiceInfo) { main.post {
                if (discovery !== this || !info.serviceType.trimEnd('.').equals(SERVICE_TYPE.trimEnd('.'), true) ||
                    info.serviceName.startsWith(serviceName) || found.size >= MAX_SERVICES
                ) return@post
                val key = info.key()
                if (found.putIfAbsent(key, info) == null) {
                    toResolve[key] = info
                    resolveNext()
                }
            } }
            override fun onServiceLost(info: NsdServiceInfo) { main.post {
                if (discovery !== this) return@post
                val key = info.key()
                found.remove(key)
                toResolve.remove(key)
                resolved.remove(key)
                emitPeers()
            } }

            fun failed() {
                if (discovery !== this) return
                stopDiscovery()
                main.postDelayed(retryDiscovery, RETRY_MS)
            }
        }
        discovery = listener
        runCatching { manager.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, listener) }.onFailure { listener.failed() }
    }

    private fun stopDiscovery() {
        main.removeCallbacks(retryDiscovery)
        val listener = discovery
        discovery = null
        if (listener != null) runCatching { nsd?.stopServiceDiscovery(listener) }
        if (Build.VERSION.SDK_INT >= 34) resolution?.let { runCatching { nsd?.stopServiceResolution(it) } }
        found.clear()
        resolved.clear()
        toResolve.clear()
        emitPeers()
    }

    /** Legacy NSD accepts only one resolve at a time. Ignore any completion after the service was lost or stopped. */
    @Suppress("DEPRECATION")
    private fun resolveNext() {
        if (discovery == null || resolution != null) return
        val manager = nsd ?: return
        val (key, original) = toResolve.entries.firstOrNull() ?: return
        toResolve.remove(key)
        val listener = object : NsdManager.ResolveListener {
            override fun onServiceResolved(info: NsdServiceInfo) { main.post { done(info) } }
            override fun onResolveFailed(info: NsdServiceInfo, code: Int) { main.post { done(null) } }
            override fun onResolutionStopped(info: NsdServiceInfo) { main.post { done(null) } }

            fun done(info: NsdServiceInfo?) {
                if (resolution !== this) return
                resolution = null
                if (found[key] === original) {
                    val peer = info?.toPeer(key.network)
                    if (peer != null) {
                        resolved[key] = peer
                        emitPeers()
                    } else found.remove(key) // Let the service be discovered again if resolution failed.
                }
                resolveNext()
            }
        }
        resolution = listener
        runCatching { manager.resolveService(original, listener) }.onFailure { listener.done(null) }
    }

    private fun NsdServiceInfo.key() = ServiceKey(serviceName, if (Build.VERSION.SDK_INT >= 33) network else null)

    @Suppress("DEPRECATION")
    private fun NsdServiceInfo.toPeer(serviceNetwork: Network?): NearbyPeer? {
        val binding = lan ?: return null
        fun attribute(key: String) = attributes[key]?.decodeToString()
        val id = canonicalUuid(attribute("deviceId"))?.takeUnless { it == deviceId } ?: return null
        if (port !in 1024..65535 || attribute("port")?.toIntOrNull() != port) return null
        val addresses = if (Build.VERSION.SDK_INT >= 34) hostAddresses else listOfNotNull(host)
        val resolvedNetwork = (if (Build.VERSION.SDK_INT >= 33) network else null) ?: serviceNetwork
        if (resolvedNetwork != null && binding.network != null && resolvedNetwork != binding.network) return null
        val ip = addresses.filterIsInstance<Inet4Address>().firstOrNull(binding::canReachPeer) ?: return null
        return NearbyPeer(id, nearbyDeviceName(attribute("deviceName")), ip, port, attribute("pinRequired") == "1")
    }

    private fun emitPeers() {
        targets.updatePeers(resolved.values.distinctBy(NearbyPeer::deviceId).sortedWith(compareBy(NearbyPeer::deviceName, NearbyPeer::deviceId)))
    }

    private companion object {
        const val SERVICE_TYPE = "_sharely._tcp."
        const val MAX_SERVICES = 48
        const val RETRY_MS = 2_500L
    }
}
