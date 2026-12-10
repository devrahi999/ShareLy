package com.sharely.share.p2p

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class P2pRoomPolicyTest {
    @Test
    fun defaultsToOneDeviceForFiveMinutesAndRejectsInvalidCustomLimits() {
        assertEquals(1, P2pSendOptions().maxReceivers)
        assertEquals(CodeExpiry.FIVE_MINUTES, P2pSendOptions().expiry)
        assertEquals(3, P2pSendOptions.DEFAULT_CUSTOM_LIMIT)
        (2..10).forEach { assertEquals(it, P2pSendOptions(it).maxReceivers) }
        listOf(-2, 0, 11).forEach { assertThrows(IllegalArgumentException::class.java) { P2pSendOptions(it) } }
    }

    @Test
    fun eachApprovalConsumesOneSlotAndDisconnectDoesNotReopenFullCode() {
        for (limit in 1..10) {
            var room = RoomAdmission(limit)
            repeat(limit) { index ->
                val before = room
                room = checkNotNull(room.approve(1L))
                assertEquals(index + 1, room.approvedCount)
                assertEquals(RoomStatus.OPEN, before.status)
                assertEquals(if (index + 1 == limit) RoomStatus.FULL else RoomStatus.OPEN, room.status)
            }
            assertNull(room.approve(null))
            assertEquals(P2pFailure.DEVICE_LIMIT, joinFailure(room.status, 1L))
            assertEquals(P2pFailure.INVALID_CODE, joinFailure(room.status, 0L))
            assertNull(room.close().approve(null))
        }
    }

    @Test
    fun unlimitedAccumulatesApprovalsUntilTheJoinWindowCloses() {
        var room = RoomAdmission(P2pSendOptions.UNLIMITED)
        repeat(25) { room = checkNotNull(room.approve(null)) }
        assertEquals(25, room.approvedCount)
        assertEquals(RoomStatus.OPEN, room.status)
        assertNull(joinFailure(room.status, null))
        assertNull(room.approve(0L))
        assertNull(room.close().approve(null))
        assertEquals(P2pFailure.INVALID_CODE, joinFailure(room.close().status, null))
    }

    @Test
    fun eachTimedWindowClosesExactlyAtItsDeadlineAndNoLimitHasNoDeadline() {
        val created = 1_800_000_000_000L
        val elapsed = 8_000L
        val choices = mapOf(
            CodeExpiry.FIVE_MINUTES to 300_000L, CodeExpiry.FIFTEEN_MINUTES to 900_000L,
            CodeExpiry.THIRTY_MINUTES to 1_800_000L, CodeExpiry.ONE_HOUR to 3_600_000L,
        )
        for ((expiry, duration) in choices) {
            val end = expiry.expiresAt(created)
            assertEquals(created + duration, end)
            val window = JoinWindow.fromServerExpiry(end, created + 1_000, elapsed)
            assertEquals(duration - 1_000, window.remainingMillis(elapsed))
            assertEquals(1L, window.remainingMillis(elapsed + duration - 1_001))
            assertEquals(0L, window.remainingMillis(elapsed + duration - 1_000))
            assertEquals(0L, window.remainingMillis(elapsed + duration))
            assertEquals(0L, JoinWindow.fromServerExpiry(end, end + 1, elapsed).remainingMillis(elapsed))
        }
        assertEquals(0L, CodeExpiry.NO_LIMIT.expiresAt(created))
        assertNull(JoinWindow.fromServerExpiry(0, created, elapsed).remainingMillis(Long.MAX_VALUE))
    }
}
