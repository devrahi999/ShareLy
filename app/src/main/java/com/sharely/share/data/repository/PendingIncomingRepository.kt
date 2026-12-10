package com.sharely.share.data.repository

import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.db.recordCompleted
import com.sharely.share.server.TRANSFER_BUFFER_SIZE
import com.sharely.share.server.TransferStorage
import com.sharely.share.server.UploadSink
import com.sharely.share.server.safeFileName
import com.sharely.share.server.streamBytes
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal data class PendingIncomingFile(
    val id: String,
    val fileName: String,
    val fileSize: Long,
    val mimeType: String,
    val senderDevice: String,
    val tempFile: File,
    val timestamp: Long,
)

internal data class IncomingSaveResult(val saved: Int, val failed: Int)

/** Private files are owned by one sharing session and are never exposed from the portal. */
internal class PendingIncomingRepository(cacheDir: File, directoryName: String = "incoming_pending") {
    private val directory = File(cacheDir, directoryName)
    private val reviewLock = Mutex()
    private val _files = MutableStateFlow<List<PendingIncomingFile>>(emptyList())
    val files = _files.asStateFlow()
    private var activeSession: Session? = null

    inner class Session internal constructor() {
        fun prepareUpload(fileName: String) = prepare(this, fileName)
        fun enqueue(files: List<PendingIncomingFile>) = enqueue(this, files)
        fun close() = close(this)
    }

    @Synchronized
    fun beginSession(): Session {
        check(activeSession == null)
        return Session().also { activeSession = it }
    }

    /** Call off the main thread, once at process startup. Never purge a live session on Activity recreation. */
    @Synchronized
    fun purgeOrphans() {
        if (activeSession == null) directory.listFiles().orEmpty().forEach(::deleteCachedFile)
    }

    @Synchronized
    private fun prepare(session: Session, fileName: String): CachedIncomingUpload {
        requireCurrent(session)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create the incoming cache")
        }
        val id = UUID.randomUUID().toString()
        val file = directory.resolve("${id}_${safeFileName(fileName)}")
        if (!file.createNewFile()) throw IOException("Could not reserve an incoming file")
        return CachedIncomingUpload(id, file) {
            // Open under the same lock as close(). A stopped upload must never recreate a purged file.
            synchronized(this) {
                requireCurrent(session)
                file.outputStream()
            }
        }
    }

    @Synchronized
    private fun enqueue(session: Session, files: List<PendingIncomingFile>) {
        requireCurrent(session)
        _files.update { it + files }
    }

    @Synchronized
    private fun close(session: Session) {
        if (activeSession !== session) return
        activeSession = null
        purgeOrphans()
        _files.value = emptyList()
    }

    private fun requireCurrent(session: Session) {
        if (activeSession !== session) throw IOException("Incoming sharing session ended")
    }

    suspend fun decline(ids: Set<String>): Int = withContext(Dispatchers.IO) {
        reviewLock.withLock {
            val selected = _files.value.filter { it.id in ids }
            selected.forEach { remove(it) }
            selected.size
        }
    }

    suspend fun save(ids: Set<String>, storage: TransferStorage, history: TransferDao?): IncomingSaveResult =
        withContext(Dispatchers.IO) {
            reviewLock.withLock {
                var saved = 0
                var failed = 0
                val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
                for (file in _files.value.filter { it.id in ids }) {
                    ensureActive()
                    if (_files.value.none { it.id == file.id }) continue // Sharing stopped during this selection.
                    val completed = try {
                        saveFile(file, storage, buffer)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        log.warning("Could not save an incoming file: ${error.javaClass.simpleName}")
                        if (!file.tempFile.exists()) remove(file)
                        failed++
                        continue
                    }
                    saved++
                    withContext(NonCancellable) { history?.recordCompleted(listOf(completed)) }
                }
                IncomingSaveResult(saved, failed)
            }
        }

    private suspend fun saveFile(file: PendingIncomingFile, storage: TransferStorage, buffer: ByteArray): TransferEntity {
        val destination = storage.prepareUpload(file.fileName, file.mimeType)
        var published = false
        try {
            file.tempFile.inputStream().use { input ->
                destination.openOutputStream().use { output -> streamBytes(input, output, buffer, file.fileSize) }
            }
            currentCoroutineContext().ensureActive()
            val saved = synchronized(this) {
                // A save may still hold an open cache descriptor after the session was purged.
                if (_files.value.none { it.id == file.id }) throw IOException("Incoming sharing session ended")
                destination.publish().also { published = true }
            }
            return TransferEntity(
                fileName = saved.fileName,
                fileSize = file.fileSize,
                mimeType = file.mimeType,
                direction = TransferEntity.DIRECTION_RECEIVED,
                uriString = saved.uriString,
                timestamp = file.timestamp,
                browserDevice = file.senderDevice,
            )
        } finally {
            if (published) remove(file) else runCatching { destination.discard() }
                .onFailure { log.warning("Could not discard an unfinished save") }
        }
    }

    private fun remove(file: PendingIncomingFile) {
        deleteCachedFile(file.tempFile)
        _files.update { it.filterNot { entry -> entry.id == file.id } }
    }
}

internal class CachedIncomingUpload(val id: String, val file: File, private val open: () -> OutputStream) : UploadSink {
    override fun openOutputStream() = open()
    override fun discard() = deleteCachedFile(file)
}

private val log = Logger.getLogger("ShareLyIncoming")

private fun deleteCachedFile(file: File) {
    if (!file.delete() && file.exists()) log.warning("Could not delete a cached upload")
}
