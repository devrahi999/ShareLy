package com.sharely.share.p2p

import com.google.android.gms.tasks.TaskCompletionSource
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
