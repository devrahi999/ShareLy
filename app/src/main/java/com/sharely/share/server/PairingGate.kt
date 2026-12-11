package com.sharely.share.server

import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

internal data class PinPolicy(val pin: String?, val revision: Long)

internal sealed interface PairingResult {
    data class Paired(val token: String?) : PairingResult
    data object Invalid : PairingResult
    data object Throttled : PairingResult
}

/** Session-local tokens; updating or disabling the PIN revokes previously issued access. */
internal class PairingGate(
    private val policySource: () -> PinPolicy,
    private val nowNanos: () -> Long = System::nanoTime,
) {
    private val random = SecureRandom()
    private val sessions = LinkedHashMap<String, Long>()
    private var policy: PinPolicy? = null
    private var windowStarted: Long? = null
    private var failures = 0
    private var closed = false

    @Synchronized
    fun requiresPin(): Boolean = refreshPolicy().pin != null

    @Synchronized
    fun allows(token: String?): Boolean {
        if (closed) return false
        if (refreshPolicy().pin == null) return true
        if (token == null || token.length != TOKEN_BYTES * 2) return false
        clearExpired(nowNanos())
        return sessions.containsKey(token)
    }

    @Synchronized
    fun authorizedRevision(token: String?): Long? = if (allows(token)) policy?.revision else null

    @Synchronized
    fun pair(pin: String): PairingResult {
        if (closed) return PairingResult.Invalid
        val expected = refreshPolicy().pin ?: return PairingResult.Paired(null)
        val now = nowNanos()
        val start = windowStarted
        if (start == null || now - start >= FAILURE_WINDOW) {
            windowStarted = now
            failures = 0
        }
        if (failures >= MAX_FAILURES) return PairingResult.Throttled

        if (!MessageDigest.isEqual(expected.encodeToByteArray(), pin.encodeToByteArray())) {
            failures++
            return PairingResult.Invalid
        }

        clearExpired(now)
        if (sessions.size >= MAX_SESSIONS) sessions.remove(sessions.keys.first())
        val token = ByteArray(TOKEN_BYTES).also(random::nextBytes).toHexString()
        sessions[token] = now
        return PairingResult.Paired(token)
    }

    @Synchronized
    fun close() {
        closed = true
        sessions.clear()
    }

    private fun clearExpired(now: Long) {
        val iterator = sessions.values.iterator()
        while (iterator.hasNext()) if (now - iterator.next() >= TOKEN_LIFETIME) iterator.remove()
    }

    private fun refreshPolicy(): PinPolicy = policySource().also {
        if (policy != it) {
            policy = it
            sessions.clear()
            failures = 0
            windowStarted = null
        }
    }

    companion object {
        const val RETRY_SECONDS = 30L
        private const val TOKEN_BYTES = 24
        private const val MAX_SESSIONS = 32
        private const val MAX_FAILURES = 5
        private val FAILURE_WINDOW = TimeUnit.SECONDS.toNanos(RETRY_SECONDS)
        private val TOKEN_LIFETIME = TimeUnit.MINUTES.toNanos(30)
    }
}
