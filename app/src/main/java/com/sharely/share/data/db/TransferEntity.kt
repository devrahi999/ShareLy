package com.sharely.share.data.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "transfer_history",
    indices = [Index(value = ["timestamp"])],
)
data class TransferEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,
    val fileName: String,
    val fileSize: Long,
    val mimeType: String,
    val direction: String,
    val uriString: String,
    val timestamp: Long = System.currentTimeMillis(),
    val browserDevice: String? = null,
) {
    companion object {
        const val DIRECTION_SENT = "SENT"
        const val DIRECTION_RECEIVED = "RECEIVED"
    }
}
