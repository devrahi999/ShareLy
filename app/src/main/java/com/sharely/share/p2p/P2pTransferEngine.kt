package com.sharely.share.p2p

import com.sharely.share.data.IncomingConflict
import com.sharely.share.data.IncomingFileSaver
import com.sharely.share.data.IncomingPublication
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSaveOptions
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.ShareMode
import com.sharely.share.data.VOICE_NOTE_MAX_BYTES
import com.sharely.share.data.VOICE_NOTE_MIME
import com.sharely.share.data.VOICE_NOTE_NAME
import com.sharely.share.data.canShareViewOnce
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.db.recordCompleted
import com.sharely.share.data.incomingTarget
import com.sharely.share.data.isProtectedPreviewMime
import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.CachedIncomingUpload
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.PartialChannel
import com.sharely.share.data.repository.PartialTransferStore
import com.sharely.share.data.repository.PendingIncomingFile
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.data.repository.PrivateUpload
import com.sharely.share.data.repository.ResumeFile
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.repository.StagedSource
import com.sharely.share.data.repository.finishSha256
import com.sharely.share.data.repository.readTransferPrefix
import com.sharely.share.p2p.P2pProtocol.Control
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.PendingUpload
import com.sharely.share.server.TRANSFER_BUFFER_SIZE
import com.sharely.share.server.TransferStorage
import com.sharely.share.server.UploadSink
import com.sharely.share.server.ZipStreamer
import com.sharely.share.server.normalizedMimeType
import com.sharely.share.server.openSource
import com.sharely.share.server.safeFileName
import com.sharely.share.server.skipToByte
import com.sharely.share.server.streamBytes
import java.io.File
import java.io.InputStream
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.logging.Logger
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal interface P2pDataTransport {
    fun checkOpen() = Unit
    suspend fun send(frame: P2pProtocol.Frame)
    suspend fun receive(timeoutMillis: Long = P2pProtocol.STALL_MILLIS): P2pProtocol.Frame
}

/** Framing and storage are separate from WebRTC so the protocol can be exercised without Android JNI. */
internal class P2pTransferEngine(
    private val storage: TransferStorage,
    private val history: TransferDao,
    private val cacheDir: File,
    private val saver: IncomingFileSaver = IncomingFileSaver(storage),
    private val partials: PartialTransferStore = PartialTransferStore(cacheDir),
) {
    // A single engine serves all Online peers. Purge orphaned bundles only on its first send.
    private val outgoingWorkspace by lazy {
        File(cacheDir, "p2p_outgoing").also { workspace ->
            workspace.listFiles().orEmpty().filter { it.name.endsWith(".apks") }.forEach(::deleteTransferCache)
        }
    }

    /** One state per approved peer; reconnects reuse the measured snapshot and acknowledgements. */
    class SendResume(val senderId: String) : java.io.Closeable {
        internal var batch: List<PreparedFile>? = null
        internal val temporary = mutableListOf<File>()
        internal val logged = HashSet<Int>()
        internal var ready = false
        internal var delivered = false

        override fun close() = temporary.forEach(::deleteTransferCache)
    }

    class ReceiveResume(internal val scope: String) {
        internal var manifest: Control.Manifest? = null
        internal val files = linkedMapOf<Int, ResumeFile>()
        internal val completed = HashSet<Int>()
        internal var delivered = false
        val senderId get() = manifest?.resumeSenderId
    }

    fun discardResume(resume: ReceiveResume) {
        resume.files.forEach { (index, file) -> partials.discard(PartialChannel.ONLINE, resume.scope, index, file) }
    }

    suspend fun send(
        transport: P2pDataTransport,
        files: List<StagedFile>,
        senderDevice: String,
        receiverDevice: String,
        mode: ShareMode = ShareMode.FILES,
        voiceRecording: File? = null,
        resume: SendResume? = null,
        onProgress: (P2pTransferProgress) -> Unit,
    ) {
        when (mode) {
            ShareMode.FILES -> protocolCheck(voiceRecording == null && files.isNotEmpty())
            ShareMode.VIEW_ONCE -> protocolCheck(voiceRecording == null && files.isNotEmpty() && files.all { it.canShareViewOnce() })
            ShareMode.VOICE_NOTE -> protocolCheck(voiceRecording != null && files.isEmpty())
        }
        protocolCheck(resume == null || mode == ShareMode.FILES && isOnlineUid(resume.senderId))
        val workspace = outgoingWorkspace
        val temporary = resume?.temporary ?: mutableListOf()
        try {
            val buffer = ByteArray(P2pProtocol.CHUNK_BYTES)
            var total = 0L
            // The manifest and FILE_START require exact byte counts and hashes, including unknown-size Uris.
            val prepared = resume?.batch ?: if (voiceRecording != null) {
                val (size, hash) = measure(voiceRecording::inputStream, buffer, VOICE_NOTE_MAX_BYTES, transport::checkOpen)
                if (size == 0L) throw P2pException("The recording is empty", P2pFailure.FILE_UNAVAILABLE)
                listOf(PreparedFile(null, VOICE_NOTE_NAME, VOICE_NOTE_MIME, size, hash, null, voiceRecording::inputStream))
            } else files.map { file ->
                prepare(file, workspace, temporary, buffer, P2pProtocol.MAX_TOTAL_BYTES - total, transport::checkOpen).also {
                    total += it.size
                }
            }.also { if (resume != null) resume.batch = it }
            val manifest = Control.Manifest(senderDevice, prepared.size, prepared.sumOf(PreparedFile::size), mode, resume?.senderId)
            transport.sendControl(manifest)
            // Legacy peers don't understand these frame types. Never send private bytes without an explicit echo.
            if (mode != ShareMode.FILES && transport.receiveControl() != manifest) {
                throw P2pException("The receiver did not confirm temporary sharing", P2pFailure.PRIVATE_UNAVAILABLE)
            }
            if (resume != null) {
                protocolCheck(transport.receiveControl() == Control.ResumeReady)
                resume.ready = true
            }
            val progress = P2pProgressReporter(manifest, onProgress)
            for ((index, file) in prepared.withIndex()) {
                progress.begin(index, file.name)
                transport.sendControl(Control.FileStart(index, file.name, file.size, file.mimeType, file.hash, file.relativePath))
                val offset = if (resume == null) 0L else {
                    val reply = transport.receiveControl(P2pProtocol.PREPARATION_MILLIS) as? Control.FileResumeOffset
                        ?: throw P2pException("Missing the file checkpoint")
                    protocolCheck(reply.index == index && reply.offset in 0..file.size &&
                        (reply.offset == file.size || reply.offset % P2pProtocol.CHUNK_BYTES == 0L))
                    reply.offset
                }
                progress.resumed(offset)
                // The receiver verifies its cached prefix with the new bytes. Rereading that prefix
                // here would defeat seeking on a file-backed source.
                val verifier = if (offset == 0L) P2pFileVerifier(file.size, file.hash) else null
                if (offset < file.size || verifier != null) file.open().use { input ->
                    try { input.skipToByte(offset, buffer) } catch (_: IOException) { changedSource() }
                    var sent = offset
                    while (sent < file.size) {
                        currentCoroutineContext().ensureActive()
                        val count = minOf(buffer.size.toLong(), file.size - sent).toInt()
                        if (!input.readChunk(buffer, count)) changedSource()
                        verifier?.update(buffer, count)
                        transport.send(P2pProtocol.Frame(buffer.copyOf(count), binary = true))
                        progress.moved(count)
                        sent += count
                        if (sent < file.size && sent % P2pProtocol.MAX_BUFFERED_BYTES == 0L) {
                            protocolCheck(transport.receiveControl() == Control.WindowAck(index, sent))
                        }
                    }
                    if (input.read() != -1 || verifier?.verify(file.hash) == false) changedSource()
                }
                val end = Control.FileEnd(index, file.hash)
                transport.sendControl(end)
                // An echo means the peer verified and stored the file (or accepted it for private review).
                // Ordinary files may need a full disk copy after verification, even without resume.
                val replyTimeout = if (mode == ShareMode.FILES) P2pProtocol.PREPARATION_MILLIS else P2pProtocol.STALL_MILLIS
                protocolCheck(transport.receiveControl(replyTimeout) == end)
                if (mode == ShareMode.FILES && (resume == null || resume.logged.add(index))) withContext(NonCancellable) {
                    history.recordCompleted(listOf(TransferEntity(
                        fileName = file.name,
                        fileSize = file.size,
                        mimeType = file.mimeType,
                        direction = TransferEntity.DIRECTION_SENT,
                        uriString = checkNotNull(file.source).reference,
                        browserDevice = onlineDeviceLabel(receiverDevice),
                    )))
                }
                progress.verified()
            }
            transport.sendControl(Control.SessionComplete)
            protocolCheck(transport.receiveControl() == Control.SessionComplete)
            if (resume != null) {
                resume.delivered = true
                transport.sendControl(Control.SessionComplete) // Lets a receiver distinguish a lost receipt from a clean finish.
            }
        } finally {
            if (resume == null) temporary.forEach(::deleteTransferCache)
        }
    }

    suspend fun receive(
        transport: P2pDataTransport,
        senderDevice: String,
        review: PendingIncomingRepository.Session?,
        pendingFiles: List<PendingIncomingFile>,
        onIncoming: (IncomingReceipt) -> Unit = {},
        autoSave: Boolean = review == null,
        options: IncomingSaveOptions = IncomingSaveOptions(),
        privateMedia: PrivateMediaStore.Session? = null,
        resume: ReceiveResume? = null,
        onProgress: (P2pTransferProgress) -> Unit,
    ) {
        val manifest = transport.receiveControl(P2pProtocol.PREPARATION_MILLIS) as? Control.Manifest
            ?: throw P2pException("The transfer did not start with a manifest.")
        resume?.manifest?.let { protocolCheck(it == manifest) }
        if (manifest.mode != ShareMode.FILES) {
            if (privateMedia == null || !privateMedia.canReceive(manifest.mode, manifest.fileCount, manifest.totalBytes)) {
                throw P2pException("The temporary inbox is not available", P2pFailure.PRIVATE_UNAVAILABLE)
            }
            return receivePrivate(transport, manifest, p2pDeviceName(senderDevice), privateMedia, onProgress)
        }
        val resumable = if (manifest.resumeSenderId != null) {
            val state = resume ?: throw P2pException("The resume session is not available")
            state.manifest = manifest
            transport.sendControl(Control.ResumeReady)
            state
        } else null
        if (autoSave && !storage.canReceiveUploads()) {
            throw P2pException("Downloads write permission is missing", P2pFailure.STORAGE_PERMISSION)
        }
        var reviewSlots = FileQueueRepository.MAX_FILES - pendingFiles.size
        var reviewBytes = P2pProtocol.MAX_TOTAL_BYTES - pendingFiles.sumOf(PendingIncomingFile::fileSize)
        val completed = resumable?.completed.orEmpty()
        val completedBytes = completed.sumOf { checkNotNull(resumable?.files?.get(it)).size }
        if (!autoSave && (manifest.fileCount - completed.size > reviewSlots || manifest.totalBytes - completedBytes > reviewBytes)) {
            throw P2pException("The review inbox is full", P2pFailure.REVIEW_PENDING)
        }
        var verifiedBytes = 0L
        var savedReceipt: IncomingReceipt? = null
        var pendingReceipt: IncomingReceipt? = null
        val senderLabel = onlineDeviceLabel(senderDevice)
        val progress = P2pProgressReporter(manifest, onProgress)
        try {
            repeat(manifest.fileCount) { index ->
                val start = transport.receiveControl() as? Control.FileStart
                    ?: throw P2pException("The other device did not send a file header.")
                val remaining = manifest.totalBytes - verifiedBytes
                protocolCheck(start.index == index && start.size <= remaining && (index != manifest.fileCount - 1 || start.size == remaining))
                val name = safeFileName(start.name)
                progress.begin(index, name)
                receiveFile(transport, start, name, senderLabel, review, autoSave, options, progress, resumable, canReviewDuplicate = {
                    review != null && reviewSlots > 0 && start.size <= reviewBytes
                }) { saved ->
                    fun append(receipt: IncomingReceipt?) =
                        receipt?.let { it.copy(fileCount = it.fileCount + 1, totalBytes = it.totalBytes + start.size) }
                            ?: IncomingReceipt(senderLabel, saved?.fileName ?: name, 1, start.size, saved, IncomingSource.ONLINE)
                    if (saved != null) savedReceipt = append(savedReceipt) else {
                        pendingReceipt = append(pendingReceipt)
                        reviewSlots--
                        reviewBytes -= start.size
                    }
                }
                progress.verified()
                verifiedBytes += start.size
            }
            protocolCheck(verifiedBytes == manifest.totalBytes && transport.receiveControl() == Control.SessionComplete)
            if (resumable != null) resumable.delivered = true
            transport.sendControl(Control.SessionComplete)
            if (resumable != null) protocolCheck(transport.receiveControl() == Control.SessionComplete)
        } finally {
            // A disconnect can leave earlier verified files saved or ready for review.
            (savedReceipt ?: pendingReceipt)?.let(onIncoming)
        }
    }

    private suspend fun receivePrivate(
        transport: P2pDataTransport, manifest: Control.Manifest, sender: String, media: PrivateMediaStore.Session,
        onProgress: (P2pTransferProgress) -> Unit,
    ) {
        val staged = ArrayList<PrivateUpload.Completed>()
        val progress = P2pProgressReporter(manifest, onProgress)
        var remaining = manifest.totalBytes
        var committed = false
        try {
            transport.sendControl(manifest)
            repeat(manifest.fileCount) { index ->
                val start = transport.receiveControl() as? Control.FileStart ?: throw P2pException("Missing temporary file header")
                protocolCheck(start.index == index && start.size <= remaining && (index != manifest.fileCount - 1 || start.size == remaining))
                val name = if (manifest.mode == ShareMode.VOICE_NOTE) VOICE_NOTE_NAME else safeFileName(start.name)
                val mime = normalizedMimeType(start.mimeType)
                protocolCheck(if (manifest.mode == ShareMode.VOICE_NOTE) mime == VOICE_NOTE_MIME else isProtectedPreviewMime(mime))
                progress.begin(index, name)
                val destination = media.prepare(manifest.mode)
                staged.add(PrivateUpload.Completed(destination, name, mime, sender))
                transport.sendControl(receiveVerifiedBytes(transport, start, destination::openOutputStream, progress))
                remaining -= start.size
                progress.verified()
            }
            protocolCheck(remaining == 0L && transport.receiveControl() == Control.SessionComplete)
            currentCoroutineContext().ensureActive()
            media.commit(staged)
            committed = true
            transport.sendControl(Control.SessionComplete)
        } finally {
            if (!committed) staged.forEach { it.upload.discard() }
        }
    }

    private suspend fun receiveFile(
        transport: P2pDataTransport,
        start: Control.FileStart,
        name: String,
        senderLabel: String,
        review: PendingIncomingRepository.Session?,
        autoSave: Boolean,
        options: IncomingSaveOptions,
        progress: P2pProgressReporter,
        resume: ReceiveResume?,
        canReviewDuplicate: () -> Boolean,
        onAccepted: (TransferEntity?) -> Unit,
    ) {
        val mime = if (name.endsWith(".apk", true)) APK_MIME_TYPE else normalizedMimeType(start.mimeType)
        val file = ResumeFile(name, mime, start.size, start.sha256, start.relativePath)
        if (resume != null) {
            val prior = resume.files.putIfAbsent(start.index, file)
            protocolCheck(prior == null || prior == file)
            if (start.index in resume.completed) {
                // A previous socket may have lost the acknowledgement after the file was accepted.
                val end = Control.FileEnd(start.index, start.sha256)
                progress.resumed(start.size)
                transport.sendControl(Control.FileResumeOffset(start.index, start.size))
                protocolCheck(transport.receiveControl() == end)
                transport.sendControl(end)
                return
            }
        }
        val target = incomingTarget(name, mime, start.relativePath, options.autoSort)
        val knownDuplicate = autoSave && options.duplicateShield && review != null && saver.findDuplicate(target, start.size) != null
        if (knownDuplicate && !canReviewDuplicate()) throw P2pException("The review inbox is full", P2pFailure.REVIEW_PENDING)
        fun prepareDestination() = if (autoSave && !knownDuplicate) saver.prepare(target) else checkNotNull(review).prepareUpload(name)
        fun enqueue(cached: CachedIncomingUpload, conflict: IncomingConflict? = null) {
            checkNotNull(review).enqueue(listOf(PendingIncomingFile(
                id = cached.id, fileName = name, fileSize = start.size, mimeType = mime,
                senderDevice = senderLabel, tempFile = cached.file, timestamp = System.currentTimeMillis(),
                relativePath = start.relativePath, conflict = conflict,
            )))
        }
        val partial = resume?.let { partials.open(PartialChannel.ONLINE, it.scope, start.index, file, P2pProtocol.CHUNK_BYTES) }
        // Older senders don't negotiate offsets, but their bytes must still verify before we open Downloads.
        val staging = partial ?: if (autoSave && !knownDuplicate) partials.openTemporary(PartialChannel.ONLINE, file) else null
        fun accept(entry: TransferEntity?) {
            resume?.completed?.add(start.index)
            partial?.discard()
            onAccepted(entry)
        }
        var preparedDestination: UploadSink? = null
        var kept = false
        try {
            val original = if (staging == null) prepareDestination().also { preparedDestination = it } else null
            val end = receiveVerifiedBytes(transport, start, { staging?.append() ?: checkNotNull(original).openOutputStream() }, progress, partial)
            currentCoroutineContext().ensureActive()
            val destination = original ?: prepareDestination().also { preparedDestination = it }
            if (staging != null) staging.openInputStream().use { input ->
                destination.openOutputStream().use { output -> streamBytes(input, output, ByteArray(TRANSFER_BUFFER_SIZE), start.size) }
            }
            currentCoroutineContext().ensureActive()
            when (destination) {
                is PendingUpload -> when (val result = saver.publish(destination, target, start.size, options.duplicateShield)) {
                    is IncomingPublication.Saved -> {
                        kept = true
                        val entry = TransferEntity(
                            fileName = result.download.fileName, fileSize = start.size, mimeType = mime,
                            direction = TransferEntity.DIRECTION_RECEIVED, uriString = result.download.uriString,
                            browserDevice = senderLabel,
                        )
                        withContext(NonCancellable) {
                            accept(entry)
                            history.recordCompleted(listOf(entry))
                        }
                    }
                    is IncomingPublication.Duplicate -> {
                        if (!canReviewDuplicate()) throw P2pException("The review inbox is full", P2pFailure.REVIEW_PENDING)
                        val cached = saver.cacheDuplicate(destination, checkNotNull(review), name, start.size, ByteArray(TRANSFER_BUFFER_SIZE))
                        try {
                            currentCoroutineContext().ensureActive()
                            destination.discard()
                            enqueue(cached, IncomingConflict(target, result.existing, autoSave = true))
                            kept = true
                        } finally {
                            if (!kept) cached.discard()
                        }
                        accept(null)
                    }
                }
                is CachedIncomingUpload -> {
                    val conflict = if (knownDuplicate) {
                        saver.findDuplicate(target, start.size)?.let { IncomingConflict(target, it, autoSave = true) }
                    } else null
                    enqueue(destination, conflict)
                    kept = true
                    accept(null)
                }
                else -> error("Unknown incoming destination")
            }
            transport.sendControl(end)
        } catch (error: P2pException) {
            if (error !is OnlineConnectionLost && error !is TransientOnlineException) partial?.discard()
            throw error
        } finally {
            try {
                staging?.close()
            } finally {
                if (!kept) runCatching { preparedDestination?.discard() }.onFailure { log.warning("Could not discard an online download") }
            }
        }
    }

    private suspend fun receiveVerifiedBytes(
        transport: P2pDataTransport, start: Control.FileStart, openOutput: () -> OutputStream, progress: P2pProgressReporter,
        partial: PartialTransferStore.Lease? = null,
    ): Control.FileEnd {
        val verifier = P2pFileVerifier(start.size, start.sha256)
        var received = partial?.offset ?: 0L
        if (partial != null) {
            if (received > 0L) {
                progress.resumed(received)
                val buffer = ByteArray(P2pProtocol.CHUNK_BYTES)
                partial.openInputStream().use { input ->
                    input.readTransferPrefix(received, buffer) { count -> verifier.update(buffer, count) }
                }
            }
            transport.sendControl(Control.FileResumeOffset(start.index, received))
        }
        openOutput().use { output ->
            var waitMillis = if (received > 0L) P2pProtocol.PREPARATION_MILLIS else P2pProtocol.STALL_MILLIS
            while (received < start.size) {
                currentCoroutineContext().ensureActive()
                // After a resume, pipe-backed content providers may need time to read past the prefix.
                val frame = transport.receive(waitMillis)
                waitMillis = P2pProtocol.STALL_MILLIS
                val count = minOf(P2pProtocol.CHUNK_BYTES.toLong(), start.size - received).toInt()
                protocolCheck(frame.binary && frame.bytes.size == count)
                verifier.update(frame.bytes)
                output.write(frame.bytes)
                progress.moved(count)
                received += count
                partial?.checkpoint(received)
                if (received < start.size && received % P2pProtocol.MAX_BUFFERED_BYTES == 0L) {
                    transport.sendControl(Control.WindowAck(start.index, received))
                }
            }
        }
        val end = transport.receiveControl() as? Control.FileEnd
        if (end == null || end.index != start.index || !verifier.verify(end.sha256)) {
            throw P2pException("Received file failed verification", P2pFailure.FILE_NOT_VERIFIED)
        }
        return end
    }

    private suspend fun prepare(
        file: StagedFile,
        workspace: File,
        temporary: MutableList<File>,
        buffer: ByteArray,
        limit: Long,
        checkOpen: () -> Unit,
    ): PreparedFile {
        checkOpen()
        val source = file.source as? ApkSource
        if (source != null && !source.isReadable()) throw P2pException("An installed app is no longer available", P2pFailure.FILE_UNAVAILABLE)
        val name = safeFileName(file.name)
        val mime = normalizedMimeType(file.mimeType)
        if (source != null && source.splitApks.isNotEmpty()) {
            val digest = MessageDigest.getInstance("SHA-256")
            if (!workspace.isDirectory && !workspace.mkdirs() && !workspace.isDirectory) {
                throw P2pException("Could not open the outgoing file cache", P2pFailure.STORAGE_UNAVAILABLE)
            }
            val bundle = File.createTempFile("split-", ".apks", workspace).also(temporary::add)
            val sending = currentCoroutineContext()
            val size = bundle.outputStream().use { output ->
                val counted = BoundedDigestOutput(output, digest, limit)
                ZipStreamer.writeApks(counted, source, buffer) {
                    sending.ensureActive()
                    checkOpen()
                }
                counted.size
            }
            return PreparedFile(file.source, name, mime, size, digest.finishSha256(), file.relativePath, bundle::inputStream)
        }
        val open = { storage.openSource(file) }
        val (count, hash) = measure(open, buffer, limit, checkOpen)
        return PreparedFile(file.source, name, mime, count, hash, file.relativePath, open)
    }

    private suspend fun measure(open: () -> InputStream, buffer: ByteArray, limit: Long, checkOpen: () -> Unit): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        val count = open().use { input ->
            var bytes = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                checkOpen()
                var read = input.read(buffer)
                if (read == 0) {
                    val next = input.read()
                    if (next < 0) break
                    buffer[0] = next.toByte()
                    read = 1
                }
                if (read < 0) break
                bytes = checkedTotal(bytes, read, limit)
                digest.update(buffer, 0, read)
            }
            bytes
        }
        return count to digest.finishSha256()
    }

    internal data class PreparedFile(
        val source: StagedSource?,
        val name: String,
        val mimeType: String,
        val size: Long,
        val hash: String,
        val relativePath: String?,
        val open: () -> InputStream,
    )
}

private class BoundedDigestOutput(private val output: OutputStream, private val digest: MessageDigest, private val limit: Long) : OutputStream() {
    var size = 0L
        private set

    override fun write(data: ByteArray, offset: Int, count: Int) {
        size = checkedTotal(size, count, limit)
        output.write(data, offset, count)
        digest.update(data, offset, count)
    }

    override fun write(value: Int) = write(byteArrayOf(value.toByte()))
}

private fun checkedTotal(size: Long, count: Int, limit: Long): Long {
    if (count > limit - size) throw P2pException("Online batch exceeded its size limit", P2pFailure.BATCH_TOO_LARGE)
    return size + count
}

private fun InputStream.readChunk(buffer: ByteArray, count: Int): Boolean {
    var offset = 0
    while (offset < count) {
        val read = read(buffer, offset, count - offset)
        if (read < 0) return false
        if (read == 0) {
            val next = read()
            if (next < 0) return false
            buffer[offset++] = next.toByte()
        } else offset += read
    }
    return true
}

private suspend fun P2pDataTransport.sendControl(control: Control) = send(P2pProtocol.encode(control))
private suspend fun P2pDataTransport.receiveControl(timeout: Long = P2pProtocol.STALL_MILLIS) = P2pProtocol.decode(receive(timeout))
private fun changedSource(): Nothing = throw P2pException("Source changed during transfer", P2pFailure.FILE_CHANGED)

private val log = Logger.getLogger("ShareLyOnlineTransfer")
private fun deleteTransferCache(file: File) {
    if (!file.delete() && file.exists()) log.warning("Could not remove a cached split bundle")
}

private class P2pProgressReporter(private val manifest: Control.Manifest, private val update: (P2pTransferProgress) -> Unit) {
    private var fileIndex = 0
    private var fileName: String? = null
    private var bytes = 0L
    private var verified = 0
    private var measuredAt = System.nanoTime()
    private var measuredBytes = 0L
    private var speed = 0.0

    fun begin(index: Int, name: String) {
        fileIndex = index + 1
        fileName = name
        emit(force = true)
    }

    fun moved(count: Int) {
        bytes += count
        emit(force = false)
    }

    fun resumed(offset: Long) {
        if (offset == 0L) return
        bytes += offset
        measuredBytes = bytes
        measuredAt = System.nanoTime()
        speed = 0.0
        emit(force = true)
    }

    fun verified() {
        verified++
        emit(force = true)
    }

    private fun emit(force: Boolean) {
        val now = System.nanoTime()
        val elapsed = now - measuredAt
        if (elapsed >= 250_000_000) {
            speed = (bytes - measuredBytes) * 1_000.0 / elapsed // MB/s (decimal), time in nanoseconds.
            measuredBytes = bytes
            measuredAt = now
        } else if (!force) return
        update(P2pTransferProgress(fileName, fileIndex, manifest.fileCount, verified, bytes, manifest.totalBytes, speed))
    }
}
