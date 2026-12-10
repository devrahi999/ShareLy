package com.sharely.share.data.repository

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
) {
    constructor(uri: String, name: String, size: Long?, mimeType: String, id: String = UUID.randomUUID().toString()) :
        this(UriSource(uri), name, size, mimeType, id)
}

data class FileQueueState(
    val files: List<StagedFile> = emptyList(),
    val publishedIds: Set<String> = emptySet(),
    // Removing a file revokes its download immediately without rewriting the last confirmation.
    val confirmedIds: Set<String> = emptySet(),
) {
    val publishedFiles: List<StagedFile> get() = files.filter { it.id in publishedIds }
    val isPublicationCurrent: Boolean get() = publishedIds.isNotEmpty() && publishedIds == confirmedIds &&
        files.size == confirmedIds.size && files.all { it.id in confirmedIds }
}

internal enum class QueueTarget {
    LOCAL, ONLINE;

    companion object { const val ARG_TARGET = "queue_target" }
}

internal sealed interface EditableFileQueue {
    val files: Flow<List<StagedFile>>
    val currentFiles: List<StagedFile>
    /** Returns false if not all distinct files fit. Existing entries keep their IDs. */
    fun stage(files: List<StagedFile>): Boolean
    fun remove(id: String)
    fun clear()
}

internal class FileQueueRepository {
    val localQueue = LocalFileQueue()
    val onlineQueue = OnlineFileQueue()

    fun forTarget(target: QueueTarget): EditableFileQueue = when (target) {
        QueueTarget.LOCAL -> localQueue
        QueueTarget.ONLINE -> onlineQueue
    }

    companion object { const val MAX_FILES = 100 }
}

internal class LocalFileQueue : EditableFileQueue {
    private val _state = MutableStateFlow(FileQueueState())
    val state: StateFlow<FileQueueState> = _state.asStateFlow()
    override val files = state.map { it.files }.distinctUntilChanged()
    override val currentFiles get() = state.value.files

    override fun stage(files: List<StagedFile>) = _state.stage(files, FileQueueState::files) { copy(files = it) }

    /** Confirm exactly the queue the user saw. A concurrent edit requires another confirmation. */
    fun publish(expectedIds: List<String>): Boolean {
        if (expectedIds.isEmpty()) return false
        while (true) {
            val current = _state.value
            if (current.files.map(StagedFile::id) != expectedIds) return false
            val ids = expectedIds.toSet()
            if (_state.compareAndSet(current, current.copy(publishedIds = ids, confirmedIds = ids))) return true
        }
    }

    override fun remove(id: String) = _state.update { current ->
        val remaining = current.files.filterNot { it.id == id }
        if (remaining.isEmpty()) FileQueueState() else current.copy(files = remaining, publishedIds = current.publishedIds - id)
    }

    fun unpublish() = _state.update { it.copy(publishedIds = emptySet(), confirmedIds = emptySet()) }

    override fun clear() { _state.value = FileQueueState() }
}

internal class OnlineFileQueue : EditableFileQueue {
    private val _files = MutableStateFlow(emptyList<StagedFile>())
    override val files = _files.asStateFlow()
    override val currentFiles get() = files.value

    override fun stage(files: List<StagedFile>) = _files.stage(files, { it }, { it })
    override fun remove(id: String) = _files.update { files -> files.filterNot { it.id == id } }
    override fun clear() { _files.value = emptyList() }
}

private inline fun <T> MutableStateFlow<T>.stage(
    incoming: List<StagedFile>, files: (T) -> List<StagedFile>, replace: T.(List<StagedFile>) -> T,
): Boolean {
    while (true) {
        val current = value
        val merged = (files(current) + incoming).distinctBy { it.source.reference }
        val capacity = FileQueueRepository.MAX_FILES
        if (compareAndSet(current, current.replace(merged.take(capacity)))) return merged.size <= capacity
    }
}
