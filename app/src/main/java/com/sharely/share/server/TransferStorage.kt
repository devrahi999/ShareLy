package com.sharely.share.server

import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.repository.UriSource
import java.io.InputStream
import java.io.OutputStream

internal data class SavedUpload(
    val fileName: String,
    val uriString: String,
)

internal interface ExistingDownload

internal data class ProtectedPdfPage(val jpeg: ByteArray, val pageCount: Int)

internal interface TransferStorage {
    fun openDownload(file: StagedFile): InputStream
    fun previewLength(file: StagedFile): Long? = file.size
    fun makeThumbnail(file: StagedFile): ByteArray? = null
    fun renderProtectedPdfPage(file: StagedFile, index: Int): ProtectedPdfPage? = null
    fun canReceiveUploads(): Boolean
    fun prepareUpload(name: String, mimeType: String, relativePath: String? = null): PendingUpload
    fun findDuplicate(name: String, size: Long, relativePath: String?): ExistingDownload? = null
}

/** Opens the raw document or base APK. Split bundles use ZipStreamer instead. */
internal fun TransferStorage.openSource(file: StagedFile): InputStream = when (val source = file.source) {
    is UriSource -> openDownload(file)
    is ApkSource -> source.baseApk.inputStream()
}

internal interface UploadSink {
    fun openOutputStream(): OutputStream
    fun discard()
}

internal interface PendingUpload : UploadSink {
    fun openInputStream(): InputStream
    fun publish(replacing: ExistingDownload? = null): SavedUpload
}
