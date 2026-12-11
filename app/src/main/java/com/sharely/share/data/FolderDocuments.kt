package com.sharely.share.data

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import androidx.documentfile.provider.DocumentFile
import com.sharely.share.R
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.server.MAX_RELATIVE_PATH_BYTES
import com.sharely.share.server.normalizedMimeType
import com.sharely.share.server.safeFileName
import com.sharely.share.server.safeFolderSegment
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal enum class FolderReadFailure { UNREADABLE, EMPTY, TOO_MANY_FILES, PATH_TOO_LONG }
internal class FolderReadException(val reason: FolderReadFailure) : IOException()

internal data class FolderDocument(val key: String, val name: String, val file: StagedFile? = null)

/** A tree grant covers each child URI. Read metadata in the child listing instead of querying each file again. */
internal suspend fun Context.readFolderDocuments(treeUri: Uri): List<StagedFile> = withContext(Dispatchers.IO) {
    val root = DocumentFile.fromTreeUri(this@readFolderDocuments, treeUri)?.takeIf { it.isDirectory } ?: unreadableFolder()
    val rootDoc = FolderDocument(DocumentsContract.getDocumentId(root.uri), root.name ?: unreadableFolder())
    val unnamedFile = getString(R.string.unnamed_file)
    collectFolderFiles(rootDoc) { directory, remaining ->
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, directory.key)
        val job = currentCoroutineContext()
        contentResolver.query(childrenUri, folderColumns, null, null, null)?.use { cursor ->
            // Some cloud providers return a partial cursor with a loading flag rather than a complete listing.
            if (cursor.extras.getBoolean(DocumentsContract.EXTRA_LOADING) || cursor.extras.containsKey(DocumentsContract.EXTRA_ERROR)) unreadableFolder()
            val idColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_DISPLAY_NAME)
            val mimeColumn = cursor.getColumnIndexOrThrow(Document.COLUMN_MIME_TYPE)
            val sizeColumn = cursor.getColumnIndex(Document.COLUMN_SIZE)
            val flagsColumn = cursor.getColumnIndex(Document.COLUMN_FLAGS)
            buildList {
                while (cursor.moveToNext()) {
                    job.ensureActive()
                    if (size >= remaining) tooManyFolderFiles()
                    val key = cursor.getString(idColumn)?.takeIf(String::isNotEmpty) ?: unreadableFolder()
                    val name = cursor.getString(nameColumn) ?: unreadableFolder()
                    val mime = cursor.getString(mimeColumn)
                    val flags = if (flagsColumn >= 0) cursor.getInt(flagsColumn) else 0
                    if ((flags and Document.FLAG_VIRTUAL_DOCUMENT) != 0 ||
                        (Build.VERSION.SDK_INT >= 29 && (flags and Document.FLAG_PARTIAL) != 0)
                    ) unreadableFolder()
                    val file = if (mime == Document.MIME_TYPE_DIR) null else StagedFile(
                        uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, key).toString(),
                        name = safeFileName(name, unnamedFile),
                        size = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn).takeIf { it >= 0 } else null,
                        mimeType = normalizedMimeType(mime),
                    )
                    add(FolderDocument(key, name, file))
                }
            }
        } ?: unreadableFolder()
    }
}

internal suspend fun collectFolderFiles(
    root: FolderDocument,
    children: suspend (FolderDocument, remainingEntries: Int) -> List<FolderDocument>,
): List<StagedFile> {
    val files = mutableListOf<StagedFile>()
    val pending = ArrayDeque<Triple<FolderDocument, String, Int>>()
    val visited = HashSet<String>()
    var remaining = 4_096
    pending.add(Triple(root, safeFolderSegment(root.name), 1))
    while (pending.isNotEmpty()) {
        currentCoroutineContext().ensureActive()
        val (directory, path, depth) = pending.removeLast()
        if (!visited.add(directory.key)) unreadableFolder()
        val entries = children(directory, remaining)
        remaining -= entries.size
        if (remaining < 0) tooManyFolderFiles()
        val folderNames = HashSet<String>()
        for (entry in entries) {
            val file = entry.file
            if (file != null) {
                if (files.size >= FileQueueRepository.MAX_FILES) tooManyFolderFiles()
                files.add(file.copy(relativePath = path))
            } else {
                val name = safeFolderSegment(entry.name)
                // Don't silently merge two provider folders whose names sanitize to the same path.
                if (!folderNames.add(name)) unreadableFolder()
                val childPath = "$path/$name"
                if (depth >= 64 || childPath.encodeToByteArray().size > MAX_RELATIVE_PATH_BYTES) {
                    throw FolderReadException(FolderReadFailure.PATH_TOO_LONG)
                }
                pending.add(Triple(entry, childPath, depth + 1))
            }
        }
    }
    if (files.isEmpty()) throw FolderReadException(FolderReadFailure.EMPTY)
    return files
}

private fun unreadableFolder(): Nothing = throw FolderReadException(FolderReadFailure.UNREADABLE)
private fun tooManyFolderFiles(): Nothing = throw FolderReadException(FolderReadFailure.TOO_MANY_FILES)

private val folderColumns = arrayOf(
    Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE, Document.COLUMN_SIZE, Document.COLUMN_FLAGS,
)
