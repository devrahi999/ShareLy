package com.sharely.share.data

import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.BINARY_MIME_TYPE
import java.io.FileNotFoundException

/** Read-only installer grants for completed APKs that scoped storage exposes only as content URIs. */
class ShareLyFileProvider : FileProvider() {
    override fun getType(uri: Uri): String = if (uri.isApkAlias()) APK_MIME_TYPE else super.getType(uri) ?: BINARY_MIME_TYPE

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        if (!uri.isApkAlias()) return super.query(uri, projection, selection, selectionArgs, sortOrder)
        val columns = projection ?: arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE)
        return MatrixCursor(columns, 1).apply {
            if (Build.VERSION.SDK_INT >= 29) {
                asOwner { findApk(uri) }?.let { apk ->
                    addRow(columns.map { column ->
                        when (column) {
                            OpenableColumns.DISPLAY_NAME -> apk.name
                            OpenableColumns.SIZE -> apk.size
                            else -> null
                        }
                    })
                }
            }
        }
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        if (!uri.isApkAlias()) return super.openFile(uri, mode)
        if (mode != "r") throw SecurityException("APK installer grants are read-only")
        return asOwner {
            val apk = if (Build.VERSION.SDK_INT >= 29) findApk(uri) else null
            apk?.let { context?.contentResolver?.openFileDescriptor(it.uri, "r") }
        } ?: throw FileNotFoundException("The received APK is no longer available")
    }

    @RequiresApi(29)
    private fun findApk(alias: Uri): ReceivedApk? {
        val parts = alias.pathSegments
        if (parts.size != 3) return null
        val item = DownloadId.parse(parts[1], parts[2]) ?: return null
        val uri = ContentUris.withAppendedId(MediaStore.Downloads.getContentUri(item.volume), item.id)
        val context = context ?: return null
        val columns = arrayOf(
            MediaStore.Downloads.DISPLAY_NAME, MediaStore.Downloads.SIZE, MediaStore.Downloads.RELATIVE_PATH,
            MediaStore.Downloads.OWNER_PACKAGE_NAME, MediaStore.Downloads.IS_PENDING,
        )
        return context.contentResolver.query(uri, columns, null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst() || cursor.getString(3) != context.packageName || cursor.getInt(4) != 0 ||
                !isInsideDownloadFolder(cursor.getString(2), downloadsRelativePath)
            ) return null
            val name = cursor.getString(0)?.takeIf { it.endsWith(".apk", ignoreCase = true) } ?: return null
            ReceivedApk(uri, name, cursor.getLong(1))
        }
    }

    private inline fun <T> asOwner(action: () -> T): T {
        // The framework checks the caller's grant for this alias. Access MediaStore as its owner.
        val caller = Binder.clearCallingIdentity()
        return try { action() } finally { Binder.restoreCallingIdentity(caller) }
    }

    private data class ReceivedApk(val uri: Uri, val name: String, val size: Long)

    private data class DownloadId(val volume: String, val id: Long) {
        companion object {
            fun parse(volume: String, rowId: String): DownloadId? {
                if (volume != MediaStore.VOLUME_EXTERNAL && volume != MediaStore.VOLUME_EXTERNAL_PRIMARY) return null
                val id = rowId.toLongOrNull()?.takeIf { it > 0 } ?: return null
                return DownloadId(volume, id)
            }
        }
    }

    companion object {
        private const val APK_ALIAS = "received-apk"

        private fun Uri.isApkAlias() = pathSegments.firstOrNull() == APK_ALIAS

        internal fun receivedApkUri(context: Context, saved: Uri): Uri? {
            val authority = "${context.packageName}.fileprovider"
            if (saved.scheme != ContentResolver.SCHEME_CONTENT) return null
            if (saved.authority == authority && saved.pathSegments.firstOrNull() == "downloads_sharely") return saved
            val parts = saved.pathSegments
            if (Build.VERSION.SDK_INT < 29 || saved.authority != MediaStore.AUTHORITY || parts.size != 3 || parts[1] != "downloads") return null
            val item = DownloadId.parse(parts[0], parts[2]) ?: return null
            return Uri.Builder().scheme(ContentResolver.SCHEME_CONTENT).authority(authority)
                .appendPath(APK_ALIAS).appendPath(item.volume).appendPath(item.id.toString()).build()
        }
    }
}
