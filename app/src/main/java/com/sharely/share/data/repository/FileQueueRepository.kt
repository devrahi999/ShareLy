package com.sharely.share.data.repository

import com.sharely.share.data.canShareViewOnce
import java.io.File
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update

sealed interface StagedSource {
    // Local identity for queue deduplication and history. Never included in the portal API.
    val reference: String
}

data class UriSource(val uri: String) : StagedSource {
    override val reference get() = uri
}

data class ApkSource(val baseApk: File, val splitApks: List<File>, val packageName: String) : StagedSource {
    override val reference get() = "package:$packageName"

    internal fun isReadable() = baseApk.isFile && baseApk.canRead() && splitApks.all { it.isFile && it.canRead() }
}

data class StagedFile(
    val source: StagedSource,
    val name: String,
    val size: Long?,
    val mimeType: String,
    val id: String = UUID.randomUUID().toString(),
    val relativePath: String? = null,
) {
    constructor(
        uri: String, name: String, size: Long?, mimeType: String, id: String = UUID.randomUUID().toString(), relativePath: String? = null,
    ) : this(UriSource(uri), name, size, mimeType, id, relativePath)
}

data class FileQueueState(
    val files: List<StagedFile> = emptyList(),
    val publishedIds: Set<String> = emptySet(),
    // Removing a file revokes its download immediately without rewriting the last confirmation.
    val confirmedIds: Set<String> = emptySet(),
    val draftViewOnce: Boolean = false,
    private val protectedIds: Map<String, String> = emptyMap(), // Draft ID -> one-use publication ID.
) {
    val publishedFiles: List<StagedFile> get() = files.filter { it.id in publishedIds }.map { file ->
        protectedIds[file.id]?.let { file.copy(id = it) } ?: file
    }
    val hasProtectedPublication get() = protectedIds.isNotEmpty()
    fun containsPublication(id: String) = if (hasProtectedPublication) id in protectedIds.values else id in publishedIds
    val isPublicationCurrent: Boolean get() = publishedIds.isNotEmpty() && publishedIds == confirmedIds &&
        draftViewOnce == hasProtectedPublication && files.size == confirmedIds.size && files.all { it.id in confirmedIds }

    internal fun confirm(ids: Set<String>) = copy(
        publishedIds = ids, confirmedIds = ids,
        protectedIds = if (draftViewOnce) ids.associateWith { protectedIds[it] ?: UUID.randomUUID().toString() } else emptyMap(),
    )
    internal fun revoke() = copy(publishedIds = emptySet(), confirmedIds = emptySet(), protectedIds = emptyMap())
    internal fun withoutFile(id: String) = copy(files = files.filterNot { it.id == id }, publishedIds = publishedIds - id,
        protectedIds = protectedIds - id).let { if (it.files.isEmpty()) it.revoke() else it }
}

internal enum class QueueTarget {
    LOCAL, ONLINE;

    companion object { const val ARG_TARGET = "queue_target" }
}

internal sealed interface EditableFileQueue {
    val files: Flow<List<StagedFile>>
    val currentFiles: List<StagedFile>
    /** Returns false if not all distinct files fit. Whole folders must fit before changing the draft. */
    fun stage(files: List<StagedFile>, wholeFolder: Boolean = false): Boolean
    fun remove(id: String)
    fun clear()
}

internal class FileQueueRepository(onLocalActivity: () -> Unit = {}) {
    val localQueue = LocalFileQueue(onLocalActivity)
    val onlineQueue = OnlineFileQueue()

    fun forTarget(target: QueueTarget): EditableFileQueue = when (target) {
        QueueTarget.LOCAL -> localQueue
        QueueTarget.ONLINE -> onlineQueue
    }

    companion object { const val MAX_FILES = 100 }
}

internal class LocalFileQueue(private val onActivity: () -> Unit = {}) : EditableFileQueue {
    private val _state = MutableStateFlow(FileQueueState())
    val state: StateFlow<FileQueueState> = _state.asStateFlow()
    override val files = state.map { it.files }.distinctUntilChanged()
    override val currentFiles get() = state.value.files

    override fun stage(files: List<StagedFile>, wholeFolder: Boolean) =
        _state.stage(files, wholeFolder, FileQueueState::files) { copy(files = it) }
            .also { if (files.isNotEmpty()) onActivity() }

    /** Confirm exactly the queue the user saw. A concurrent edit requires another confirmation. */
    fun publish(expectedIds: List<String>, expectedViewOnce: Boolean = false): Boolean {
        if (expectedIds.isEmpty()) return false
        while (true) {
            val current = _state.value
            if (current.files.map(StagedFile::id) != expectedIds || current.draftViewOnce != expectedViewOnce) return false
            if (expectedViewOnce && current.files.any { !it.canShareViewOnce() }) return false
            if (current.isPublicationCurrent || _state.compareAndSet(current, current.confirm(expectedIds.toSet()))) {
                onActivity()
                return true
            }
        }
    }

    fun toggleViewOnce() = _state.update { current ->
        val enabled = !current.draftViewOnce
        // Never leave an ordinary download live after the sender asks for protected sharing.
        val safe = if (enabled && !current.hasProtectedPublication) current.revoke() else current
        safe.copy(draftViewOnce = enabled)
    }

    override fun remove(id: String) = _state.update { it.withoutFile(id) }

    fun unpublish() = _state.update { it.revoke() }

    override fun clear() { _state.value = FileQueueState() }
}

internal data class OnlineDraft(val files: List<StagedFile> = emptyList(), val viewOnce: Boolean = false)

internal class OnlineFileQueue : EditableFileQueue {
    private val _state = MutableStateFlow(OnlineDraft())
    val state: StateFlow<OnlineDraft> = _state.asStateFlow()
    override val files = state.map { it.files }.distinctUntilChanged()
    override val currentFiles get() = state.value.files

    override fun stage(files: List<StagedFile>, wholeFolder: Boolean) = _state.stage(files, wholeFolder, OnlineDraft::files) { copy(files = it) }
    override fun remove(id: String) = _state.update { it.copy(files = it.files.filterNot { file -> file.id == id }) }
    override fun clear() { _state.value = OnlineDraft() }
    fun toggleViewOnce() = _state.update { it.copy(viewOnce = !it.viewOnce) }
}

private inline fun <T> MutableStateFlow<T>.stage(
    incoming: List<StagedFile>, wholeFolder: Boolean, files: (T) -> List<StagedFile>, replace: T.(List<StagedFile>) -> T,
): Boolean {
    while (true) {
        val current = value
        val merged = (files(current) + incoming).distinctBy { it.source.reference to it.relativePath }
        val capacity = FileQueueRepository.MAX_FILES
        if (wholeFolder && merged.size > capacity) return false
        // One source can appear at multiple paths, but those rows must never share a published ID.
        val ids = HashSet<String>()
        val staged = merged.take(capacity).map { file ->
            if (ids.add(file.id)) file else file.copy(id = generateSequence { UUID.randomUUID().toString() }.first(ids::add))
        }
        if (compareAndSet(current, current.replace(staged))) return merged.size <= capacity
    }
}
