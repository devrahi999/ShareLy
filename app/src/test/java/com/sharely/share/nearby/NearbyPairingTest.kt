package com.sharely.share.nearby

import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class NearbyPairingTest {
    @Test
    fun requiresExplicitAcceptAndIssuesDistinctCanonicalSingleUseTokensBoundToSender() = runBlocking {
        val pairing = NearbyPairing().apply { setForeground(true) }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { pairing.ask(offer) }
        assertNull(pairing.consume(UUID.randomUUID().toString(), offer.senderIp))
        assertEquals(NearbyDecision.Busy, pairing.ask(offer))
        val request = checkNotNull(pairing.request.value)
        pairing.decide("outdated", accept = true)
        assertEquals(request, pairing.request.value)
        pairing.decide(request.id, accept = true)
        val approved = pending.await() as NearbyDecision.Approved
        val token = approved.pairToken
        assertEquals(token, canonicalUuid(token))
        assertNull(pairing.request.value)
        assertNull(pairing.consume(null, offer.senderIp))
        assertNull(pairing.consume(token, "192.168.1.3"))
        assertEquals(offer, pairing.consume(token, offer.senderIp))
        assertNull(pairing.consume(token, offer.senderIp))

        val fresh = async(start = CoroutineStart.UNDISPATCHED) { pairing.ask(offer) }
        pairing.decide(checkNotNull(pairing.request.value).id, accept = true)
        assertNotEquals(token, (fresh.await() as NearbyDecision.Approved).pairToken)
    }

    @Test
    fun declineAndTimeoutNeverMintAToken() = runBlocking {
        var clock = 0L
        val pairing = NearbyPairing(nowNanos = { clock }, approvalMillis = 1000).apply { setForeground(true) }
        val pending = async(start = CoroutineStart.UNDISPATCHED) { pairing.ask(offer) }
        pairing.decide(checkNotNull(pairing.request.value).id, accept = false)
        assertEquals(NearbyDecision.Declined, pending.await())
        assertEquals(NearbyDecision.Declined, pairing.ask(offer))
        clock += TimeUnit.SECONDS.toNanos(15)
        val expired = async(start = CoroutineStart.UNDISPATCHED) { pairing.ask(offer) }
        clock += TimeUnit.SECONDS.toNanos(2)
        pairing.decide(checkNotNull(pairing.request.value).id, accept = true)
        assertEquals(NearbyDecision.Expired, expired.await())
        assertNull(pairing.request.value)
    }

    @Test
    fun foregroundExitRejectsPendingRequestsButNotApprovedUploadsUntilLocalStopOrExpiry() = runBlocking {
        var clock = 0L
        val pairing = NearbyPairing(nowNanos = { clock })
        assertEquals(NearbyDecision.Unavailable, pairing.ask(offer))
        pairing.setForeground(true)
        val pending = async(start = CoroutineStart.UNDISPATCHED) { pairing.ask(offer) }
        pairing.setForeground(false)
        assertEquals(NearbyDecision.Unavailable, pending.await())

        suspend fun approve(): String {
            pairing.setForeground(true)
            val approval = async(start = CoroutineStart.UNDISPATCHED) { pairing.ask(offer) }
            pairing.decide(checkNotNull(pairing.request.value).id, accept = true)
            return (approval.await() as NearbyDecision.Approved).pairToken
        }

        val approved = approve()
        pairing.setForeground(false)
        assertEquals(offer, pairing.consume(approved, offer.senderIp))
        val expired = approve()
        clock += TimeUnit.MINUTES.toNanos(1)
        assertNull(pairing.consume(expired, offer.senderIp))
        val revoked = approve()
        pairing.close()
        assertNull(pairing.consume(revoked, offer.senderIp))
        pairing.setForeground(true)
        assertEquals(NearbyDecision.Unavailable, pairing.ask(offer))
    }

    @Test
    fun onlyTheSameEndpointAndManifestCanRenewAnApprovedAttemptWhileTheScreenIsOff() = runBlocking {
        var clock = 0L
        val pairing = NearbyPairing(nowNanos = { clock }).apply { setForeground(true) }
        val resume = NearbyResume("a".repeat(64), UUID.randomUUID().toString(), "b".repeat(64))
        val batch = offer.copy(resume = resume)
        val request = async(start = CoroutineStart.UNDISPATCHED) { pairing.ask(batch) }
        pairing.decide(checkNotNull(pairing.request.value).id, accept = true)
        val first = (request.await() as NearbyDecision.Approved).pairToken
        assertEquals(batch, pairing.consume(first, batch.senderIp))
        pairing.setForeground(false)
        assertEquals(NearbyDecision.Unavailable, pairing.ask(batch.copy(senderIp = "192.168.1.3")))
        assertEquals(NearbyDecision.Unavailable, pairing.ask(batch.copy(senderPort = 8081)))
        assertEquals(NearbyDecision.Unavailable, pairing.ask(batch.copy(resume = resume.copy(manifestHash = "c".repeat(64)))))
        assertEquals(NearbyDecision.Unavailable, pairing.ask(batch.copy(resume = resume.copy(attempt = UUID.randomUUID().toString()))))
        val second = (pairing.ask(batch) as NearbyDecision.Approved).pairToken
        assertNotEquals(first, second)
        assertNull(pairing.consume(first, batch.senderIp))
        assertEquals(batch, pairing.consume(second, batch.senderIp))
        assertNull(pairing.request.value)
        clock += TimeUnit.MINUTES.toNanos(3)
        assertEquals(NearbyDecision.Unavailable, pairing.ask(batch))
    }

    private companion object {
        val offer = NearbyOffer("Test phone", "192.168.1.2", 8080, 3, 1024)
    }
}
