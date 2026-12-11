package com.sharely.share.nearby

import androidx.annotation.MainThread
import com.sharely.share.data.ShareMode
import com.sharely.share.data.VOICE_NOTE_MAX_BYTES
import com.sharely.share.data.VOICE_NOTE_MIME
import com.sharely.share.data.VOICE_NOTE_NAME
import com.sharely.share.data.canShareViewOnce
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.db.recordCompleted
import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.ResumeFile
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.repository.deletePrivateMedia
import com.sharely.share.data.repository.finishSha256
import com.sharely.share.data.repository.resumeIdentity
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.LanAddress
import com.sharely.share.server.LocalIdleTracker
import com.sharely.share.server.MAX_UPLOAD_BYTES
import com.sharely.share.server.MAX_UPLOAD_FILES
import com.sharely.share.server.RELATIVE_PATH_HEADER
import com.sharely.share.server.ResumeManifest
import com.sharely.share.server.TRANSFER_BUFFER_SIZE
import com.sharely.share.server.TransferDirection
import com.sharely.share.server.TransferProgress
import com.sharely.share.server.TransferStorage
import com.sharely.share.server.UPLOAD_CHECKPOINT_PATH
import com.sharely.share.server.UPLOAD_PATH
import com.sharely.share.server.ZipStreamer
import com.sharely.share.server.encodeFolderHeader
import com.sharely.share.server.normalizedMimeType
import com.sharely.share.server.openSource
import com.sharely.share.server.safeFileName
import com.sharely.share.server.safeRelativeDirectory
import com.sharely.share.server.skipToByte
import com.sharely.share.server.streamBytes
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

internal enum class NearbyPhase(val running: Boolean = false) {
    PREPARING(true), WAITING(true), SENDING(true), RECONNECTING(true), DELIVERED, REVIEW, DECLINED, EXPIRED, BUSY, UNAVAILABLE, TOO_LARGE, STORAGE, FAILED, CANCELED,
    PRIVATE_UNSUPPORTED,
}

internal data class NearbySendState(val peer: NearbyPeer, val phase: NearbyPhase)

/** Owned by the Local foreground session, so leaving the activity does not interrupt an accepted batch. */
internal class NearbyTransferClient(
    private val scope: CoroutineScope,
    private val lan: LanAddress,
    private val port: Int,
    private val model: String,
    private val storage: TransferStorage,
    private val progress: TransferProgress,
    private val history: TransferDao?,
    private val cache: File,
    private val idleActivity: LocalIdleTracker = LocalIdleTracker(),
) {
    private val _state = MutableStateFlow<NearbySendState?>(null)
    val state = _state.asStateFlow()
    private var sending: Job? = null

    @MainThread
    fun start(peer: NearbyPeer, files: List<StagedFile>, viewOnce: Boolean = false): Boolean {
        if (files.isEmpty() || (viewOnce && files.any { !it.canShareViewOnce() })) return false
        val snapshot = files.toList()
        return launchSend(peer) { sendBatch(peer, snapshot, viewOnce, it) } != null
    }

    /** The local foreground sender takes ownership of the recording only after a successful start. */
    @MainThread
    fun startVoice(peer: NearbyPeer, file: File): Boolean =
        launchSend(peer) { sendVoice(peer, file, it) }?.let { job ->
            job.invokeOnCompletion { deletePrivateMedia(file) }
            true
        } ?: false

    private fun launchSend(peer: NearbyPeer, send: suspend ((NearbyPhase) -> Unit) -> NearbyPhase): Job? {
        if (!scope.isActive || sending?.isCompleted == false || !lan.canReachPeer(peer.address) || peer.port !in 1024..65535) return null
        // Long file preparation and reconnect delays count too, not just the chunks shown in progress.
        val activity = idleActivity.beginTransfer() ?: return null
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                _state.value = NearbySendState(peer, NearbyPhase.PREPARING)
                val result = send { _state.value = NearbySendState(peer, it) }
                _state.value = NearbySendState(peer, result)
            } catch (canceled: CancellationException) {
                _state.value = NearbySendState(peer, NearbyPhase.CANCELED)
                throw canceled
            } catch (_: Exception) {
                _state.value = NearbySendState(peer, NearbyPhase.FAILED)
            }
        }
        job.invokeOnCompletion { activity.close() } // Also handles cancellation before the job starts.
        sending = job
        job.start()
        return job
    }

    @MainThread
    fun cancel() { sending?.cancel() }

    @MainThread
    suspend fun awaitStopped() { sending?.join() }

    internal suspend fun sendBatch(
        peer: NearbyPeer, files: List<StagedFile>, viewOnce: Boolean = false, onPhase: (NearbyPhase) -> Unit,
    ): NearbyPhase = withContext(Dispatchers.IO) {
        if (files.size !in 1..MAX_UPLOAD_FILES) return@withContext NearbyPhase.TOO_LARGE
        if (viewOnce && files.any { !it.canShareViewOnce() }) return@withContext NearbyPhase.PRIVATE_UNSUPPORTED
        val temporary = mutableListOf<File>()
        try {
            val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
            var total = 0L
            val batch = files.map { file ->
                ensureActive()
                prepare(file, MAX_UPLOAD_BYTES - total, buffer, temporary, resumable = !viewOnce).also { total += it.size }
            }
            transmit(peer, batch, total, if (viewOnce) ShareMode.VIEW_ONCE else ShareMode.FILES, buffer, onPhase)
        } catch (_: BatchTooLarge) {
            NearbyPhase.TOO_LARGE
        } finally {
            temporary.forEach(::deletePrivateMedia)
        }
    }

    internal suspend fun sendVoice(peer: NearbyPeer, file: File, onPhase: (NearbyPhase) -> Unit): NearbyPhase = withContext(Dispatchers.IO) {
        val size = file.length()
        if (size !in 1..VOICE_NOTE_MAX_BYTES) return@withContext NearbyPhase.FAILED
        transmit(peer, listOf(Part(null, VOICE_NOTE_NAME, VOICE_NOTE_MIME, size, file::inputStream)),
            size, ShareMode.VOICE_NOTE, ByteArray(TRANSFER_BUFFER_SIZE), onPhase)
    }

    private suspend fun transmit(
        peer: NearbyPeer, batch: List<Part>, total: Long, mode: ShareMode, buffer: ByteArray, onPhase: (NearbyPhase) -> Unit,
    ): NearbyPhase {
        val manifest = if (mode == ShareMode.FILES) ResumeManifest(batch.map { part ->
            ResumeFile(part.name, part.mime, part.size, checkNotNull(part.sha256), safeRelativeDirectory(part.source?.relativePath))
        }) else null
        val resume = manifest?.let {
            // Draft IDs are random and stay fixed when the same selection is retried after restarting Local.
            val draftKey = resumeIdentity(*batch.map { part -> checkNotNull(part.source).id }.toTypedArray())
            NearbyResume(draftKey, UUID.randomUUID().toString(), it.fingerprint)
        }
        val offer = NearbyOffer(model, lan.host, port, batch.size, total, mode, resume).toJson().toString().encodeToByteArray()
        var resuming = false
        for (attempt in 0..RETRY_DELAYS.size) {
            if (attempt == 0) onPhase(NearbyPhase.WAITING) else {
                onPhase(NearbyPhase.RECONNECTING)
                delay(RETRY_DELAYS[attempt - 1])
            }
            val pair = try {
                NearbyHttp.post(lan, peer, NEARBY_PAIR_PATH, "application/json", offer.size.toLong(), (NEARBY_APPROVAL_MS + 6000).toInt()) { output, _ ->
                    output.write(offer)
                }
            } catch (error: IOException) {
                if (resuming && attempt < RETRY_DELAYS.size) continue
                throw error
            }
            if (pair.status != 200) {
                if (resuming && pair.status == 503 && attempt < RETRY_DELAYS.size) continue
                return pair.failure()
            }
            if (mode != ShareMode.FILES && pair.body?.field("mode")?.takeIf(JsonPrimitive::isString)?.content != mode.name) {
                return NearbyPhase.PRIVATE_UNSUPPORTED // Never upload private bytes to an older (ordinary-save) receiver.
            }
            val token = canonicalUuid(pair.body?.field("pairToken")?.takeIf(JsonPrimitive::isString)?.content) ?: return NearbyPhase.FAILED
            if (resume == null || pair.body?.field("resume")?.booleanOrNull != true) {
                if (resuming) return NearbyPhase.FAILED // Never restart from zero on an ambiguous retry.
                onPhase(NearbyPhase.SENDING)
                val reply = transmitMultipart(peer, batch, total, buffer, token)
                return if (reply.status == 201) delivered(reply.body, batch, peer, mode) else reply.failure()
            }
            resuming = true
            onPhase(NearbyPhase.SENDING)
            val reply = try {
                transmitSuffixes(peer, batch, buffer, token, resume, manifest)
            } catch (error: IOException) {
                if (attempt < RETRY_DELAYS.size) continue
                throw error
            }
            if (reply.status == 201) return delivered(reply.body, batch, peer, mode)
            if (reply.status !in listOf(401, 408, 409, 503) || attempt == RETRY_DELAYS.size) {
                return if (reply.status == 408 || reply.status == 409) NearbyPhase.FAILED else reply.failure()
            }
        }
        return NearbyPhase.FAILED
    }

    private suspend fun transmitSuffixes(
        peer: NearbyPeer, batch: List<Part>, buffer: ByteArray, token: String, resume: NearbyResume, manifest: ResumeManifest,
    ): NearbyReply {
        val json = manifest.toJson().toString().encodeToByteArray()
        val checkpoint = NearbyHttp.post(lan, peer, UPLOAD_CHECKPOINT_PATH, "application/json", json.size.toLong(), 10_000, token, resume.attempt) { output, _ ->
            output.write(json)
        }
        if (checkpoint.status != 200) return checkpoint
        (checkpoint.body?.get("receipt") as? JsonObject)?.let { return NearbyReply(201, it) }
        val offsets = (checkpoint.body?.get("offsets") as? JsonArray)?.takeIf { it.size == batch.size }?.mapIndexed { index, field ->
            (field as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)?.longOrNull?.takeIf { it in 0..batch[index].size }
                ?: throw IOException("Invalid Nearby offset")
        } ?: throw IOException("Missing Nearby checkpoints")
        val sent = offsets.sum()
        return progress.track(TransferDirection.DOWNLOAD, manifest.totalBytes, peer.deviceName, nearby = true, startingAt = sent) { transfer ->
            NearbyHttp.post(lan, peer, UPLOAD_PATH, "application/octet-stream", manifest.totalBytes - sent, 180_000, token, resume.attempt, sent) { output, touch ->
                for ((index, part) in batch.withIndex()) {
                    val offset = offsets[index]
                    if (offset == part.size) continue
                    part.open().use { input ->
                        input.skipToByte(offset, buffer)
                        streamBytes(input, output, buffer, part.size - offset) { count -> transfer.addBytes(count); touch() }
                    }
                }
            }
        }
    }

    private suspend fun transmitMultipart(peer: NearbyPeer, batch: List<Part>, total: Long, buffer: ByteArray, token: String): NearbyReply {
        val boundary = "ShareLy${UUID.randomUUID().toString().replace("-", "")}"
        val headers = batch.map { part ->
            buildString {
                append("--$boundary\r\nContent-Disposition: form-data; name=\"files\"; filename=\"${part.name}\"\r\n")
                append("Content-Type: ${part.mime}\r\n")
                safeRelativeDirectory(part.source?.relativePath)?.let { append("$RELATIVE_PATH_HEADER: ${encodeFolderHeader(it)}\r\n") }
                append("\r\n")
            }.encodeToByteArray()
        }
        val suffix = "--$boundary--\r\n".encodeToByteArray()
        val length = total + headers.sumOf { it.size + 2L } + suffix.size
        return progress.track(TransferDirection.DOWNLOAD, total, peer.deviceName, nearby = true) { transfer ->
            NearbyHttp.post(lan, peer, UPLOAD_PATH, "multipart/form-data; boundary=$boundary", length, 45_000, token) { output, touch ->
                for ((index, part) in batch.withIndex()) {
                    output.write(headers[index])
                    part.open().use { input -> streamBytes(input, output, buffer, part.size) { count -> transfer.addBytes(count); touch() } }
                    output.write(CRLF)
                }
                output.write(suffix)
            }
        }
    }

    private suspend fun delivered(reply: JsonObject?, batch: List<Part>, peer: NearbyPeer, mode: ShareMode): NearbyPhase {
        if (reply?.field("count")?.intOrNull != batch.size) return NearbyPhase.FAILED
        if (mode == ShareMode.FILES) withContext(NonCancellable) {
            val now = System.currentTimeMillis()
            history?.recordCompleted(batch.map { part ->
                TransferEntity(fileName = part.name, fileSize = part.size, mimeType = part.mime,
                    direction = TransferEntity.DIRECTION_SENT, uriString = checkNotNull(part.source).source.reference,
                    timestamp = now, browserDevice = "Nearby · ${peer.deviceName}")
            })
        }
        return if (reply.field("pendingReview")?.booleanOrNull == true) NearbyPhase.REVIEW else NearbyPhase.DELIVERED
    }

    private data class Part(val source: StagedFile?, val name: String, val mime: String, val size: Long, val open: () -> InputStream, val sha256: String? = null)

    private suspend fun prepare(file: StagedFile, limit: Long, buffer: ByteArray, temporary: MutableList<File>, resumable: Boolean): Part {
        val apk = file.source as? ApkSource
        val name = safeFileName(file.name)
        val mime = if (name.endsWith(".apk", true)) APK_MIME_TYPE else normalizedMimeType(file.mimeType)
        if (apk != null && !apk.isReadable()) throw IOException("The installed app is no longer readable")
        if (apk != null && apk.splitApks.isNotEmpty()) {
            if (file.size?.let { it > limit } == true) throw BatchTooLarge()
            if (!cache.isDirectory && !cache.mkdirs() && !cache.isDirectory) throw IOException("Could not prepare the app bundle")
            val bundle = File.createTempFile("nearby-", ".apks", cache).also(temporary::add)
            val context = currentCoroutineContext()
            bundle.outputStream().use { raw ->
                var written = 0L
                val bounded = object : OutputStream() {
                    override fun write(value: Int) = write(byteArrayOf(value.toByte()))
                    override fun write(bytes: ByteArray, offset: Int, count: Int) {
                        context.ensureActive()
                        if (count > limit - written) throw BatchTooLarge()
                        raw.write(bytes, offset, count)
                        written += count
                    }
                }
                ZipStreamer.writeApks(bounded, apk, buffer) { context.ensureActive() }
            }
            return part(file, name, mime, limit, buffer, bundle::inputStream, bundle.length(), resumable)
        }
        val open = { storage.openSource(file) }
        return part(file, name, mime, limit, buffer, open, apk?.baseApk?.length() ?: storage.previewLength(file), resumable)
    }

    private suspend fun part(
        file: StagedFile, name: String, mime: String, limit: Long, buffer: ByteArray,
        open: () -> InputStream, knownSize: Long?, resumable: Boolean,
    ): Part {
        if (knownSize != null && knownSize !in 0..limit) throw BatchTooLarge()
        val digest = if (resumable) MessageDigest.getInstance("SHA-256") else null
        val size = if (resumable || knownSize == null) open().use { input ->
            var counted = 0L
            streamBytes(input, null, buffer) { chunk ->
                counted += chunk
                if (counted > limit) throw BatchTooLarge()
                digest?.update(buffer, 0, chunk)
            }
        } else knownSize
        return Part(file, name, mime, size, open, digest?.finishSha256())
    }

    private class BatchTooLarge : IOException()

    private fun JsonObject.field(name: String) = get(name) as? JsonPrimitive

    private fun NearbyReply.failure(): NearbyPhase = when (status) {
        403, 507 -> NearbyPhase.STORAGE
        408 -> NearbyPhase.EXPIRED
        409 -> NearbyPhase.DECLINED
        410 -> NearbyPhase.UNAVAILABLE
        413 -> NearbyPhase.TOO_LARGE
        503 -> NearbyPhase.BUSY
        else -> NearbyPhase.FAILED
    }

    private companion object {
        val CRLF = byteArrayOf(13, 10)
        // Leave a final attempt after the receiver's 45-second body-stall timeout.
        val RETRY_DELAYS = longArrayOf(1_500L, 4_000L, 9_000L, 32_000L)
    }
}
