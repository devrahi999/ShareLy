package com.sharely.share.server

import android.content.Context
import android.net.ConnectivityManager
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

internal data class LanAddress(val host: String, val kind: NetworkKind) {
    fun url(port: Int) = "http://$host:$port"
}

internal object NetworkUtils {
    const val CHECK_INTERVAL_MS = 2_500L
    private val hotspotInterface = Regex("(?:ap|softap|swlan|wifi_ap|wlan|ap_br_wlan)\\d+")

    fun observe(context: Context) = flow {
        while (currentCoroutineContext().isActive) {
            emit(candidates(context).firstOrNull())
            delay(CHECK_INTERVAL_MS)
        }
    }.flowOn(Dispatchers.IO).distinctUntilChanged()

    fun candidates(context: Context): List<LanAddress> {
        val wifi = wifiHosts(context)
        val knownWifi = wifi.toSet()
        return wifi.map { LanAddress(it, NetworkKind.WIFI) } +
            hotspotHosts().filterNot(knownWifi::contains).map { LanAddress(it, NetworkKind.HOTSPOT) }
    }

    @Suppress("DEPRECATION") // A non-default Wi-Fi network is still useful when Android prefers cellular.
    private fun wifiHosts(context: Context): List<String> {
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
                }
            }.distinct()
        } catch (_: SecurityException) {
            emptyList()
        }
    }

    // Tethering can expose a Wi-Fi/AP interface without publishing a ConnectivityManager Network.
    // Only consider known Wi-Fi/AP interface families, never cellular, VPN, or arbitrary Ethernet.
    private fun hotspotHosts(): List<String> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { network ->
            if (!hotspotInterface.matches(network.name) || !isUp(network)) return@flatMap emptyList()
            network.inetAddresses.toList().filter(::isPrivateIpv4).mapNotNull(InetAddress::getHostAddress)
        }.distinct()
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
}
