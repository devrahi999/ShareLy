package com.sharely.share.data

import com.sharely.share.data.db.TransferEntity

internal enum class IncomingSource(val pendingCacheDirectoryName: String) {
    LAN("incoming_pending"),
    ONLINE("incoming_online_pending"),
}

internal data class IncomingReceipt(
    val senderDevice: String,
    val firstFileName: String,
    val fileCount: Int,
    val totalBytes: Long,
    val firstSavedFile: TransferEntity?,
    val source: IncomingSource = IncomingSource.LAN,
) {
    val needsReview: Boolean get() = firstSavedFile == null
}
