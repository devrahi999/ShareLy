package com.sharely.share.p2p

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pOtpTest {
    @Test
    fun acceptsOnlySixAsciiDigitsWithoutLeadingZero() {
        listOf("100000", "654321", "999999").forEach { assertTrue(it, P2pOtp.isValid(it)) }
        listOf("", "012345", "10000", "1000000", " 123456", "123 456", "abcdef", "١٢٣٤٥٦").forEach {
            assertFalse(it, P2pOtp.isValid(it))
        }
        repeat(500) { assertTrue(P2pOtp.isValid(P2pOtp.generate())) }
    }

    @Test
    fun pastesBareAndGroupedCodesAndInvitesWithoutExtractingUnrelatedNumbers() {
        assertEquals("849201", P2pOtp.fromClipboard("849201"))
        assertEquals("849201", P2pOtp.fromClipboard(" 849\u00a0201 "))
        assertEquals("849201", P2pOtp.fromClipboard("849201\n\nIn ShareLy, open Online → Receive Online…"))
        listOf(null, " ", "Code: 849201", "8492019", "012345", "84920", "8٢9201", "a".repeat(1_025)).forEach {
            assertNull(it, P2pOtp.fromClipboard(it))
        }
    }

    @Test
    fun roundsUpTimedCountdownAndDoesNotClampLongOptionsToFiveMinutes() {
        assertEquals(0, P2pOtp.remainingSeconds(0))
        assertEquals(1, P2pOtp.remainingSeconds(1))
        assertEquals(300, P2pOtp.remainingSeconds(299_999))
        assertEquals(900, P2pOtp.remainingSeconds(899_999))
        assertEquals(3_600, P2pOtp.remainingSeconds(3_600_000))
        assertNull(P2pOtp.remainingSeconds(null))
    }
}
