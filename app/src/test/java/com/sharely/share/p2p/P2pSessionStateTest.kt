package com.sharely.share.p2p

import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.StagedFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class P2pSessionStateTest {
    @Test
    fun waitingAndTransferringKeepTheOriginalFileListAfterDraftEdits() {
        val queues = FileQueueRepository()
        val queue = queues.onlineQueue
        val original = StagedFile("content://phone/photo", "photo.jpg", 123L, "image/jpeg")
        queue.stage(listOf(original))
        val waiting = P2pSessionState(
            P2pPhase.WAITING_FOR_RECEIVER, P2pRole.SENDER, pairingCode = "123456", remainingSeconds = 300,
            outgoingFiles = queue.currentFiles.toList(), roomStatus = RoomStatus.OPEN,
        )

        queue.clear()
        queue.stage(listOf(StagedFile("content://phone/other", "other.txt", 4L, "text/plain")))
        queues.localQueue.stage(listOf(StagedFile("content://phone/local", "local.txt", 4L, "text/plain")))
        assertEquals(listOf(original), waiting.lockedFiles)
        assertEquals("123456", waiting.shareableSendCode)

        val transferring = waiting.copy(phase = P2pPhase.TRANSFERRING, remainingSeconds = 45)
        assertEquals(listOf(original), transferring.lockedFiles)
        assertEquals("123456", transferring.visibleSendCode)
        assertEquals("123456", transferring.shareableSendCode)
        assertNull(transferring.copy(phase = P2pPhase.COMPLETE).lockedFiles)
    }

    @Test
    fun approvalsStayAvailableDuringTransfersButFullExpiredAndStoppedCodesCannotBeShared() {
        val request = P2pApprovalRequest("Second Phone", "peer-2")
        val waiting = P2pSessionState(
            P2pPhase.TRANSFERRING, P2pRole.SENDER, pairingCode = "123456", remainingSeconds = null,
            roomStatus = RoomStatus.OPEN, incomingApprovalRequest = request, connectedDevices = 1, transferringDevices = 1,
        )
        assertEquals("123456", waiting.shareableSendCode)
        assertEquals(request, waiting.reviewableRequest)
        assertNull(waiting.copy(roomStatus = RoomStatus.FULL).shareableSendCode)
        assertNull(waiting.copy(roomStatus = RoomStatus.FULL).reviewableRequest)
        assertNull(waiting.copy(remainingSeconds = 0).shareableSendCode)
        assertNull(waiting.copy(isClosing = true).visibleSendCode)
        assertNull(waiting.copy(role = P2pRole.RECEIVER).visibleSendCode)

        val expired = waiting.copy(roomStatus = RoomStatus.CLOSED, remainingSeconds = 0)
        assertEquals(P2pPhase.TRANSFERRING, expired.phase)
        assertEquals(1, expired.connectedDevices)
        assertEquals("123456", expired.visibleSendCode)
        assertNull(expired.reviewableRequest)
    }
}
