package com.sharely.share.p2p

internal enum class CodeExpiry(val durationMillis: Long?) {
    FIVE_MINUTES(300_000), FIFTEEN_MINUTES(900_000), THIRTY_MINUTES(1_800_000), ONE_HOUR(3_600_000), NO_LIMIT(null);

    fun expiresAt(createdAt: Long): Long = durationMillis?.let { createdAt + it } ?: 0L
}

internal data class P2pSendOptions(val maxReceivers: Int = 1, val expiry: CodeExpiry = CodeExpiry.FIVE_MINUTES) {
    init { require(maxReceivers == UNLIMITED || maxReceivers in 1..MAX_CUSTOM_LIMIT) }

    companion object {
        const val UNLIMITED = -1
        const val MIN_CUSTOM_LIMIT = 2
        const val MAX_CUSTOM_LIMIT = 10
        const val DEFAULT_CUSTOM_LIMIT = 3
    }
}

internal enum class RoomStatus { OPEN, FULL, CLOSED }

internal enum class PeerStatus {
    REQUESTED, APPROVED, REJECTED, CONNECTED;

    val canSignal get() = this == APPROVED || this == CONNECTED
}

/** Capacity counts approvals for the entire session, not just currently connected peers. */
internal data class RoomAdmission(
    val maxReceivers: Int,
    val approvedCount: Int = 0,
    val status: RoomStatus = RoomStatus.OPEN,
) {
    fun approve(remainingMillis: Long?): RoomAdmission? {
        if (status != RoomStatus.OPEN || remainingMillis == 0L) return null
        if (maxReceivers != P2pSendOptions.UNLIMITED && approvedCount >= maxReceivers) return null
        val next = approvedCount + 1
        return copy(approvedCount = next, status = if (next == maxReceivers) RoomStatus.FULL else RoomStatus.OPEN)
    }

    fun close() = copy(status = RoomStatus.CLOSED)
}

/** Use a monotonic deadline after sampling Firebase's clock. Null means no join deadline. */
internal class JoinWindow private constructor(private val deadlineElapsed: Long?) {
    fun remainingMillis(nowElapsed: Long): Long? = deadlineElapsed?.let { (it - nowElapsed).coerceAtLeast(0) }

    companion object {
        fun fromServerExpiry(expiresAt: Long, serverNow: Long, nowElapsed: Long) = JoinWindow(
            if (expiresAt == 0L) null else nowElapsed + (expiresAt - serverNow).coerceAtLeast(0),
        )
    }
}

internal fun joinFailure(status: RoomStatus?, remainingMillis: Long?): P2pFailure? = when {
    remainingMillis == 0L || status == null || status == RoomStatus.CLOSED -> P2pFailure.INVALID_CODE
    status == RoomStatus.FULL -> P2pFailure.DEVICE_LIMIT
    else -> null
}
