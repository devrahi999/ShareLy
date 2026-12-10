package com.sharely.share.ui.scanner

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ScannerUrlValidatorTest {
    @Test
    fun acceptsCanonicalShareUrlsForAllPrivateRangesAndPortBoundaries() {
        val valid = listOf(
            "http://192.168.43.1:8080",
            "http://10.0.0.2:1024",
            "http://172.16.10.5:8090",
            "http://172.31.255.254:65535",
        )
        for (url in valid) {
            assertEquals(url, ScannerUrlValidator.parseLocalShareUrl(url))
            assertEquals(url, ScannerUrlValidator.parseLocalShareUrl(" $url/\n"))
        }
    }

    @Test
    fun ignoresQrCodesThatDoNotMatchTheLocalDashboardAddress() {
        val invalid = listOf(
            "",
            "WIFI:S:Example;T:WPA;;",
            "https://example.com:8080",
            "http://example.com:8080",
            "http://127.0.0.1:8080",
            "http://169.254.1.1:8080",
            "http://172.15.1.1:8080",
            "http://172.32.1.1:8080",
            "http://[::1]:8080",
            "http://192.168.0.1",
            "http://192.168.0.1:1023",
            "http://192.168.0.1:65536",
            "http://192.168.0.256:8080",
            "http://192.168.000.1:8080",
            "http://user@192.168.0.1:8080",
            "http://192.168.0.1:8080/files",
            "http://192.168.0.1:8080/?mode=files",
            "http://192.168.0.1:8080/#files",
        )
        for (qr in invalid) assertNull(qr, ScannerUrlValidator.parseLocalShareUrl(qr))
    }
}
