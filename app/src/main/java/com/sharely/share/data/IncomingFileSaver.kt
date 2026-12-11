package com.sharely.share.data

import com.sharely.share.data.repository.CachedIncomingUpload
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.ExistingDownload
import com.sharely.share.server.PendingUpload
import com.sharely.share.server.SavedUpload
import com.sharely.share.server.TransferStorage
import com.sharely.share.server.safeFileName
import com.sharely.share.server.safeRelativeDirectory
import com.sharely.share.server.streamBytes
import java.util.Locale

internal data class IncomingSaveOptions(val autoSort: Boolean = false, val duplicateShield: Boolean = true)

internal enum class DuplicateAction { SKIP, KEEP_BOTH, REPLACE }

/** A null path denotes the ShareLy folder itself, not a category that should be recalculated later. */
internal data class IncomingTarget(val name: String, val mimeType: String, val relativePath: String?)

internal data class IncomingConflict(val target: IncomingTarget, val existing: ExistingDownload, val autoSave: Boolean)

internal fun incomingTarget(name: String, mimeType: String, relativePath: String?, autoSort: Boolean) = IncomingTarget(
    safeFileName(name), mimeType, safeRelativeDirectory(relativePath) ?: if (autoSort) incomingCategory(name, mimeType) else null,
)

internal sealed interface IncomingPublication {
    data class Saved(val download: SavedUpload) : IncomingPublication
    data class Duplicate(val existing: ExistingDownload) : IncomingPublication
}

/** The same saver serves both inboxes and both modes. Only the duplicate check and commit are serialized. */
internal class IncomingFileSaver(private val storage: TransferStorage) {
    private val publishLock = Any()

    fun prepare(target: IncomingTarget) = storage.prepareUpload(target.name, target.mimeType, target.relativePath)

    fun findDuplicate(target: IncomingTarget, size: Long): ExistingDownload? = synchronized(publishLock) {
        storage.findDuplicate(target.name, size, target.relativePath)
    }

    fun publish(
        upload: PendingUpload, target: IncomingTarget, size: Long, shield: Boolean, replaceOnly: ExistingDownload? = null,
    ): IncomingPublication = synchronized(publishLock) {
        val existing = if (shield) storage.findDuplicate(target.name, size, target.relativePath) else null
        when {
            existing == null -> IncomingPublication.Saved(upload.publish())
            existing == replaceOnly -> IncomingPublication.Saved(upload.publish(replacing = existing))
            else -> IncomingPublication.Duplicate(existing)
        }
    }

    /** Auto-Save writes directly to an unpublished download. Only a conflict needs a copy in private review. */
    suspend fun cacheDuplicate(
        upload: PendingUpload, review: PendingIncomingRepository.Session, name: String, size: Long, buffer: ByteArray,
    ): CachedIncomingUpload {
        val cached = review.prepareUpload(name)
        var complete = false
        try {
            upload.openInputStream().use { input ->
                cached.openOutputStream().use { output -> streamBytes(input, output, buffer, size) }
            }
            complete = true
            return cached
        } finally {
            if (!complete) cached.discard()
        }
    }
}

private val imageExtensions = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "heif", "avif", "bmp", "tif", "tiff", "svg", "dng")
private val videoExtensions = setOf("mp4", "m4v", "mov", "webm", "mkv", "avi", "3gp", "mpeg", "mpg", "wmv")
private val documentExtensions = setOf(
    "pdf", "txt", "rtf", "md", "csv", "tsv", "doc", "docx", "docm", "odt", "xls", "xlsx", "xlsm", "ods",
    "ppt", "pptx", "pptm", "odp", "json", "xml", "yml", "yaml", "epub",
)
private val archiveExtensions = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz")
private val archiveTypes = setOf(
    "application/zip", "application/x-zip-compressed", "application/vnd.rar", "application/x-rar-compressed",
    "application/x-rar", "application/x-7z-compressed", "application/x-tar", "application/gzip", "application/x-gzip",
    "application/x-bzip2", "application/x-xz",
)
private val documentTypes = setOf(
    "application/pdf", "application/rtf", "application/msword", "application/vnd.ms-excel", "application/vnd.ms-powerpoint",
    "application/json", "application/xml", "application/epub+zip",
)

private fun incomingCategory(name: String, mimeType: String): String? {
    val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
    val mime = mimeType.lowercase(Locale.ROOT)
    return when {
        extension == "apk" || extension == "apks" || mime == APK_MIME_TYPE -> "Apps"
        extension in archiveExtensions -> "Archives"
        mime.startsWith("image/") || extension in imageExtensions -> "Photos"
        mime.startsWith("video/") || extension in videoExtensions -> "Videos"
        mime.startsWith("text/") || extension in documentExtensions || mime in documentTypes ||
            mime.startsWith("application/vnd.oasis.opendocument.") ||
            mime.startsWith("application/vnd.openxmlformats-officedocument.") -> "Documents"
        mime in archiveTypes -> "Archives"
        else -> null
    }
}
