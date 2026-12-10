package com.sharely.share.data

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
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
import com.sharely.share.server.PendingUpload
import com.sharely.share.server.SavedUpload
import com.sharely.share.server.TransferStorage
import com.sharely.share.server.normalizedMimeType
import com.sharely.share.server.numberedFileName
import com.sharely.share.server.safeFileName
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException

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

    override fun canReceiveUploads() = context.canSaveUploads()

    override fun prepareUpload(name: String, mimeType: String): PendingUpload = if (Build.VERSION.SDK_INT >= 29) {
        mediaStoreUpload(name, mimeType)
    } else {
        legacyUpload(name, mimeType)
    }

    @RequiresApi(29)
    private fun mediaStoreUpload(name: String, mimeType: String): PendingUpload {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mimeType)
            put(MediaStore.Downloads.RELATIVE_PATH, downloadsRelativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Could not create a download")
        return object : PendingUpload {
            override fun openOutputStream() = resolver.openOutputStream(uri, "w")
                ?: throw IOException("Could not open a download")

            override fun publish(): SavedUpload {
                val completed = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                if (resolver.update(uri, completed, null, null) != 1) throw IOException("Could not publish a download")
                val resolvedName = runCatching {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0)?.takeIf(String::isNotBlank) else null
                    }
                }.getOrNull() ?: name
                return SavedUpload(fileName = resolvedName, uriString = uri.toString())
            }

            override fun discard() { resolver.delete(uri, null, null) }
        }
    }

    @Suppress("DEPRECATION") // MediaStore.Downloads is unavailable before API 29.
    private fun legacyUpload(name: String, mimeType: String): PendingUpload {
        if (!canReceiveUploads()) throw SecurityException("Downloads storage permission is required")
        val directory = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).resolve(DOWNLOADS_FOLDER)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
            throw IOException("Could not create the downloads folder")
        }
        val temporary = File.createTempFile(".sharely-", ".part", directory)
        return object : PendingUpload {
            private var target: File? = null

            override fun openOutputStream() = temporary.outputStream()

            override fun publish(): SavedUpload {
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
