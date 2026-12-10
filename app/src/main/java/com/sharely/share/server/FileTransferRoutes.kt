package com.sharely.share.server

import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.db.recordCompleted
import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.CachedIncomingUpload
import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.PendingIncomingFile
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.StagedFile
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.readAvailable
import java.io.FileNotFoundException
import java.io.IOException
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DOWNLOAD_COUNT_HEADER = "X-SmartShare-Downloads"
private const val MAX_UPLOAD_FILES = 100
private const val MAX_UPLOAD_BYTES = 8L * 1024 * 1024 * 1024
private const val MAX_MULTIPART_OVERHEAD = 1024 * 1024
internal const val DOWNLOAD_PATH = "/api/download"
internal const val ZIP_PATH = "/api/download-zip"
private val insufficientStorage = HttpStatusCode(507, "Insufficient Storage")
private val log = Logger.getLogger("ShareLyTransfer")

internal fun Route.fileTransfers(
    queue: LocalFileQueue,
    storage: TransferStorage,
    pairing: PairingGate,
    transfers: TransferProgress,
    historyDao: TransferDao?,
    browsers: BrowserPresence,
    incoming: PendingIncomingRepository.Session?,
    autoSaveIncoming: () -> Boolean,
    onIncoming: (IncomingReceipt) -> Unit,
) {
    val downloads = Semaphore(4)
    val uploads = Semaphore(1)
    get("$DOWNLOAD_PATH/{id}") {
        if (!call.authorize(pairing, attachment = true)) return@get
        val file = queue.state.value.publishedFiles.firstOrNull { it.id == call.parameters["id"] }
        if (file == null) call.respond(HttpStatusCode.NotFound)
        else call.withSlot(downloads) { call.downloadFile(file, storage, pairing, transfers, historyDao) }
    }
    get(ZIP_PATH) {
        if (!call.authorize(pairing, attachment = true)) return@get
        val files = queue.state.value.publishedFiles
        if (files.isEmpty()) call.respond(HttpStatusCode.NotFound)
        else call.withSlot(downloads) { call.downloadZip(files, storage, pairing, transfers, historyDao) }
    }
    post("/api/upload") {
        val revision = browsers.currentRevision()
        if (!call.authorize(pairing)) return@post
        val review = if (autoSaveIncoming()) null else incoming ?: run {
            call.respond(HttpStatusCode.ServiceUnavailable)
            return@post
        }
        val result = call.withSlot(uploads) {
            call.noteBrowser(browsers, revision)
            call.uploadFiles(storage, pairing, transfers, historyDao, review) { receipt ->
                call.noteBrowser(browsers, revision)
                onIncoming(receipt)
            }
        } ?: return@post
        // The batch (including rollback) is finished. Release the slot before the next request can follow this reply.
        when (result) {
            is UploadResult.Received -> call.respond(HttpStatusCode.Created, buildJsonObject {
                put("count", result.count)
                if (review != null) put("pendingReview", true)
            })
            is UploadResult.Rejected -> if (result.status == HttpStatusCode.Unauthorized) {
                call.respondUnauthorized()
            } else {
                call.respond(result.status)
            }
        }
    }
}

private suspend inline fun <T> ApplicationCall.withSlot(slots: Semaphore, block: () -> T): T? {
    if (!slots.tryAcquire()) {
        response.header(HttpHeaders.RetryAfter, "2")
        respond(HttpStatusCode.ServiceUnavailable)
        return null
    }
    return try { block() } finally { slots.release() }
}

private suspend fun ApplicationCall.downloadFile(
    file: StagedFile,
    storage: TransferStorage,
    pairing: PairingGate,
    transfers: TransferProgress,
    historyDao: TransferDao?,
) = withContext(Dispatchers.IO) {
    try {
        val mime = ContentType.parse(normalizedMimeType(file.mimeType))
        val apk = file.source as? ApkSource
        if (apk != null && !apk.isReadable()) throw FileNotFoundException("The installed app is no longer readable")
        val length = transfers.track(TransferDirection.DOWNLOAD, file.size, file.name) { progress ->
            val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
            if (apk != null && apk.splitApks.isNotEmpty()) {
                if (!authorize(pairing, attachment = true)) return@track null
                var streamed = 0L
                response.header(HttpHeaders.ContentDisposition, attachmentDisposition(file.name))
                respondOutputStream(mime) { streamed = ZipStreamer.writeApks(this, apk, buffer, progress::addBytes) }
                return@track streamed
            }

            // Pipe-backed providers may not know the size. Count once, then reopen without keeping the bytes.
            val length = apk?.baseApk?.length() ?: file.size ?: storage.openSource(file).use { streamBytes(it, null, buffer) }
            progress.totalBytes = length
            if (!authorize(pairing, attachment = true)) return@track null
            storage.openSource(file).use { input ->
                if (length == 0L && input.read() != -1) throw IOException("Staged document length changed")
                response.header(HttpHeaders.ContentDisposition, attachmentDisposition(file.name))
                respondOutputStream(mime, contentLength = length) {
                    if (length > 0L) streamBytes(input, this, buffer, length, progress::addBytes)
                }
            }
            length
        } ?: return@withContext
        if (response.isSent && historyDao != null) {
            historyDao.recordCompleted(listOf(file.sentRecord(length, System.currentTimeMillis(), browserDevice())))
        }
    } catch (error: FileNotFoundException) {
        if (response.isCommitted) throw error else respond(HttpStatusCode.Gone)
    } catch (error: SecurityException) {
        if (response.isCommitted) throw error else respond(HttpStatusCode.Gone)
    } catch (error: IOException) {
        if (response.isCommitted) throw error else respond(HttpStatusCode.Conflict)
    }
}

private suspend fun ApplicationCall.downloadZip(
    files: List<StagedFile>,
    storage: TransferStorage,
    pairing: PairingGate,
    transfers: TransferProgress,
    historyDao: TransferDao?,
) = withContext(Dispatchers.IO) {
    if (files.any { (it.source as? ApkSource)?.isReadable() == false }) {
        respond(HttpStatusCode.Gone)
        return@withContext
    }
    val total = if (files.any { it.size == null }) null else files.fold(0L) { sum, file ->
        sum + minOf(checkNotNull(file.size), Long.MAX_VALUE - sum)
    }
    val sizes = transfers.track(TransferDirection.DOWNLOAD, total, ZipStreamer.FILE_NAME) { progress ->
        if (!authorize(pairing, attachment = true)) return@track emptyList()
        var streamedSizes = emptyList<Long>()
        response.header(HttpHeaders.ContentDisposition, attachmentDisposition(ZipStreamer.FILE_NAME))
        respondOutputStream(ContentType.Application.Zip) {
            streamedSizes = ZipStreamer.write(this, files, storage, progress::addBytes)
        }
        streamedSizes
    }
    if (response.isSent && sizes.size == files.size && historyDao != null) {
        // The archive exists only on the wire. Log its source files so each entry can be opened.
        val timestamp = System.currentTimeMillis()
        val device = browserDevice()
        historyDao.recordCompleted(files.zip(sizes) { file, size -> file.sentRecord(size, timestamp, device) })
    }
}

private fun ApplicationCall.browserDevice() = browserSessionLabel(request.headers[HttpHeaders.UserAgent])

private fun StagedFile.sentRecord(size: Long, timestamp: Long, device: String) = TransferEntity(
    fileName = safeFileName(name),
    fileSize = size,
    mimeType = normalizedMimeType(mimeType),
    direction = TransferEntity.DIRECTION_SENT,
    uriString = source.reference,
    timestamp = timestamp,
    browserDevice = device,
)

private data class StagedUploadRecord(
    val name: String,
    val sink: UploadSink,
    val mimeType: String,
    var size: Long = 0L,
)

private sealed interface UploadResult {
    data class Received(val count: Int) : UploadResult
    data class Rejected(val status: HttpStatusCode) : UploadResult
}

private suspend fun ApplicationCall.uploadFiles(
    storage: TransferStorage,
    pairing: PairingGate,
    transfers: TransferProgress,
    historyDao: TransferDao?,
    review: PendingIncomingRepository.Session?,
    onIncoming: (IncomingReceipt) -> Unit,
): UploadResult {
    val contentType = try { request.contentType() } catch (_: IllegalArgumentException) { ContentType.Any }
    if (!contentType.match(ContentType.MultiPart.FormData)) {
        return UploadResult.Rejected(HttpStatusCode.UnsupportedMediaType)
    }
    val length = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (length != null && length > MAX_UPLOAD_BYTES + MAX_MULTIPART_OVERHEAD) {
        return UploadResult.Rejected(HttpStatusCode.PayloadTooLarge)
    }
    if (review == null && !storage.canReceiveUploads()) {
        return UploadResult.Rejected(HttpStatusCode.Forbidden)
    }
    val sender = browserDevice()
    return try {
        val count = withContext(Dispatchers.IO) {
            transfers.track(TransferDirection.UPLOAD, length) { progress ->
                val staged = mutableListOf<StagedUploadRecord>()
                var committed = false
                try {
                    var received = 0L
                    val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
                    val input = receiveChannel()
                    input.forEachFilePart(contentType.parameter("boundary")) { file ->
                        if (staged.size >= MAX_UPLOAD_FILES) throw UploadRejected(HttpStatusCode.PayloadTooLarge)
                        val name = safeFileName(checkNotNull(file.originalFileName))
                        val mime = if (name.endsWith(".apk", ignoreCase = true)) APK_MIME_TYPE
                            else normalizedMimeType(file.headers[HttpHeaders.ContentType])
                        val destination = review?.prepareUpload(name) ?: storage.prepareUpload(name, mime)
                        val record = StagedUploadRecord(name, destination, mime)
                        staged.add(record)
                        val bytes = file.provider()
                        destination.openOutputStream().use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val read = bytes.readAvailable(buffer, 0, buffer.size)
                                if (read < 0) break
                                received += read
                                record.size += read
                                if (received > MAX_UPLOAD_BYTES) throw UploadRejected(HttpStatusCode.PayloadTooLarge)
                                output.write(buffer, 0, read)
                                progress.addBytes(read)
                            }
                            bytes.closedCause?.let { throw it }
                        }
                    }
                    if (staged.isEmpty()) throw UploadRejected(HttpStatusCode.BadRequest)
                    if (!pairing.allows(pairingToken(attachment = false))) throw UploadRejected(HttpStatusCode.Unauthorized)
                    val now = System.currentTimeMillis()
                    val historyEntries = ArrayList<TransferEntity>(staged.size)
                    val pendingFiles = ArrayList<PendingIncomingFile>()
                    for (record in staged) {
                        currentCoroutineContext().ensureActive()
                        when (val sink = record.sink) {
                            is CachedIncomingUpload -> pendingFiles.add(
                                PendingIncomingFile(sink.id, record.name, record.size, record.mimeType, sender, sink.file, now),
                            )
                            is PendingUpload -> {
                                val saved = sink.publish()
                                historyEntries.add(TransferEntity(
                                    fileName = saved.fileName, fileSize = record.size, mimeType = record.mimeType,
                                    direction = TransferEntity.DIRECTION_RECEIVED, uriString = saved.uriString,
                                    timestamp = now, browserDevice = sender,
                                ))
                            }
                        }
                    }
                    if (!pairing.allows(pairingToken(attachment = false))) throw UploadRejected(HttpStatusCode.Unauthorized)
                    currentCoroutineContext().ensureActive()
                    review?.enqueue(pendingFiles)
                    committed = true
                    val firstSaved = historyEntries.firstOrNull()
                    val receipt = IncomingReceipt(sender, firstSaved?.fileName ?: staged.first().name, staged.size, received, firstSaved)
                    withContext(NonCancellable) {
                        onIncoming(receipt)
                        if (historyEntries.isNotEmpty()) historyDao?.recordCompleted(historyEntries)
                    }
                    staged.size
                } finally {
                    if (!committed) for (record in staged) {
                        runCatching { record.sink.discard() }.onFailure { log.warning("Could not remove an unfinished upload") }
                    }
                }
            }
        }
        UploadResult.Received(count)
    } catch (rejected: UploadRejected) {
        UploadResult.Rejected(rejected.status)
    } catch (_: SecurityException) {
        UploadResult.Rejected(HttpStatusCode.Forbidden)
    } catch (_: IOException) {
        UploadResult.Rejected(insufficientStorage)
    }
}
