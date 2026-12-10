package com.sharely.share.p2p

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.retryWhen

internal const val ONLINE_RETRY_DELAY_MS = 800L

internal class TransientOnlineException(message: String, cause: Throwable? = null) : P2pException(message, P2pFailure.NETWORK, cause)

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
