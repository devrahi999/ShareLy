package com.sharely.share.server

import com.sharely.share.data.NetworkKind
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkUtilsTest {
    @Test
    fun admitsPrivateIpv4AddressesAndUsesTheBoundPort() {
        for (address in listOf("10.0.0.1", "172.16.0.1", "172.31.255.254", "192.168.1.23")) {
            assertTrue(address, NetworkUtils.isPrivateIpv4(InetAddress.getByName(address)))
        }
        for (address in listOf("127.0.0.1", "169.254.1.2", "172.32.0.1", "192.0.2.1", "fd00::1")) {
            assertFalse(address, NetworkUtils.isPrivateIpv4(InetAddress.getByName(address)))
        }
        assertEquals("http://192.168.1.23:8083", LanAddress("192.168.1.23", NetworkKind.WIFI).url(8083))
    }
}
