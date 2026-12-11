package com.sharely.share.server

import com.sharely.share.data.IncomingConflict
import com.sharely.share.data.IncomingFileSaver
import com.sharely.share.data.IncomingPublication
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSaveOptions
import com.sharely.share.data.IncomingTarget
import com.sharely.share.data.ShareMode
import com.sharely.share.data.VOICE_NOTE_MIME
import com.sharely.share.data.VOICE_NOTE_NAME
import com.sharely.share.data.incomingTarget
import com.sharely.share.data.isProtectedPreviewMime
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.db.recordCompleted
import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.CachedIncomingUpload
import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.PartialTransferStore
import com.sharely.share.data.repository.PendingIncomingFile
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.data.repository.PrivateUpload
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.nearby.NearbyOffer
import com.sharely.share.nearby.NearbyPairing
import com.sharely.share.nearby.PAIR_TOKEN_HEADER
import com.sharely.share.nearby.canonicalUuid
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
import java.nio.charset.CharacterCodingException
import java.util.logging.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val DOWNLOAD_COUNT_HEADER = "X-SmartShare-Downloads"
internal const val MAX_UPLOAD_FILES = 100
internal const val MAX_UPLOAD_BYTES = 8L * 1024 * 1024 * 1024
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
    nearby: NearbyPairing?,
    nearbyAllowsRemote: (String) -> Boolean,
    incomingSaver: IncomingFileSaver,
    incomingSaveOptions: () -> IncomingSaveOptions,
    privateMedia: PrivateMediaStore.Session?,
    resume: LanResumeUploads?,
    idleActivity: LocalIdleTracker,
) {
    val downloads = Semaphore(4)
    val uploads = Semaphore(1)
    if (nearby != null) nearbyRequests(nearby, nearbyAllowsRemote, idleActivity, supportsResume = resume != null) { offer ->
        when {
            uploads.availablePermits == 0 -> HttpStatusCode.ServiceUnavailable
            offer.mode != ShareMode.FILES -> if (privateMedia?.canReceive(offer.mode, offer.fileCount, offer.totalBytes) == true) null
                else HttpStatusCode.ServiceUnavailable
            autoSaveIncoming() && !storage.canReceiveUploads() -> HttpStatusCode.Forbidden
            else -> null
        }
    }
    get("$DOWNLOAD_PATH/{id}") {
        if (!call.authorize(pairing, attachment = true)) return@get
        val publication = queue.state.value
        val file = publication.publishedFiles.firstOrNull { it.id == call.parameters["id"] }
        if (file == null) call.respond(HttpStatusCode.NotFound)
        else if (publication.hasProtectedPublication) call.respond(HttpStatusCode.Forbidden)
        else call.withTransferSlot(downloads, idleActivity) {
            call.downloadFile(file, storage, pairing, transfers, historyDao) { queue.permitsDownload(file) }
        }
    }
    get(ZIP_PATH) {
        if (!call.authorize(pairing, attachment = true)) return@get
        val publication = queue.state.value
        val files = publication.publishedFiles
        if (files.isEmpty()) call.respond(HttpStatusCode.NotFound)
        else if (publication.hasProtectedPublication) call.respond(HttpStatusCode.Forbidden)
        else call.withTransferSlot(downloads, idleActivity) { call.downloadZip(files, storage, pairing, transfers, historyDao) {
            val live = queue.state.value
            !live.hasProtectedPublication && files.all { live.containsPublication(it.id) }
        } }
    }
    if (resume != null) {
        post(UPLOAD_CHECKPOINT_PATH) {
            val hasGrant = call.request.headers.getAll(PAIR_TOKEN_HEADER) != null
            val offer = if (hasGrant) call.nearbyGrant(nearby, nearbyAllowsRemote, consume = false) else null
            val token = call.pairingToken(attachment = false)
            val revision = if (!hasGrant) pairing.authorizedRevision(token) else null
            if ((hasGrant && offer == null) || (!hasGrant && revision == null)) {
                call.respondUnauthorized()
                return@post
            }
            val id = call.uploadId()
            val key = if (hasGrant) offer?.let(resume::nearbyKey)?.takeIf { id == offer.resume?.attempt }
                else id?.let { resume.browserKey(it, checkNotNull(revision), token) }
            if (key == null) { call.respond(HttpStatusCode.BadRequest); return@post }
            val (offsets, receipt) = call.withTransferSlot(uploads, idleActivity) {
                val json = call.readJsonObject(ResumeManifest.MAX_JSON_BYTES) ?: return@withTransferSlot null
                val manifest = ResumeManifest.parse(json, nearby = hasGrant)
                if (manifest == null || (offer != null && (manifest.fingerprint != offer.resume?.manifestHash ||
                        manifest.files.size != offer.fileCount || manifest.totalBytes != offer.totalBytes))) {
                    call.respond(HttpStatusCode.BadRequest)
                    return@withTransferSlot null
                }
                if ((hasGrant && call.nearbyGrant(nearby, nearbyAllowsRemote, consume = false) != offer) ||
                    (!hasGrant && pairing.authorizedRevision(token) != revision)) {
                    call.respondUnauthorized()
                    return@withTransferSlot null
                }
                val plan = withContext(Dispatchers.IO) { resume.register(key, manifest) }
                if (plan == null || plan.revoked) {
                    call.respond(HttpStatusCode.Conflict)
                    return@withTransferSlot null
                }
                val receipt = plan.receipt
                if (receipt != null && hasGrant && call.nearbyGrant(nearby, nearbyAllowsRemote, consume = true) != offer) {
                    call.respondUnauthorized()
                    return@withTransferSlot null
                }
                withContext(Dispatchers.IO) { plan.offerOffsets() } to receipt
            } ?: return@post
            // The client can send the suffix as soon as it receives the checkpoint; release the slot first.
            call.response.header(RESUME_OFFSET_HEADER, offsets.sum().toString())
            call.respond(buildJsonObject {
                put("offsets", JsonArray(offsets.map(::JsonPrimitive)))
                receipt?.let { put("receipt", it.json()) }
            })
        }
        post(UPLOAD_DISCARD_PATH) {
            val token = call.pairingToken(attachment = false)
            val revision = pairing.authorizedRevision(token)
            if (revision == null) { call.respondUnauthorized(); return@post }
            val id = call.uploadId()
            if (id == null) { call.respond(HttpStatusCode.BadRequest); return@post }
            if (!call.noteLocalActivity(idleActivity)) return@post
            withContext(Dispatchers.IO) { resume.discardBrowser(resume.browserKey(id, revision, token)) }
            call.respond(HttpStatusCode.NoContent)
        }
    }
    post(UPLOAD_PATH) {
        val revision = browsers.currentRevision()
        val hasGrant = call.request.headers.getAll(PAIR_TOKEN_HEADER) != null
        val approval = if (!hasGrant) {
            if (!call.authorize(pairing)) return@post
            null
        } else {
            call.nearbyGrant(nearby, nearbyAllowsRemote, consume = true) ?: run {
                call.respondUnauthorized()
                return@post
            }
        }
        val autoSave = autoSaveIncoming()
        if (!autoSave && incoming == null && (approval == null || approval.mode == ShareMode.FILES)) {
            call.respond(HttpStatusCode.ServiceUnavailable)
            return@post
        }
        val result = call.withTransferSlot(uploads, idleActivity) {
            if (approval == null) call.noteBrowser(browsers, revision)
            val browserToken = call.pairingToken(attachment = false)
            val notify: (IncomingReceipt) -> Unit = { receipt ->
                if (approval == null) call.noteBrowser(browsers, revision)
                onIncoming(receipt)
            }
            val options = incomingSaveOptions()
            if (call.request.headers.getAll(FILE_ID_HEADER) != null || approval?.resume != null) {
                try {
                    if (resume == null || (approval != null && approval.mode != ShareMode.FILES)) {
                        return@withTransferSlot UploadResult.Rejected(HttpStatusCode.BadRequest)
                    }
                    val id = call.uploadId() ?: return@withTransferSlot UploadResult.Rejected(HttpStatusCode.BadRequest)
                    val pinRevision = if (approval == null) pairing.authorizedRevision(browserToken) else null
                    if (approval == null && pinRevision == null) return@withTransferSlot UploadResult.Rejected(HttpStatusCode.Unauthorized)
                    val key = if (approval == null) resume.browserKey(id, checkNotNull(pinRevision), browserToken)
                        else resume.nearbyKey(approval)?.takeIf { approval.resume?.attempt == id }
                    val plan = key?.let(resume::find) ?: return@withTransferSlot UploadResult.Rejected(HttpStatusCode.Conflict)
                    call.uploadResumable(plan, storage, transfers, historyDao, incoming, autoSave, incomingSaver, options, approval, authorized = {
                        !plan.revoked && if (approval == null) pairing.authorizedRevision(browserToken) == pinRevision else nearby?.isOpen() == true
                    }, onIncoming = notify)
                } finally {
                    approval?.let { nearby?.uploadEnded(it) }
                }
            } else call.uploadFiles(storage, transfers, historyDao, incoming, autoSave, incomingSaver, options, approval, privateMedia, authorized = {
                if (approval == null) pairing.allows(browserToken) else nearby?.isOpen() == true
            }, onIncoming = notify)
        } ?: return@post
        // The batch (including rollback) is finished. Release the slot before the next request can follow this reply.
        when (result) {
            is UploadResult.Received -> call.respond(HttpStatusCode.Created, result.json())
            is UploadResult.Rejected -> if (result.status == HttpStatusCode.Unauthorized) {
                call.respondUnauthorized()
            } else {
                call.respond(result.status)
            }
        }
    }
}

private fun ApplicationCall.uploadId() = canonicalUuid(request.headers.getAll(FILE_ID_HEADER)?.singleOrNull())

private fun ApplicationCall.nearbyGrant(nearby: NearbyPairing?, allowsRemote: (String) -> Boolean, consume: Boolean): NearbyOffer? {
    val token = canonicalUuid(request.headers.getAll(PAIR_TOKEN_HEADER)?.singleOrNull()) ?: return null
    val remote = request.local.remoteAddress
    if (nearby == null || !allowsRemote(remote)) return null
    return if (consume) nearby.consume(token, remote) else nearby.inspect(token, remote)
}

private fun LocalFileQueue.permitsDownload(file: StagedFile) = state.value.let { !it.hasProtectedPublication && it.containsPublication(file.id) }

internal suspend inline fun <T> ApplicationCall.withTransferSlot(slots: Semaphore, activity: LocalIdleTracker, block: () -> T): T? {
    if (!slots.tryAcquire()) {
        response.header(HttpHeaders.RetryAfter, "2")
        respond(HttpStatusCode.ServiceUnavailable)
        return null
    }
    return try { withLocalTransfer(activity, block) } finally { slots.release() }
}

private suspend fun ApplicationCall.downloadFile(
    file: StagedFile,
    storage: TransferStorage,
    pairing: PairingGate,
    transfers: TransferProgress,
    historyDao: TransferDao?,
    available: () -> Boolean,
) = withContext(Dispatchers.IO) {
    try {
        val mime = ContentType.parse(normalizedMimeType(file.mimeType))
        val apk = file.source as? ApkSource
        if (apk != null && !apk.isReadable()) throw FileNotFoundException("The installed app is no longer readable")
        val length = transfers.track(TransferDirection.DOWNLOAD, file.size, file.name) { progress ->
            val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
            val token = pairingToken(attachment = true)
            fun onBytes(count: Int) {
                if (!available() || !pairing.allows(token)) throw IOException("Download was revoked")
                progress.addBytes(count)
            }
            if (apk != null && apk.splitApks.isNotEmpty()) {
                if (!authorize(pairing, attachment = true)) return@track null
                if (!available()) { respond(HttpStatusCode.NotFound); return@track null }
                var streamed = 0L
                response.header(HttpHeaders.ContentDisposition, attachmentDisposition(file.name))
                respondOutputStream(mime) { streamed = ZipStreamer.writeApks(this, apk, buffer, ::onBytes) }
                return@track streamed
            }

            // Pipe-backed providers may not know the size. Count once, then reopen without keeping the bytes.
            val length = apk?.baseApk?.length() ?: file.size ?: storage.openSource(file).use { streamBytes(it, null, buffer) }
            progress.totalBytes = length
            if (!authorize(pairing, attachment = true)) return@track null
            if (!available()) { respond(HttpStatusCode.NotFound); return@track null }
            storage.openSource(file).use { input ->
                if (length == 0L && input.read() != -1) throw IOException("Staged document length changed")
                response.header(HttpHeaders.ContentDisposition, attachmentDisposition(file.name))
                respondOutputStream(mime, contentLength = length) {
                    if (length > 0L) streamBytes(input, this, buffer, length, ::onBytes)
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
    available: () -> Boolean,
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
        if (!available()) { respond(HttpStatusCode.NotFound); return@track emptyList() }
        val token = pairingToken(attachment = true)
        var streamedSizes = emptyList<Long>()
        response.header(HttpHeaders.ContentDisposition, attachmentDisposition(ZipStreamer.FILE_NAME))
        respondOutputStream(ContentType.Application.Zip) {
            streamedSizes = ZipStreamer.write(this, files, storage) { count ->
                if (!available() || !pairing.allows(token)) throw IOException("Download was revoked")
                progress.addBytes(count)
            }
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
    val target: IncomingTarget,
    val sink: UploadSink,
    val relativePath: String?,
    var size: Long = 0L,
)

internal sealed interface UploadResult {
    data class Received(val count: Int, val pendingCount: Int) : UploadResult {
        fun json() = buildJsonObject {
            put("count", count)
            if (pendingCount > 0) {
                put("pendingReview", true)
                put("pendingCount", pendingCount)
            }
        }
    }
    data class Rejected(val status: HttpStatusCode) : UploadResult
}

private suspend fun ApplicationCall.uploadResumable(
    plan: LanResumeUploads.Plan,
    storage: TransferStorage,
    transfers: TransferProgress,
    historyDao: TransferDao?,
    review: PendingIncomingRepository.Session?,
    autoSave: Boolean,
    saver: IncomingFileSaver,
    options: IncomingSaveOptions,
    approval: NearbyOffer?,
    authorized: () -> Boolean,
    onIncoming: (IncomingReceipt) -> Unit,
): UploadResult = withContext(Dispatchers.IO) {
    if (!authorized()) return@withContext UploadResult.Rejected(HttpStatusCode.Unauthorized)
    plan.receipt?.let { return@withContext it }
    val contentType = try { request.contentType() } catch (_: IllegalArgumentException) { ContentType.Any }
    if (!contentType.match(ContentType.Application.OctetStream)) return@withContext UploadResult.Rejected(HttpStatusCode.UnsupportedMediaType)
    val offset = request.headers.getAll(RESUME_OFFSET_HEADER)?.singleOrNull()?.toLongOrNull()
        ?.takeIf { it in 0..plan.manifest.totalBytes } ?: return@withContext UploadResult.Rejected(HttpStatusCode.BadRequest)
    if (autoSave && !storage.canReceiveUploads()) return@withContext UploadResult.Rejected(HttpStatusCode.Forbidden)
    val offered = plan.offeredOffsets?.takeIf { offset == it.sum() } ?: return@withContext UploadResult.Rejected(HttpStatusCode.Conflict)
    val bodyBytes = plan.manifest.totalBytes - offset
    if (request.headers.getAll(HttpHeaders.ContentLength)?.let { it.singleOrNull()?.toLongOrNull() != bodyBytes } == true) {
        return@withContext UploadResult.Rejected(HttpStatusCode.BadRequest)
    }

    val leases = ArrayList<PartialTransferStore.Lease>(plan.manifest.files.size)
    val staged = ArrayList<StagedUploadRecord>(plan.manifest.files.size)
    var committed = false
    try {
        for (index in plan.manifest.files.indices) {
            currentCoroutineContext().ensureActive()
            if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
            leases.add(plan.open(index))
        }
        // The maintenance sweep may expire a checkpoint before we acquire its lease.
        if (offered != leases.map { it.offset }) return@withContext UploadResult.Rejected(HttpStatusCode.Conflict)
        val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
        val sender = approval?.let { "Nearby · ${it.senderDeviceName}" } ?: browserDevice()
        transfers.track(TransferDirection.UPLOAD, plan.manifest.totalBytes, approval?.senderDeviceName,
            nearby = approval != null, startingAt = offset,
        ) { progress ->
            receiveUploadSuffixes(receiveChannel(), leases, buffer, authorized, progress)
            for (lease in leases) {
                currentCoroutineContext().ensureActive()
                if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
                val file = lease.file
                val target = incomingTarget(file.name, file.mimeType, file.relativePath, options.autoSort)
                val sink = if (autoSave) saver.prepare(target) else checkNotNull(review).prepareUpload(file.name)
                staged.add(StagedUploadRecord(target, sink, file.relativePath, file.size))
                lease.openInputStream().use { input ->
                    sink.openOutputStream().use { output ->
                        streamBytes(input, output, buffer, file.size) {
                            if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
                        }
                    }
                }
            }
            finishOrdinaryUpload(staged, sender, review, saver, options, buffer, historyDao, authorized, onIncoming) {
                plan.commit(it)
                committed = true
                leases.forEach { lease -> lease.discard() }
            }
        }
    } catch (rejected: UploadRejected) {
        if (rejected.status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.UnprocessableEntity) ||
            (approval == null && rejected.status == HttpStatusCode.Unauthorized)) leases.forEach { it.discard() }
        UploadResult.Rejected(rejected.status)
    } catch (_: SecurityException) {
        UploadResult.Rejected(HttpStatusCode.Forbidden)
    } catch (_: IOException) {
        UploadResult.Rejected(insufficientStorage)
    } finally {
        leases.forEach { it.close() }
        if (!committed) discardStaged(staged)
    }
}

private suspend fun ApplicationCall.uploadFiles(
    storage: TransferStorage,
    transfers: TransferProgress,
    historyDao: TransferDao?,
    review: PendingIncomingRepository.Session?,
    autoSave: Boolean,
    saver: IncomingFileSaver,
    options: IncomingSaveOptions,
    approval: NearbyOffer?,
    privateMedia: PrivateMediaStore.Session?,
    authorized: () -> Boolean,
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
    val mode = approval?.mode ?: ShareMode.FILES
    if (mode != ShareMode.FILES) {
        checkNotNull(approval)
        if (privateMedia?.canReceive(mode, approval.fileCount, approval.totalBytes) != true) {
            return UploadResult.Rejected(HttpStatusCode.ServiceUnavailable)
        }
    } else if (autoSave && !storage.canReceiveUploads()) {
        return UploadResult.Rejected(HttpStatusCode.Forbidden)
    }
    val sender = approval?.let { "Nearby · ${it.senderDeviceName}" } ?: browserDevice()
    return try {
        withContext(Dispatchers.IO) {
            transfers.track(TransferDirection.UPLOAD, approval?.totalBytes ?: length, approval?.senderDeviceName, nearby = approval != null) { progress ->
                val staged = mutableListOf<StagedUploadRecord>()
                var committed = false
                try {
                    var received = 0L
                    val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
                    val input = receiveChannel()
                    input.forEachFilePart(contentType.parameter("boundary")) { file ->
                        if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
                        if (staged.size >= MAX_UPLOAD_FILES) throw UploadRejected(HttpStatusCode.PayloadTooLarge)
                        if (approval != null && staged.size >= approval.fileCount) throw UploadRejected(HttpStatusCode.BadRequest)
                        val name = if (mode == ShareMode.VOICE_NOTE) VOICE_NOTE_NAME else safeFileName(checkNotNull(file.originalFileName))
                        val mime = if (name.endsWith(".apk", ignoreCase = true)) APK_MIME_TYPE
                            else normalizedMimeType(file.headers[HttpHeaders.ContentType])
                        if ((mode == ShareMode.VIEW_ONCE && !isProtectedPreviewMime(mime)) ||
                            (mode == ShareMode.VOICE_NOTE && mime != VOICE_NOTE_MIME)
                        ) throw UploadRejected(HttpStatusCode.UnsupportedMediaType)
                        val relativePath = if (approval != null) nearbyFolderPath(file.headers.getAll(RELATIVE_PATH_HEADER)) else null
                        val target = incomingTarget(name, mime, relativePath, mode == ShareMode.FILES && options.autoSort)
                        val destination = when {
                            mode != ShareMode.FILES -> checkNotNull(privateMedia).prepare(mode)
                            autoSave -> saver.prepare(target)
                            else -> checkNotNull(review).prepareUpload(name)
                        }
                        val record = StagedUploadRecord(target, destination, relativePath)
                        staged.add(record)
                        val bytes = file.provider()
                        destination.openOutputStream().use { output ->
                            while (true) {
                                currentCoroutineContext().ensureActive()
                                if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
                                val read = bytes.readAvailable(buffer, 0, buffer.size)
                                if (read < 0) break
                                if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
                                received += read
                                record.size += read
                                if (received > MAX_UPLOAD_BYTES) throw UploadRejected(HttpStatusCode.PayloadTooLarge)
                                if (approval != null && received > approval.totalBytes) throw UploadRejected(HttpStatusCode.BadRequest)
                                output.write(buffer, 0, read)
                                progress.addBytes(read)
                            }
                            bytes.closedCause?.let { throw it }
                        }
                    }
                    if (staged.isEmpty()) throw UploadRejected(HttpStatusCode.BadRequest)
                    if (approval != null && (received != approval.totalBytes || staged.size != approval.fileCount)) throw UploadRejected(HttpStatusCode.BadRequest)
                    if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
                    if (mode != ShareMode.FILES) {
                        currentCoroutineContext().ensureActive()
                        checkNotNull(privateMedia).commit(staged.map { record ->
                            PrivateUpload.Completed(record.sink as PrivateUpload, record.target.name, record.target.mimeType, sender)
                        })
                        committed = true
                        return@track UploadResult.Received(staged.size, pendingCount = 0)
                    }
                    finishOrdinaryUpload(staged, sender, review, saver, options, buffer, historyDao, authorized, onIncoming) { committed = true }
                } finally {
                    if (!committed) discardStaged(staged)
                }
            }
        }
    } catch (rejected: UploadRejected) {
        UploadResult.Rejected(rejected.status)
    } catch (_: SecurityException) {
        UploadResult.Rejected(HttpStatusCode.Forbidden)
    } catch (_: IOException) {
        UploadResult.Rejected(insufficientStorage)
    }
}

private fun discardStaged(staged: List<StagedUploadRecord>) {
    for (record in staged) {
        runCatching { record.sink.discard() }.onFailure { log.warning("Could not remove an unfinished upload") }
    }
}

private suspend fun finishOrdinaryUpload(
    staged: List<StagedUploadRecord>, sender: String, review: PendingIncomingRepository.Session?,
    saver: IncomingFileSaver, options: IncomingSaveOptions, buffer: ByteArray, historyDao: TransferDao?,
    authorized: () -> Boolean, onIncoming: (IncomingReceipt) -> Unit, onCommit: (UploadResult.Received) -> Unit,
): UploadResult.Received {
    val duplicateCache = mutableListOf<CachedIncomingUpload>()
    var committed = false
    try {
        val now = System.currentTimeMillis()
        val historyEntries = ArrayList<TransferEntity>(staged.size)
        val pendingFiles = ArrayList<PendingIncomingFile>()
        for (record in staged) {
            currentCoroutineContext().ensureActive()
            if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
            val target = record.target
            fun pending(cached: CachedIncomingUpload, conflict: IncomingConflict? = null) = PendingIncomingFile(
                cached.id, target.name, record.size, target.mimeType, sender, cached.file, now,
                relativePath = record.relativePath, conflict = conflict,
            )
            when (val sink = record.sink) {
                is CachedIncomingUpload -> pendingFiles.add(pending(sink))
                is PendingUpload -> when (val result = saver.publish(sink, target, record.size, options.duplicateShield)) {
                    is IncomingPublication.Saved -> historyEntries.add(TransferEntity(
                        fileName = result.download.fileName, fileSize = record.size, mimeType = target.mimeType,
                        direction = TransferEntity.DIRECTION_RECEIVED, uriString = result.download.uriString,
                        timestamp = now, browserDevice = sender,
                    ))
                    is IncomingPublication.Duplicate -> {
                        val inbox = review ?: throw UploadRejected(HttpStatusCode.ServiceUnavailable)
                        val cached = saver.cacheDuplicate(sink, inbox, target.name, record.size, buffer)
                        duplicateCache.add(cached)
                        sink.discard()
                        pendingFiles.add(pending(cached, IncomingConflict(target, result.existing, autoSave = true)))
                    }
                }
            }
        }
        if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
        currentCoroutineContext().ensureActive()
        if (pendingFiles.isNotEmpty()) checkNotNull(review).enqueue(pendingFiles)
        val result = UploadResult.Received(staged.size, pendingFiles.size)
        committed = true
        onCommit(result)
        val firstSaved = historyEntries.firstOrNull()
        val receipt = if (firstSaved != null) {
            IncomingReceipt(sender, firstSaved.fileName, historyEntries.size, historyEntries.sumOf(TransferEntity::fileSize), firstSaved)
        } else IncomingReceipt(sender, staged.first().target.name, staged.size, staged.sumOf { it.size }, null)
        withContext(NonCancellable) {
            if (historyEntries.isNotEmpty()) historyDao?.recordCompleted(historyEntries)
            onIncoming(receipt)
        }
        return result
    } finally {
        if (!committed) duplicateCache.forEach(CachedIncomingUpload::discard)
    }
}

private fun nearbyFolderPath(headers: List<String>?): String? {
    if (headers == null) return null
    val header = headers.singleOrNull() ?: throw UploadRejected(HttpStatusCode.BadRequest)
    return try {
        decodeFolderHeader(header)
    } catch (_: IllegalArgumentException) {
        throw UploadRejected(HttpStatusCode.BadRequest)
    } catch (_: CharacterCodingException) {
        throw UploadRejected(HttpStatusCode.BadRequest)
    }
}
