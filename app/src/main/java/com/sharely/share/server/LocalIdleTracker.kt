package com.sharely.share.server

import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** One Local session. Admission and expiry share a lock so an idle stop can't race a transfer start. */
internal class LocalIdleTracker(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
    private var lastActivityMs = nowMs() // Monotonic: changing the phone's clock can't trigger a stop.
    private var activeLocalTransfersCount = 0
    private var accepting = true

    @Synchronized
    fun recordActivity(): Boolean {
        if (!accepting) return false
        lastActivityMs = nowMs()
        return true
    }

    @Synchronized
    fun beginTransfer(): Transfer? {
        if (!recordActivity()) return null
        activeLocalTransfersCount++
        return Transfer(this)
    }

    @Synchronized
    private fun finishTransfer() {
        activeLocalTransfersCount--
        lastActivityMs = nowMs()
    }

    @Synchronized
    fun stopIfIdle(minutes: Int): Boolean {
        if (!accepting || minutes <= 0 || activeLocalTransfersCount > 0 || nowMs() - lastActivityMs < minutes * 60_000L) {
            return false
        }
        accepting = false
        return true
    }

    @Synchronized
    fun stopAccepting() {
        accepting = false
    }

    class Transfer internal constructor(private val owner: LocalIdleTracker) : Closeable {
        private val closed = AtomicBoolean()

        override fun close() {
            if (closed.compareAndSet(false, true)) owner.finishTransfer()
        }
    }
}
