package com.sharely.share.ui.main

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.ParcelFileDescriptor
import androidx.exifinterface.media.ExifInterface
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.renderPdfPage
import com.sharely.share.data.repository.PendingIncomingFile
import com.sharely.share.server.BINARY_MIME_TYPE
import com.sharely.share.server.normalizedMimeType
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal enum class PendingPreviewType { IMAGE, VIDEO, AUDIO, PDF, TEXT }

internal data class PendingPreviewTarget(val type: PendingPreviewType, val file: File)

internal fun incomingPreviewType(mimeType: String?, fileName: String): PendingPreviewType? {
    val mime = normalizedMimeType(mimeType)
    return when {
        mime.startsWith("image/") -> PendingPreviewType.IMAGE
        mime.startsWith("video/") -> PendingPreviewType.VIDEO
        mime.startsWith("audio/") -> PendingPreviewType.AUDIO
        mime == "application/pdf" -> PendingPreviewType.PDF
        mime.startsWith("text/") -> PendingPreviewType.TEXT
        mime != BINARY_MIME_TYPE -> null
        else -> when (fileName.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif", "avif" -> PendingPreviewType.IMAGE
            "mp4", "m4v", "mov", "3gp", "mkv", "webm", "avi" -> PendingPreviewType.VIDEO
            "mp3", "m4a", "aac", "wav", "flac", "ogg", "oga", "opus" -> PendingPreviewType.AUDIO
            "pdf" -> PendingPreviewType.PDF
            "txt", "md", "csv", "tsv", "log", "html", "htm" -> PendingPreviewType.TEXT
            else -> null
        }
    }
}

internal const val PREVIEW_BITMAP_EDGE = 2_048
internal const val PREVIEW_TEXT_LIMIT = 64_000
private val previewDecoder = Dispatchers.IO.limitedParallelism(2)

internal suspend fun <T> loadPendingPreview(decode: () -> T?): T? = withContext(previewDecoder) {
    try {
        decode()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null // A file can be corrupt, unsupported, or gone after sharing stops.
    } catch (_: OutOfMemoryError) {
        null // A renderer can need additional working memory even with bounded output.
    }
}

internal suspend fun resolvePendingPreview(cacheDir: File, source: IncomingSource, incoming: PendingIncomingFile): PendingPreviewTarget? {
    val type = incomingPreviewType(incoming.mimeType, incoming.fileName) ?: return null
    return loadPendingPreview {
        val directory = cacheDir.canonicalFile.resolve(source.pendingCacheDirectoryName)
        val file = incoming.tempFile.canonicalFile
        // The repository creates direct children of its own cache directory. Never expose a pending file via FileProvider.
        if (file.parentFile == directory && file.isFile && file.canRead()) PendingPreviewTarget(type, file) else null
    }
}

internal fun incomingImageSampleSize(width: Int, height: Int, maxEdge: Int): Int? {
    if (width <= 0 || height <= 0 || maxEdge <= 0) return null
    var sample = 1
    val longest = maxOf(width, height).toLong()
    while (longest > maxEdge.toLong() * sample && sample < (1 shl 30)) sample *= 2
    return sample
}

internal fun decodePendingImage(file: File, maxEdge: Int): Bitmap? {
    val limit = maxEdge.coerceAtMost(PREVIEW_BITMAP_EDGE)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    val sample = incomingImageSampleSize(bounds.outWidth, bounds.outHeight, limit) ?: return null
    val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
        inSampleSize = sample
        inScaled = false
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }) ?: return null
    var result: Bitmap? = null
    try {
        // Guard against decoder rounding or a file changing between bounds and pixel reads.
        if (maxOf(bitmap.width, bitmap.height) > limit) return null
        val exif = try {
            ExifInterface(file)
        } catch (_: IOException) {
            null // The pixels can still be valid even if orientation metadata isn't readable.
        }
        val rotation = exif?.rotationDegrees ?: 0
        val flipped = exif?.isFlipped == true
        result = if (rotation == 0 && !flipped) bitmap else {
            val matrix = Matrix().apply {
                if (flipped) setScale(-1f, 1f)
                if (rotation != 0) postRotate(rotation.toFloat())
            }
            Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
        }
        return result
    } finally {
        // Only recycle the intermediate; the displayed bitmap may still be in a render frame.
        if (result !== bitmap) bitmap.recycle()
    }
}

internal fun renderPendingPdfPage(file: File, requestedPage: Int) =
    renderPdfPage(ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY), requestedPage, PREVIEW_BITMAP_EDGE)

internal data class PendingTextPreview(val text: String, val truncated: Boolean)

internal fun readPendingText(file: File): PendingTextPreview = file.inputStream().buffered().use { input ->
    input.mark(2)
    val signature = (input.read() shl 8) or input.read()
    val charset = when (signature) {
        0xFEFF -> Charsets.UTF_16BE
        0xFFFE -> Charsets.UTF_16LE
        else -> Charsets.UTF_8.also { input.reset() }
    }
    val chars = CharArray(PREVIEW_TEXT_LIMIT + 2) // One extra data character and a possible UTF-8 BOM.
    val reader = input.reader(charset)
    var count = 0
    while (count < chars.size) {
        val read = reader.read(chars, count, chars.size - count)
        if (read < 0) break
        count += read
    }
    val start = if (count > 0 && chars[0] == '\uFEFF') 1 else 0
    val length = count - start
    var shown = minOf(length, PREVIEW_TEXT_LIMIT)
    if (length > shown && chars[start + shown - 1].isHighSurrogate()) shown--
    PendingTextPreview(String(chars, start, shown), length > PREVIEW_TEXT_LIMIT)
}
