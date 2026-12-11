package com.sharely.share.server

import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

internal enum class TransferDirection { UPLOAD, DOWNLOAD }

internal class ActiveTransfer(
    val direction: TransferDirection, total: Long?, val displayName: String?, val nearby: Boolean = false, startingAt: Long = 0L,
) {
    // Sample counters for the notification instead of dispatching an event for every chunk.
    private val bytes = AtomicLong(startingAt)
    val bytesTransferred: Long get() = bytes.get()
    @Volatile var totalBytes: Long? = total

    fun addBytes(count: Int) { bytes.addAndGet(count.toLong()) }
}

internal class TransferProgress {
    private val _active = MutableStateFlow<List<ActiveTransfer>>(emptyList())
    val active = _active.asStateFlow()

    suspend fun <T> track(
        direction: TransferDirection,
        total: Long?,
        displayName: String? = null,
        nearby: Boolean = false,
        startingAt: Long = 0L,
        block: suspend (ActiveTransfer) -> T,
    ): T {
        val transfer = ActiveTransfer(direction, total, displayName, nearby, startingAt)
        _active.update { it + transfer }
        try {
            return block(transfer)
        } finally {
            _active.update { it - transfer }
        }
    }
}
