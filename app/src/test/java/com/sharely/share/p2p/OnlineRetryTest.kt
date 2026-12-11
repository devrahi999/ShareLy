package com.sharely.share.p2p

import com.google.android.gms.tasks.TaskCompletionSource
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class OnlineRetryTest {
    @Test
    fun aTransientFailureIsRetriedOnlyOnce() = runBlocking {
        val first = TransientOnlineException("first attempt failed")
        val second = TransientOnlineException("second attempt failed")
        var attempts = 0
        val failure = runCatching {
            retryOnlineOnce { throw if (++attempts == 1) first else second }
        }.exceptionOrNull()
        assertSame(second, failure)
        assertEquals(2, attempts)
    }

    @Test
    fun invalidCodesAndCancellationAreNotRetried() = runBlocking {
        for (error in listOf(P2pException("no room", P2pFailure.INVALID_CODE), CancellationException())) {
            var attempts = 0
            val failure = runCatching { retryOnlineOnce { attempts++; throw error } }.exceptionOrNull()
            assertSame(error, failure)
            assertEquals(1, attempts)
        }

        var attempts = 0
        val request = launch(start = CoroutineStart.UNDISPATCHED) {
            retryOnlineOnce { attempts++; throw TransientOnlineException("connection changed") }
        }
        request.cancelAndJoin()
        assertEquals(1, attempts)
    }

    @Test
    fun reconnectKeepsTheApprovedPeerAndDoesNotUseTheJoinCode() = runBlocking {
        val ticket = UUID.randomUUID().toString()
        val room = P2pRoomKey("123456", UUID.randomUUID().toString())
        val peer = P2pPeerHandle(room, "receiver-uid:$ticket", P2pRole.SENDER)
        var reconnects = 0
        val result = reconnectOnline(canReconnect = { true }, onReconnect = { reconnects++ }) { attempt ->
            if (attempt == 0) throw OnlineConnectionLost("Network changed")
            peer.forReconnect("sender-uid", attempt)
        }
        assertEquals(1, reconnects)
        assertEquals(room, result.room)
        assertEquals(peer.id, result.id)
        val recovery = P2pRecovery("sender-uid", "receiver-uid", ticket, 1)
        assertEquals(recovery, result.recovery)
        assertEquals(recovery, peer.copy(room = room.copy(otp = "234567"), role = P2pRole.RECEIVER)
            .forReconnect("sender-uid", 1).recovery)
    }

    @Test
    fun anUnapprovedAttemptOrProtocolFailureIsNotReconnectable() = runBlocking {
        for ((approved, problem) in listOf(false to OnlineConnectionLost("Interrupted"), true to P2pException("Invalid frame"))) {
            val failure = runCatching {
                reconnectOnline(canReconnect = { approved }, onReconnect = { error("Unexpected retry") }) { throw problem }
            }.exceptionOrNull()
            assertSame(problem, failure)
        }
    }

    @Test
    fun writeAcknowledgedDuringRetryDelayIsNotSubmittedTwice() = runBlocking {
        val pending = TaskCompletionSource<String?>()
        var writes = 0
        val request = async(start = CoroutineStart.UNDISPATCHED) {
            awaitWrite(timeoutMs = 30) { writes++; pending.task }
        }
        delay(120)
        pending.setResult(null) // A completed transaction can legitimately return no snapshot.
        assertNull(request.await())
        assertEquals(1, writes)
    }

    @Test
    fun completedTransientWriteFailureCanBeResubmitted() = runBlocking {
        var writes = 0
        val result = awaitWrite {
            TaskCompletionSource<String>().apply {
                if (++writes == 1) setException(TransientOnlineException("temporarily unavailable"))
                else setResult("acknowledged")
            }.task
        }
        assertEquals("acknowledged", result)
        assertEquals(2, writes)
    }

    @Test
    fun replacesAFailedListenerAndDetachesItOnCancellation() = runBlocking {
        val listeners = Channel<() -> Unit>(Channel.UNLIMITED)
        val events = mutableListOf<String>()
        val source = callbackFlow<Unit> {
            events += "attach"
            listeners.trySend { close(TransientOnlineException("listener disconnected")) }
            awaitClose { events += "detach" }
        }
        val collection = launch { source.retryOnlineListenerOnce().collect {} }
        try {
            withTimeout(5_000) { listeners.receive() }.invoke()
            withTimeout(5_000) { listeners.receive() }
            assertEquals(listOf("attach", "detach", "attach"), events)
        } finally {
            collection.cancelAndJoin()
        }
        assertEquals(listOf("attach", "detach", "attach", "detach"), events)
    }
}
