package com.sharely.share.server

import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingGateTest {
    @Test
    fun closingLocalRevokesAccessEvenWhenThePinIsDisabled() {
        var policy = PinPolicy("0123", 1)
        val gate = PairingGate(policySource = { policy })
        val token = (gate.pair("0123") as PairingResult.Paired).token
        gate.close()
        assertFalse(gate.allows(token))
        policy = PinPolicy(null, 2)
        assertFalse(gate.allows(null))
        assertNull(gate.authorizedRevision(null))
        assertEquals(PairingResult.Invalid, gate.pair("0123"))
    }

    @Test
    fun pairingExpiresAndChangingPolicyRevokesSessions() {
        var now = 0L
        var policy = PinPolicy("0123", 1)
        val gate = PairingGate({ policy }, { now })
        assertTrue(gate.requiresPin())
        assertFalse(gate.allows(null))
        val expired = (gate.pair("0123") as PairingResult.Paired).token
        assertTrue(gate.allows(expired))
        now += TimeUnit.MINUTES.toNanos(30)
        assertFalse(gate.allows(expired))

        val first = (gate.pair("0123") as PairingResult.Paired).token
        policy = PinPolicy(null, 2)
        assertTrue(gate.allows(null))
        policy = PinPolicy("0123", 3)
        assertFalse(gate.allows(first))
    }

    @Test
    fun repeatedIncorrectPinsAreThrottled() {
        var now = 0L
        val gate = PairingGate({ PinPolicy("0123", 1) }, { now })
        repeat(5) { assertEquals(PairingResult.Invalid, gate.pair("0000")) }
        assertEquals(PairingResult.Throttled, gate.pair("0123"))
        now += TimeUnit.SECONDS.toNanos(PairingGate.RETRY_SECONDS)
        assertTrue(gate.pair("0123") is PairingResult.Paired)
    }
}
