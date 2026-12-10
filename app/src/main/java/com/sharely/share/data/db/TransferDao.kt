package com.sharely.share.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow

@Dao
interface TransferDao {
    @Query("SELECT * FROM transfer_history ORDER BY timestamp DESC, id DESC")
    fun observeAll(): Flow<List<TransferEntity>>

    @Insert
    suspend fun insertAll(entries: List<TransferEntity>)

    @Query("DELETE FROM transfer_history")
    suspend fun clearAll()
}

/** History follows successful transfers. A history error must not undo a saved file or attachment. */
internal suspend fun TransferDao.recordCompleted(entries: List<TransferEntity>) {
    try {
        insertAll(entries)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Logger.getLogger("ShareLyHistory").warning("Could not record completed transfer: ${error.javaClass.simpleName}")
    }
}
