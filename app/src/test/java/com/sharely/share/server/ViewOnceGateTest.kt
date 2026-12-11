package com.sharely.share.server

import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.StagedFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ViewOnceGateTest {
    @Test
    fun renewalKeepsTheSameClaimAliveButAnAbandonedClaimRemainsSpent() {
        var now = 0L
        val queue = protectedQueue()
        val id = queue.state.value.publishedFiles.single().id
        val gate = ViewOnceGate(queue, PairingGate(policySource = { PinPolicy(null, 1) }), { now }, idleNanos = 100L)
        assertEquals("ready", gate.state(id))
        val view = checkNotNull(gate.open(id, null))
        assertEquals("open", gate.state(id))
        now = 75L
        assertTrue(gate.renew(id, view, null))
        now = 170L
        assertTrue(gate.allows(id, view, null))
        now = 175L
        assertFalse(gate.allows(id, view, null))
        assertFalse(gate.renew(id, view, null))
        assertEquals("used", gate.state(id))
        assertNull(gate.open(id, null))
    }

    @Test
    fun changingThePinPolicyOrRevokingThePublicationEndsTheView() {
        var policy = PinPolicy(null, 1)
        val queue = protectedQueue()
        val id = queue.state.value.publishedFiles.single().id
        val pairing = PairingGate(policySource = { policy })
        val gate = ViewOnceGate(queue, pairing)
        val old = checkNotNull(gate.open(id, null))
        policy = PinPolicy("1234", 2)
        assertFalse(gate.allows(id, old, null))
        val token = checkNotNull((pairing.pair("1234") as PairingResult.Paired).token)
        assertNull(gate.open(id, token))

        queue.unpublish()
        assertTrue(queue.publish(listOf(photo.id), expectedViewOnce = true))
        val newId = queue.state.value.publishedFiles.single().id
        assertNotEquals(id, newId)
        assertNull(gate.open(newId, null))
        val current = checkNotNull(gate.open(newId, token))
        assertTrue(gate.allows(newId, current, token))
        queue.remove(photo.id)
        assertFalse(gate.allows(newId, current, token))
    }

    private val photo = StagedFile("content://photos/one", "photo.jpg", 24L, "image/jpeg")

    private fun protectedQueue() = LocalFileQueue().apply {
        stage(listOf(photo))
        toggleViewOnce()
        check(publish(listOf(photo.id), expectedViewOnce = true))
    }
}
