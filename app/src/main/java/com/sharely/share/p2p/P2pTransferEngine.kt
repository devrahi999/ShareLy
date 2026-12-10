package com.sharely.share.p2p

import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.db.recordCompleted
import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.CachedIncomingUpload
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.PendingIncomingFile
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.repository.StagedSource
import com.sharely.share.p2p.P2pProtocol.Control
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.PendingUpload
import com.sharely.share.server.TransferStorage
import com.sharely.share.server.ZipStreamer
import com.sharely.share.server.normalizedMimeType
import com.sharely.share.server.openSource
import com.sharely.share.server.safeFileName
import java.io.File
import java.io.InputStream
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
) {
    // A single engine serves all Online peers. Purge orphaned bundles only on its first send.
    private val outgoingWorkspace by lazy {
        File(cacheDir, "p2p_outgoing").also { workspace ->
            workspace.listFiles().orEmpty().filter { it.name.endsWith(".apks") }.forEach(::deleteTransferCache)
        }
    }

    suspend fun send(
        transport: P2pDataTransport,
        files: List<StagedFile>,
        senderDevice: String,
        receiverDevice: String,
        onProgress: (P2pTransferProgress) -> Unit,
    ) {
        val workspace = outgoingWorkspace
        val temporary = mutableListOf<File>()
        try {
            val buffer = ByteArray(P2pProtocol.CHUNK_BYTES)
            var total = 0L
            // The manifest and FILE_START require exact byte counts and hashes, including unknown-size Uris.
            val prepared = files.map { file ->
                prepare(file, workspace, temporary, buffer, P2pProtocol.MAX_TOTAL_BYTES - total, transport::checkOpen).also {
                    total += it.size
                }
            }
            val manifest = Control.Manifest(senderDevice, prepared.size, total)
            transport.sendControl(manifest)
            val progress = P2pProgressReporter(manifest, onProgress)
            for ((index, file) in prepared.withIndex()) {
                progress.begin(index, file.name)
                transport.sendControl(Control.FileStart(index, file.name, file.size, file.mimeType, file.hash))
                val verifier = P2pFileVerifier(file.size, file.hash)
                file.open().use { input ->
                    var sent = 0L
                    while (sent < file.size) {
                        currentCoroutineContext().ensureActive()
                        val count = minOf(buffer.size.toLong(), file.size - sent).toInt()
                        if (!input.readChunk(buffer, count)) changedSource()
                        verifier.update(buffer, count)
                        transport.send(P2pProtocol.Frame(buffer.copyOf(count), binary = true))
                        progress.moved(count)
                        sent += count
                        if (sent < file.size && sent % P2pProtocol.MAX_BUFFERED_BYTES == 0L) {
                            protocolCheck(transport.receiveControl() == Control.WindowAck(index, sent))
                        }
                    }
                    if (input.read() != -1 || !verifier.verify(file.hash)) changedSource()
                }
                val end = Control.FileEnd(index, file.hash)
                transport.sendControl(end)
                // An echo means the peer verified and stored the file (or accepted it for private review).
                protocolCheck(transport.receiveControl() == end)
                withContext(NonCancellable) {
                    history.recordCompleted(listOf(TransferEntity(
                        fileName = file.name,
                        fileSize = file.size,
                        mimeType = file.mimeType,
                        direction = TransferEntity.DIRECTION_SENT,
                        uriString = file.source.reference,
                        browserDevice = onlineDeviceLabel(receiverDevice),
                    )))
                }
                progress.verified()
            }
            transport.sendControl(Control.SessionComplete)
            protocolCheck(transport.receiveControl() == Control.SessionComplete)
        } finally {
            temporary.forEach(::deleteTransferCache)
        }
    }

    suspend fun receive(
        transport: P2pDataTransport,
        senderDevice: String,
        review: PendingIncomingRepository.Session?,
        pendingFiles: List<PendingIncomingFile>,
        onIncoming: (IncomingReceipt) -> Unit = {},
        onProgress: (P2pTransferProgress) -> Unit,
    ) {
        if (review == null && !storage.canReceiveUploads()) {
            throw P2pException("Downloads write permission is missing", P2pFailure.STORAGE_PERMISSION)
        }
        val manifest = transport.receiveControl(P2pProtocol.PREPARATION_MILLIS) as? Control.Manifest
            ?: throw P2pException("The transfer did not start with a manifest.")
        if (review != null && (manifest.fileCount > FileQueueRepository.MAX_FILES - pendingFiles.size ||
                manifest.totalBytes > P2pProtocol.MAX_TOTAL_BYTES - pendingFiles.sumOf(PendingIncomingFile::fileSize))) {
            throw P2pException("The review inbox is full", P2pFailure.REVIEW_PENDING)
        }
        var verifiedBytes = 0L
        var receipt: IncomingReceipt? = null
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
                receiveFile(transport, start, name, senderLabel, review, progress) { saved ->
                    receipt = receipt?.let { it.copy(fileCount = it.fileCount + 1, totalBytes = it.totalBytes + start.size) }
                        ?: IncomingReceipt(senderLabel, saved?.fileName ?: name, 1, start.size, saved, IncomingSource.ONLINE)
                }
                progress.verified()
                verifiedBytes += start.size
            }
            protocolCheck(verifiedBytes == manifest.totalBytes && transport.receiveControl() == Control.SessionComplete)
            transport.sendControl(Control.SessionComplete)
        } finally {
            // A disconnect can leave earlier verified files saved or ready for review.
            receipt?.let(onIncoming)
        }
    }

    private suspend fun receiveFile(
        transport: P2pDataTransport,
        start: Control.FileStart,
        name: String,
        senderLabel: String,
        review: PendingIncomingRepository.Session?,
        progress: P2pProgressReporter,
        onAccepted: (TransferEntity?) -> Unit,
    ) {
        val mime = if (name.endsWith(".apk", true)) APK_MIME_TYPE else normalizedMimeType(start.mimeType)
        val destination = review?.prepareUpload(name) ?: storage.prepareUpload(name, mime)
        var kept = false
        try {
            val verifier = P2pFileVerifier(start.size, start.sha256)
            destination.openOutputStream().use { output ->
                var received = 0L
                while (received < start.size) {
                    currentCoroutineContext().ensureActive()
                    val frame = transport.receive()
                    val count = minOf(P2pProtocol.CHUNK_BYTES.toLong(), start.size - received).toInt()
                    protocolCheck(frame.binary && frame.bytes.size == count)
                    verifier.update(frame.bytes)
                    output.write(frame.bytes)
                    progress.moved(count)
                    received += count
                    if (received < start.size && received % P2pProtocol.MAX_BUFFERED_BYTES == 0L) {
                        transport.sendControl(Control.WindowAck(start.index, received))
                    }
                }
            }
            val end = transport.receiveControl() as? Control.FileEnd
            if (end == null || end.index != start.index || !verifier.verify(end.sha256)) {
                throw P2pException("Received file failed verification", P2pFailure.FILE_NOT_VERIFIED)
            }
            currentCoroutineContext().ensureActive()
            when (destination) {
                is PendingUpload -> {
                    val saved = destination.publish()
                    kept = true
                    val entry = TransferEntity(
                        fileName = saved.fileName,
                        fileSize = start.size,
                        mimeType = mime,
                        direction = TransferEntity.DIRECTION_RECEIVED,
                        uriString = saved.uriString,
                        browserDevice = senderLabel,
                    )
                    withContext(NonCancellable) {
                        history.recordCompleted(listOf(entry))
                        onAccepted(entry)
                    }
                }
                is CachedIncomingUpload -> {
                    checkNotNull(review).enqueue(listOf(PendingIncomingFile(
                        id = destination.id, fileName = name, fileSize = start.size, mimeType = mime,
                        senderDevice = senderLabel, tempFile = destination.file, timestamp = System.currentTimeMillis(),
                    )))
                    kept = true
                    onAccepted(null)
                }
                else -> error("Unknown incoming destination")
            }
            transport.sendControl(end)
        } finally {
            if (!kept) runCatching { destination.discard() }.onFailure { log.warning("Could not discard an online download") }
        }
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
        val digest = MessageDigest.getInstance("SHA-256")
        val source = file.source as? ApkSource
        if (source != null && !source.isReadable()) throw P2pException("An installed app is no longer available", P2pFailure.FILE_UNAVAILABLE)
        val name = safeFileName(file.name)
        val mime = normalizedMimeType(file.mimeType)
        if (source != null && source.splitApks.isNotEmpty()) {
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
            return PreparedFile(file.source, name, mime, size, digest.finishSha256(), bundle::inputStream)
        }
        val count = storage.openSource(file).use { input ->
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
        return PreparedFile(file.source, name, mime, count, digest.finishSha256()) { storage.openSource(file) }
    }

    private data class PreparedFile(
        val source: StagedSource,
        val name: String,
        val mimeType: String,
        val size: Long,
        val hash: String,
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
