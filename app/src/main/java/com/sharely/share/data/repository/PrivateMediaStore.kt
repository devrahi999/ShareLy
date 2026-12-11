package com.sharely.share.data.repository

import com.sharely.share.data.MAX_VIEW_ONCE_BYTES
import com.sharely.share.data.ShareMode
import com.sharely.share.data.VOICE_NOTE_MAX_BYTES
import com.sharely.share.data.VOICE_NOTE_MIME
import com.sharely.share.data.VOICE_NOTE_NAME
import com.sharely.share.data.acceptsPrivateBatch
import com.sharely.share.data.isProtectedPreviewMime
import com.sharely.share.server.UploadSink
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class PrivateMedia(
    val id: String,
    val name: String,
    val mimeType: String,
    val sender: String,
    val file: File,
    val size: Long,
    val mode: ShareMode,
)

/** Not part of the download inbox. No path here is exposed to FileProvider, history or Auto-Save. */
internal class PrivateMediaStore(cacheDir: File, namespace: String) {
    private val protectedDirectory = cacheDir.resolve("view_once/$namespace")
    private val voiceDirectory = cacheDir.resolve("voice_notes/$namespace")
    private val _inbox = MutableStateFlow<List<PrivateMedia>>(emptyList())
    val inbox = _inbox.asStateFlow()
    private val _viewing = MutableStateFlow<PrivateMedia?>(null)
    val viewing = _viewing.asStateFlow()
    private var outgoingVoice = emptyList<PrivateMedia>()
    private var active: Session? = null
    private var accepting = false

    inner class Session internal constructor() {
        fun canReceive(mode: ShareMode, count: Int, bytes: Long) = canReceive(this, mode, count, bytes)
        fun prepare(mode: ShareMode) = prepare(this, mode)
        fun commit(entries: List<PrivateUpload.Completed>) = commit(this, entries)
        fun publishVoice(file: File) = publishVoice(this, file)
        fun browserVoices() = browserVoices(this)
        fun revoke() = revoke(this)
        fun close() = close(this)
    }

    @Synchronized
    fun beginSession(): Session {
        endSession()
        return Session().also { active = it; accepting = true }
    }

    @Synchronized
    fun purgeOrphans() {
        if (active == null) for (directory in listOf(protectedDirectory, voiceDirectory)) {
            directory.listFiles().orEmpty().forEach(::deletePrivateMedia)
        }
    }

    @Synchronized
    fun endSession() {
        active?.let(::revoke)
        active = null
        purgeOrphans()
    }

    /** Revoke access and stop playback immediately; close() owns the disk cleanup. */
    @Synchronized
    private fun revoke(session: Session) {
        if (active !== session) return
        accepting = false
        _inbox.value = emptyList()
        _viewing.value = null
        outgoingVoice = emptyList()
    }

    @Synchronized
    private fun close(session: Session) {
        if (active === session) endSession()
    }

    @Synchronized
    fun openOnce(id: String): PrivateMedia? {
        if (_viewing.value != null) return null
        val file = _inbox.value.firstOrNull { it.id == id && it.mode == ShareMode.VIEW_ONCE } ?: return null
        _inbox.value = _inbox.value - file
        if (!file.file.isFile) return null
        _viewing.value = file
        return file
    }

    @Synchronized
    fun closeView(id: String) {
        val file = _viewing.value?.takeIf { it.id == id } ?: return
        _viewing.value = null
        deletePrivateMedia(file.file)
    }

    @Synchronized
    private fun canReceive(session: Session, mode: ShareMode, count: Int, bytes: Long): Boolean {
        if (!isCurrent(session) || !mode.acceptsPrivateBatch(count, bytes)) return false
        if (mode == ShareMode.VOICE_NOTE) return true
        val retained = _inbox.value.filter { it.mode == ShareMode.VIEW_ONCE } + listOfNotNull(_viewing.value)
        return retained.size + count <= FileQueueRepository.MAX_FILES && bytes <= MAX_VIEW_ONCE_BYTES - retained.sumOf(PrivateMedia::size)
    }

    @Synchronized
    private fun prepare(session: Session, mode: ShareMode): PrivateUpload {
        requireActive(session)
        require(mode != ShareMode.FILES)
        val directory = if (mode == ShareMode.VOICE_NOTE) voiceDirectory else protectedDirectory
        val id = UUID.randomUUID().toString()
        val file = directory.reserve(id, if (mode == ShareMode.VOICE_NOTE) ".m4a" else ".part")
        return PrivateUpload(session, mode, id, file) {
            synchronized(this) {
                requireActive(session)
                if (!file.isFile) throw IOException("Temporary file is no longer available")
                file.outputStream()
            }
        }
    }

    @Synchronized
    private fun commit(session: Session, entries: List<PrivateUpload.Completed>) {
        requireActive(session)
        if (entries.isEmpty() || entries.distinctBy { it.upload.id }.size != entries.size) throw IOException("Invalid temporary batch")
        val mode = entries.first().upload.mode
        val retained = _inbox.value
        val accepted = entries.map { entry ->
            val upload = entry.upload
            if (upload.owner !== session || upload.mode != mode || !upload.file.isFile ||
                retained.any { it.id == upload.id } || _viewing.value?.id == upload.id
            ) throw IOException("Not an active temporary upload")
            if (mode == ShareMode.VIEW_ONCE && !isProtectedPreviewMime(entry.mimeType)) throw IOException("Not a protected preview type")
            if (mode == ShareMode.VOICE_NOTE && entry.mimeType != VOICE_NOTE_MIME) throw IOException("Not a voice note")
            PrivateMedia(upload.id, entry.name, entry.mimeType, entry.sender, upload.file, upload.file.length(), mode)
        }
        if (!canReceive(session, mode, accepted.size, accepted.sumOf(PrivateMedia::size))) throw IOException("Temporary inbox is full")
        val evicted = if (mode != ShareMode.VOICE_NOTE) emptyList() else retained.filter { it.mode == mode }
            .dropLast(MAX_VOICE_NOTES - 1)
        _inbox.value = (retained - evicted.toSet()) + accepted
        evicted.forEach { deletePrivateMedia(it.file) }
    }

    /** Takes ownership only on success. Recording and delivery caches live on the same filesystem. */
    @Synchronized
    private fun publishVoice(session: Session, recording: File): Boolean {
        if (!isCurrent(session) || !recording.isFile || recording.length() !in 1..VOICE_NOTE_MAX_BYTES) return false
        val id = UUID.randomUUID().toString()
        val file = voiceDirectory.reserve(id, ".m4a")
        if (!recording.renameTo(file)) {
            deletePrivateMedia(file)
            return false
        }
        val evicted = outgoingVoice.dropLast(MAX_VOICE_NOTES - 1)
        outgoingVoice = outgoingVoice.takeLast(MAX_VOICE_NOTES - 1) + PrivateMedia(
            id, VOICE_NOTE_NAME, VOICE_NOTE_MIME, "", file, file.length(), ShareMode.VOICE_NOTE,
        )
        evicted.forEach { deletePrivateMedia(it.file) }
        return true
    }

    @Synchronized
    private fun browserVoices(session: Session) = if (isCurrent(session)) outgoingVoice else emptyList()

    private fun isCurrent(session: Session) = accepting && active === session

    private fun requireActive(session: Session) {
        if (!isCurrent(session)) throw IOException("Temporary sharing session ended")
    }

    private fun File.reserve(id: String, suffix: String): File {
        if (!isDirectory && !mkdirs() && !isDirectory) throw IOException("Could not open temporary storage")
        return resolve(id + suffix).also { if (!it.createNewFile()) throw IOException("Could not reserve a temporary file") }
    }

    private companion object { const val MAX_VOICE_NOTES = 8 }
}

internal class PrivateUpload(
    val owner: PrivateMediaStore.Session,
    val mode: ShareMode,
    val id: String,
    val file: File,
    private val open: () -> OutputStream,
) : UploadSink {
    override fun openOutputStream() = open()
    override fun discard() = deletePrivateMedia(file)

    data class Completed(val upload: PrivateUpload, val name: String, val mimeType: String, val sender: String)
}

private val log = Logger.getLogger("ShareLyPrivateMedia")

internal fun deletePrivateMedia(file: File) {
    if (!file.delete() && file.exists()) log.warning("Could not remove a temporary file")
}
