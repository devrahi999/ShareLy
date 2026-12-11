package com.sharely.share.p2p

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.retryWhen

internal const val ONLINE_RETRY_DELAY_MS = 800L

internal class TransientOnlineException(message: String, cause: Throwable? = null) : P2pException(message, P2pFailure.NETWORK, cause)
internal class OnlineConnectionLost(message: String) : P2pException(message, P2pFailure.INTERRUPTED)

private val onlineUid = Regex("[A-Za-z0-9_-]{1,128}")
internal fun isOnlineUid(value: String) = onlineUid.matches(value)

internal const val ONLINE_RECONNECT_ATTEMPTS = 2

/** Reconnection is for a previously agreed ordinary transfer, not malformed frames or storage errors. */
internal suspend fun <T> reconnectOnline(
    canReconnect: () -> Boolean,
    onReconnect: () -> Unit,
    connect: suspend (attempt: Int) -> T,
): T {
    var attempt = 0
    while (true) {
        try {
            return connect(attempt)
        } catch (error: P2pException) {
            if ((error !is OnlineConnectionLost && error !is TransientOnlineException) ||
                attempt >= ONLINE_RECONNECT_ATTEMPTS || !canReconnect()) throw error
        }
        onReconnect()
        delay(ONLINE_RETRY_DELAY_MS)
        attempt++
    }
}

/** Retry only transient failures. In particular, cancellation must leave without starting another request. */
internal suspend fun <T> retryOnlineOnce(block: suspend () -> T): T = try {
    block()
} catch (_: TransientOnlineException) {
    delay(ONLINE_RETRY_DELAY_MS)
    block()
}

internal fun <T> Flow<T>.retryOnlineListenerOnce(): Flow<T> = retryWhen { error, attempt ->
    if (attempt != 0L || error !is TransientOnlineException) return@retryWhen false
    delay(ONLINE_RETRY_DELAY_MS)
    true
}
