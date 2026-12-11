package com.sharely.share.nearby

import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.server.NetworkUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyTargetsTest {
    private val phone = NearbyPeer("phone", "220333QAG", checkNotNull(NetworkUtils.privateIpv4("192.168.1.10")), 8080, true)
    private val other = phone.copy(deviceId = "other", deviceName = "Other phone", port = 8081)

    @Test fun selectionSurvivesStagingAndDiscoveryRefreshUntilDirectSendStarts() {
        val targets = NearbyTargets()
        val queues = FileQueueRepository()
        assertTrue(queues.localQueue.currentFiles.isEmpty())
        targets.updatePeers(listOf(phone, other))
        assertTrue(targets.select(phone))

        queues.localQueue.stage(listOf(StagedFile("content://local/file", "photo.jpg", 12, "image/jpeg")))
        queues.onlineQueue.stage(listOf(StagedFile("content://online/file", "notes.txt", 8, "text/plain")))
        val renamed = phone.copy(deviceName = "New name", pinRequired = false)
        targets.updatePeers(listOf(other, renamed))
        assertEquals(renamed, targets.selectedNearbyTarget.value)
        assertFalse(targets.sendSelected(phone) { false }) // E.g. the sender is busy.
        assertEquals(renamed, targets.selectedNearbyTarget.value)

        assertTrue(targets.sendSelected(phone) { receiver ->
            assertEquals(renamed, receiver)
            assertEquals("photo.jpg", queues.localQueue.currentFiles.single().name)
            true
        })
        assertNull(targets.selectedNearbyTarget.value)
        assertTrue(queues.localQueue.state.value.publishedFiles.isEmpty())
        assertEquals("notes.txt", queues.onlineQueue.currentFiles.single().name)
    }

    @Test fun offlinePeerOrNewEndpointDoesNotReceiveTheStagedDraft() {
        val targets = NearbyTargets()
        targets.updatePeers(listOf(phone, other))
        assertTrue(targets.select(phone))
        targets.updatePeers(listOf(phone.copy(port = 8082), other))
        assertNull(targets.selectedNearbyTarget.value)
        assertFalse(targets.sendSelected(phone) { error("Must not send to a different endpoint") })
        assertFalse(targets.select(phone))

        assertTrue(targets.select(other))
        targets.updatePeers(listOf(phone))
        assertNull(targets.selectedNearbyTarget.value)
        assertFalse(targets.sendSelected(other) { error("The selected phone is offline") })
    }

    @Test fun clearAndLocalStopDiscardTheSelectionWithoutRestoringItLater() {
        val targets = NearbyTargets()
        targets.updatePeers(listOf(phone))
        assertTrue(targets.select(phone))
        targets.clear()
        assertFalse(targets.sendSelected(phone) { error("The user cleared the destination") })

        assertTrue(targets.select(phone))
        targets.updatePeers(emptyList())
        targets.updatePeers(listOf(phone))
        assertNull(targets.selectedNearbyTarget.value)
    }
}
