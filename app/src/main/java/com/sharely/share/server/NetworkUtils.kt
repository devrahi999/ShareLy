package com.sharely.share.server

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.sharely.share.data.NetworkKind
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive

internal data class LanAddress(val host: String, val kind: NetworkKind, val prefix: Int = 0, val network: Network? = null) {
    fun url(port: Int) = "http://$host:$port"

    fun canReachPeer(peer: InetAddress): Boolean {
        if (prefix !in 1..31 || !NetworkUtils.isPrivateIpv4(peer)) return false
        val local = NetworkUtils.privateIpv4(host) ?: return false
        fun InetAddress.bits() = address.fold(0) { bits, byte -> (bits shl 8) or (byte.toInt() and 255) }
        val mask = -1 shl (32 - prefix)
        val peerBits = peer.bits()
        val subnet = local.bits() and mask
        return peer != local && (peerBits and mask) == subnet &&
            (prefix == 31 || (peerBits != subnet && peerBits != (subnet or mask.inv())))
    }
}

internal object NetworkUtils {
    const val CHECK_INTERVAL_MS = 2_500L
    private val hotspotInterface = Regex("(?:ap|softap|swlan|wifi_ap|wlan|ap_br_wlan)\\d+")

    fun observeAddresses(context: Context) = flow {
        while (currentCoroutineContext().isActive) {
            emit(candidates(context))
            delay(CHECK_INTERVAL_MS)
        }
    }.flowOn(Dispatchers.IO).distinctUntilChanged()

    fun candidates(context: Context): List<LanAddress> {
        val wifi = wifiHosts(context)
        val knownWifi = wifi.mapTo(HashSet(), LanAddress::host)
        return wifi + hotspotHosts().filterNot { it.host in knownWifi }
    }

    @Suppress("DEPRECATION") // A non-default Wi-Fi network is still useful when Android prefers cellular.
    private fun wifiHosts(context: Context): List<LanAddress> {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return emptyList()
        return try {
            val networks = (listOfNotNull(connectivity.activeNetwork) + connectivity.allNetworks).distinct()
            networks.flatMap { network ->
                val caps = connectivity.getNetworkCapabilities(network)
                if (caps == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
                ) return@flatMap emptyList()

                connectivity.getLinkProperties(network)?.linkAddresses.orEmpty().mapNotNull { link ->
                    link.address.hostAddress?.takeIf { isPrivateIpv4(link.address) }
                        ?.let { LanAddress(it, NetworkKind.WIFI, link.prefixLength, network) }
                }
            }.distinctBy(LanAddress::host)
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    // Tethering can expose a Wi-Fi/AP interface without publishing a ConnectivityManager Network.
    // Only consider known Wi-Fi/AP interface families, never cellular, VPN, or arbitrary Ethernet.
    private fun hotspotHosts(): List<LanAddress> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { network ->
            if (!hotspotInterface.matches(network.name) || !isUp(network)) return@flatMap emptyList()
            network.interfaceAddresses.mapNotNull { link ->
                link.address?.takeIf(::isPrivateIpv4)?.hostAddress?.let { LanAddress(it, NetworkKind.HOTSPOT, link.networkPrefixLength.toInt()) }
            }
        }.distinctBy(LanAddress::host)
    } catch (_: SocketException) {
        emptyList()
    } catch (_: SecurityException) {
        emptyList()
    }

    private fun isUp(network: NetworkInterface): Boolean = try {
        network.isUp && !network.isLoopback
    } catch (_: SocketException) {
        false
    }

    fun isPrivateIpv4(address: InetAddress): Boolean {
        if (address !is Inet4Address) return false
        val bytes = address.address
        val first = bytes[0].toInt() and 0xff
        val second = bytes[1].toInt() and 0xff
        return first == 10 || (first == 172 && second in 16..31) || (first == 192 && second == 168)
    }

    /** Numeric LAN literals only; never make a DNS request based on a discovery or HTTP packet. */
    fun privateIpv4(raw: String): Inet4Address? {
        if (raw.length !in 7..15 || raw.any { it !in '0'..'9' && it != '.' }) return null
        val parts = raw.split('.')
        if (parts.size != 4) return null
        val bytes = ByteArray(4)
        for (index in parts.indices) {
            val part = parts[index]
            val value = part.toIntOrNull()?.takeIf { it in 0..255 && it.toString() == part } ?: return null
            bytes[index] = value.toByte()
        }
        return (InetAddress.getByAddress(bytes) as Inet4Address).takeIf(::isPrivateIpv4)
    }
}
