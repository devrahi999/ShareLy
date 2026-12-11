package com.sharely.share.p2p

import androidx.annotation.StringRes
import com.sharely.share.R
import com.sharely.share.data.ShareMode
import com.sharely.share.data.repository.StagedFile
import java.io.IOException

internal enum class P2pRole { SENDER, RECEIVER }

internal enum class P2pPhase {
    IDLE, PREPARING, WAITING_FOR_RECEIVER, WAITING_FOR_APPROVAL, REVIEW_REQUEST, CONNECTING,
    TRANSFERRING, RECONNECTING, COMPLETE, REJECTED, CANCELLED, FAILED;

    val isRunning get() = when (this) {
        PREPARING, WAITING_FOR_RECEIVER, WAITING_FOR_APPROVAL, REVIEW_REQUEST, CONNECTING, TRANSFERRING, RECONNECTING -> true
        IDLE, COMPLETE, REJECTED, CANCELLED, FAILED -> false
    }
}

internal data class P2pApprovalRequest(val deviceName: String, internal val requestId: String)

internal data class P2pTransferProgress(
    val fileName: String?,
    val fileIndex: Int,
    val fileCount: Int,
    val verifiedFiles: Int,
    val transferredBytes: Long,
    val totalBytes: Long,
    val megabytesPerSecond: Double,
) {
    val percent: Int get() = when {
        fileCount <= 0 -> 0
        verifiedFiles == fileCount -> 100
        totalBytes > 0 -> (100 * transferredBytes / totalBytes).toInt().coerceIn(0, 99)
        else -> 100 * verifiedFiles / fileCount
    }
}

internal data class P2pSessionState(
    val phase: P2pPhase = P2pPhase.IDLE,
    val role: P2pRole? = null,
    val pairingCode: String? = null,
    val remainingSeconds: Int? = 0,
    val incomingApprovalRequest: P2pApprovalRequest? = null,
    val peerDeviceName: String? = null,
    val progress: P2pTransferProgress? = null,
    val pendingReview: Boolean = false,
    val failure: P2pFailure? = null,
    val outgoingFiles: List<StagedFile> = emptyList(),
    val sendOptions: P2pSendOptions? = null,
    val roomStatus: RoomStatus? = null,
    val connectedDevices: Int = 0,
    val transferringDevices: Int = 0,
    val completedDevices: Int = 0,
    val isClosing: Boolean = false,
    internal val runId: Long = 0,
    val outgoingMode: ShareMode = ShareMode.FILES,
) {
    val lockedFiles get() = outgoingFiles.takeIf { role == P2pRole.SENDER && phase.isRunning }
    val visibleSendCode get() = pairingCode.takeIf { lockedFiles != null && !isClosing }
    val shareableSendCode get() = visibleSendCode.takeIf { roomStatus == RoomStatus.OPEN && remainingSeconds != 0 }
    val reviewableRequest get() = incomingApprovalRequest.takeIf { shareableSendCode != null }
}

/** Only these local messages may be shown to the user, never an SDK or protocol exception. */
internal enum class P2pFailure(@get:StringRes val messageRes: Int) {
    NETWORK(R.string.online_error_network),
    INVALID_CODE(R.string.online_error_invalid_code),
    DEVICE_LIMIT(R.string.online_error_device_limit),
    CODE_EXPIRED(R.string.online_error_code_expired),
    SAME_DEVICE(R.string.online_error_same_device),
    SENDER_DECLINED(R.string.online_error_sender_declined),
    INTERRUPTED(R.string.online_error_interrupted),
    NO_FILES(R.string.online_error_no_files),
    QUEUE_CHANGED(R.string.online_error_queue_changed),
    FILE_UNAVAILABLE(R.string.online_error_file_unavailable),
    FILE_CHANGED(R.string.online_error_file_changed),
    BATCH_TOO_LARGE(R.string.online_error_batch_too_large),
    FILE_NOT_VERIFIED(R.string.online_error_file_not_verified),
    PRIVATE_UNAVAILABLE(R.string.private_online_unavailable),
    REVIEW_PENDING(R.string.online_error_review_pending),
    STORAGE_PERMISSION(R.string.online_error_storage_permission),
    STORAGE_UNAVAILABLE(R.string.online_error_storage_unavailable),
    DEVICE_UNAVAILABLE(R.string.online_error_device_unavailable),
    BACKGROUND_UNAVAILABLE(R.string.online_service_unavailable),
    BACKGROUND_TIME_LIMIT(R.string.online_service_timed_out),
}

internal open class P2pException(message: String, val failure: P2pFailure? = null, cause: Throwable? = null) : IOException(message, cause)

internal fun p2pDeviceName(raw: String?): String = raw.orEmpty().take(160).filterNot {
    it.isISOControl() || it in '\u202A'..'\u202E' || it in '\u2066'..'\u2069'
}.trim().ifEmpty { "Android device" }

internal fun onlineDeviceLabel(device: String) = "Online P2P · ${p2pDeviceName(device)}"
