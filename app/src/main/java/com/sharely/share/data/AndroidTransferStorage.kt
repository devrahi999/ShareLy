package com.sharely.share.data

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import com.sharely.share.R
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.repository.UriSource
import com.sharely.share.server.ExistingDownload
import com.sharely.share.server.PendingUpload
import com.sharely.share.server.ProtectedPdfPage
import com.sharely.share.server.SavedUpload
import com.sharely.share.server.TransferStorage
import com.sharely.share.server.fileNameWithSuffix
import com.sharely.share.server.normalizedMimeType
import com.sharely.share.server.numberedFileName
import com.sharely.share.server.openSource
import com.sharely.share.server.safeFileName
import com.sharely.share.server.safeRelativeDirectory
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID

private const val DOWNLOADS_FOLDER = "ShareLy"
internal val downloadsRelativePath get() = "${Environment.DIRECTORY_DOWNLOADS}/$DOWNLOADS_FOLDER"

internal fun Context.canSaveUploads(): Boolean = Build.VERSION.SDK_INT >= 29 ||
    ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

internal fun Context.stagedFileInfo(uri: Uri): StagedFile? {
    if (uri.scheme != "content") return null
    val projection = arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
    return try {
        contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
            val name = if (nameIndex >= 0) cursor.getString(nameIndex).orEmpty() else ""
            val size = if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) cursor.getLong(sizeIndex) else null
            StagedFile(
                uri = uri.toString(),
                name = safeFileName(name, getString(R.string.unnamed_file)),
                size = size?.takeIf { it >= 0 },
                mimeType = normalizedMimeType(contentResolver.getType(uri)),
            )
        }
    } catch (_: RuntimeException) {
        null
    }
}

internal fun Context.retainStagedReadAccess(uri: Uri) {
    try {
        contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
    } catch (_: SecurityException) {
        // Some providers only grant temporary access. Those files remain usable until the grant expires.
    } catch (_: IllegalArgumentException) {
        // The document can disappear before a read grant is saved.
    }
}

internal class AndroidTransferStorage(private val context: Context) : TransferStorage {
    private val resolver = context.contentResolver

    override fun openDownload(file: StagedFile): java.io.InputStream {
        val source = file.source as? UriSource ?: throw FileNotFoundException("Not a document")
        return resolver.openInputStream(Uri.parse(source.uri)) ?: throw FileNotFoundException("Staged document is unavailable")
    }

    override fun previewLength(file: StagedFile): Long? {
        val source = file.source as? UriSource ?: return file.size
        return file.size ?: resolver.openAssetFileDescriptor(Uri.parse(source.uri), "r")?.use { it.length.takeIf { size -> size >= 0 } }
    }

    override fun makeThumbnail(file: StagedFile) = thumbnailJpeg { openSource(file) }

    override fun renderProtectedPdfPage(file: StagedFile, index: Int): ProtectedPdfPage? {
        val source = file.source as? UriSource ?: return null
        return try {
            val descriptor = resolver.openFileDescriptor(Uri.parse(source.uri), "r") ?: return null
            val page = renderPdfPage(descriptor, index, maxEdge = 1_800) ?: return null
            try {
                if (page.index != index) return null
                val bytes = ByteArrayOutputStream()
                if (!page.bitmap.compress(Bitmap.CompressFormat.JPEG, 88, bytes)) return null
                ProtectedPdfPage(bytes.toByteArray(), page.count)
            } finally {
                page.bitmap.recycle()
            }
        } catch (_: IllegalArgumentException) {
            null // A provider may supply a pipe rather than a seekable PDF descriptor.
        } catch (_: OutOfMemoryError) {
            null
        }
    }

    override fun canReceiveUploads() = context.canSaveUploads()

    override fun prepareUpload(name: String, mimeType: String, relativePath: String?): PendingUpload = if (Build.VERSION.SDK_INT >= 29) {
        mediaStoreUpload(name, mimeType, mediaDirectory(relativePath))
    } else {
        legacyUpload(name, mimeType, legacyDirectory(relativePath))
    }

    override fun findDuplicate(name: String, size: Long, relativePath: String?): ExistingDownload? = if (Build.VERSION.SDK_INT >= 29) {
        mediaStoreDuplicate(name, size, mediaDirectory(relativePath))
    } else {
        val file = legacyDirectory(relativePath).resolve(name)
        if (file.isFile && file.canonicalFile == file.absoluteFile && file.length() == size) LegacyDuplicate(file, size, file.lastModified())
        else null
    }

    private fun mediaDirectory(relativePath: String?) = "$downloadsRelativePath/" +
        safeRelativeDirectory(relativePath)?.let { "$it/" }.orEmpty()

    private data class MediaDuplicate(
        val uri: Uri, val directory: String, val name: String, val size: Long, val modified: Long,
    ) : ExistingDownload
    private data class LegacyDuplicate(val file: File, val size: Long, val modified: Long) : ExistingDownload

    @RequiresApi(29)
    private fun mediaStoreDuplicate(name: String, size: Long, directory: String): MediaDuplicate? {
        val downloads = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val columns = arrayOf(
            MediaStore.Downloads._ID, MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.RELATIVE_PATH, MediaStore.Downloads.DATE_MODIFIED,
        )
        val cursor = resolver.query(
            downloads, columns,
            "${MediaStore.Downloads.RELATIVE_PATH} IN (?, ?) AND ${MediaStore.Downloads.DISPLAY_NAME} = ? AND " +
                "${MediaStore.Downloads.IS_PENDING} = 0 AND ${MediaStore.Downloads.OWNER_PACKAGE_NAME} = ?",
            arrayOf(directory, directory.trimEnd('/'), name, context.packageName), "${MediaStore.Downloads._ID} ASC",
        ) ?: throw IOException("Could not check existing downloads")
        cursor.use {
            while (it.moveToNext()) {
                // An index update can lag behind a completed save. Check the actual file size.
                if (it.getString(1) != name || it.getString(2)?.trimEnd('/') != directory.trimEnd('/')) continue
                val uri = ContentUris.withAppendedId(downloads, it.getLong(0))
                if (downloadSize(uri) == size) return MediaDuplicate(uri, directory, name, size, it.getLong(3))
            }
        }
        return null
    }

    @RequiresApi(29)
    private fun mediaStoreUpload(name: String, mimeType: String, directory: String): PendingUpload {
        val (requestedName, uri) = reserveMediaStoreDownload(name) { candidate ->
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, candidate)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, directory)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            resolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        }
        return object : PendingUpload {
            override fun openOutputStream() = resolver.openOutputStream(uri, "w")
                ?: throw IOException("Could not open a download")

            override fun openInputStream() = resolver.openInputStream(uri) ?: throw IOException("Could not read an unpublished download")

            override fun publish(replacing: ExistingDownload?): SavedUpload {
                if (replacing == null) return publishRow()
                val original = (replacing as? MediaDuplicate)?.takeIf { it.directory == directory && it.name == name && it.uri != uri }
                    ?: throw IOException("Replacement does not match this download")
                if (mediaStoreDuplicate(name, original.size, directory) != original) throw IOException("Existing download changed")
                // Never truncate the existing file. Move it aside only after all new bytes have been written.
                var movedAside = false
                var published: SavedUpload? = null
                try {
                    renameDownload(original.uri, fileNameWithSuffix(name, UUID.randomUUID().toString()))
                    movedAside = true
                    val saved = publishRow(useName = name).also { published = it }
                    if (resolver.delete(original.uri, null, null) != 1 && downloadName(original.uri) != null) {
                        throw IOException("Could not remove the previous download")
                    }
                    return saved
                } catch (error: Exception) {
                    // Do not discard the new copy if the provider may already have removed the original.
                    published?.let { saved ->
                        if (runCatching { downloadName(original.uri) }.getOrNull() == null) return saved
                    }
                    runCatching { discard() }.onFailure(error::addSuppressed)
                    if (movedAside) runCatching { renameDownload(original.uri, name) }.onFailure(error::addSuppressed)
                    throw error
                }
            }

            private fun publishRow(useName: String? = null): SavedUpload {
                val completed = ContentValues().apply {
                    put(MediaStore.Downloads.IS_PENDING, 0)
                    useName?.let { put(MediaStore.Downloads.DISPLAY_NAME, it) }
                }
                if (resolver.update(uri, completed, null, null) != 1) throw IOException("Could not publish a download")
                val resolvedName = runCatching { downloadName(uri) }.getOrNull()
                if (useName != null && resolvedName != useName) throw IOException("Could not use the existing download name")
                return SavedUpload(fileName = resolvedName ?: requestedName, uriString = uri.toString())
            }

            override fun discard() { resolver.delete(uri, null, null) }
        }
    }

    private fun downloadName(uri: Uri): String? =
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf(String::isNotBlank) else null
        }

    private fun downloadSize(uri: Uri): Long? = try {
        resolver.openFileDescriptor(uri, "r")?.use { it.statSize.takeIf { size -> size >= 0 } }
    } catch (_: FileNotFoundException) {
        null
    } catch (_: SecurityException) {
        // Scoped storage may hide a file this app did not create. Never alter an inaccessible download.
        null
    }

    @RequiresApi(29)
    private fun renameDownload(uri: Uri, name: String) {
        val values = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name) }
        if (resolver.update(uri, values, null, null) != 1) throw IOException("Could not rename the existing download")
    }

    @Suppress("DEPRECATION") // MediaStore.Downloads is unavailable before API 29.
    private fun legacyDirectory(relativePath: String?): File {
        val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).canonicalFile.resolve(DOWNLOADS_FOLDER)
        val directory = safeRelativeDirectory(relativePath)?.let(root::resolve) ?: root
        if (directory.canonicalFile != directory.absoluteFile) throw IOException("Invalid downloads directory")
        return directory
    }

    private fun legacyUpload(name: String, mimeType: String, directory: File): PendingUpload {
        if (!canReceiveUploads()) throw SecurityException("Downloads storage permission is required")
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create the downloads folder")
        }
        val temporary = File.createTempFile(".sharely-", ".part", directory)
        return object : PendingUpload {
            private var target: File? = null

            override fun openOutputStream() = temporary.outputStream()
            override fun openInputStream() = temporary.inputStream()

            override fun publish(replacing: ExistingDownload?): SavedUpload {
                if (replacing != null) {
                    val original = (replacing as? LegacyDuplicate)?.takeIf { it.file == directory.resolve(name) }
                        ?: throw IOException("Replacement does not match this download")
                    val file = original.file
                    if (!file.isFile || file.canonicalFile != file.absoluteFile || file.length() != original.size ||
                        file.lastModified() != original.modified) throw IOException("Existing download changed")
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    if (!temporary.renameTo(file)) throw IOException("Could not replace the download")
                    // The rename is the final step, so discard() must never remove this path.
                    scan(file)
                    return SavedUpload(file.name, uri.toString())
                }
                // Reserve the name without overwriting any existing download.
                for (number in 0..999) {
                    val file = directory.resolve(if (number == 0) name else numberedFileName(name, number))
                    if (!file.createNewFile()) continue
                    target = file
                    if (!temporary.renameTo(file)) throw IOException("Could not publish a download")
                    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                    scan(file)
                    return SavedUpload(file.name, uri.toString())
                }
                throw IOException("No available filename")
            }

            override fun discard() {
                temporary.delete()
                target?.let { if (it.delete()) scan(it) }
            }

            private fun scan(file: File) {
                // File managers can still see the file if media indexing is unavailable.
                runCatching { MediaScannerConnection.scanFile(context, arrayOf(file.path), arrayOf(mimeType), null) }
            }
        }
    }
}

internal fun isInsideDownloadFolder(path: String?, root: String): Boolean {
    val directory = path?.trimEnd('/') ?: return false
    if (directory == root) return true
    val prefix = "$root/"
    if (!directory.startsWith(prefix)) return false
    val relative = directory.removePrefix(prefix)
    return safeRelativeDirectory(relative) == relative
}

/** MediaStore tries a bounded set of numbered names. Retry an exhausted name without replacing any file. */
internal fun <T : Any> reserveMediaStoreDownload(name: String, insert: (String) -> T?): Pair<String, T> {
    var candidate = name
    val target = try {
        try {
            insert(candidate)
        } catch (exhausted: IllegalStateException) {
            if (exhausted.message?.startsWith("Failed to build unique file:") != true) throw exhausted
            candidate = fileNameWithSuffix(name, UUID.randomUUID().toString())
            insert(candidate)
        }
    } catch (unavailable: IllegalStateException) {
        throw IOException("Could not create a download", unavailable)
    } ?: throw IOException("Could not create a download")
    return candidate to target
}
