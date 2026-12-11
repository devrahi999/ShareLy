package com.sharely.share.data

import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.repository.UriSource
import com.sharely.share.server.normalizedMimeType

internal enum class ShareMode { FILES, VIEW_ONCE, VOICE_NOTE }

internal const val VOICE_NOTE_MIME = "audio/mp4"
internal const val VOICE_NOTE_NAME = "Voice note.m4a"
internal const val VOICE_NOTE_MAX_MILLIS = 120_000
internal const val VOICE_NOTE_MAX_BYTES = 1_200_000L
internal const val MAX_VIEW_ONCE_BYTES = 8L * 1024 * 1024 * 1024

private val protectedImages = setOf("image/jpeg", "image/png", "image/gif", "image/webp", "image/bmp", "image/heic", "image/heif", "image/avif")

internal fun isProtectedPreviewMime(raw: String): Boolean = normalizedMimeType(raw).let {
    it in protectedImages || it == "application/pdf" || it.startsWith("audio/") || it.startsWith("video/")
}

internal fun StagedFile.canShareViewOnce() = source is UriSource && isProtectedPreviewMime(mimeType)

internal fun ShareMode.acceptsPrivateBatch(count: Int, bytes: Long): Boolean = when (this) {
    ShareMode.VIEW_ONCE -> count in 1..FileQueueRepository.MAX_FILES && bytes in 0..MAX_VIEW_ONCE_BYTES
    ShareMode.VOICE_NOTE -> count == 1 && bytes in 1..VOICE_NOTE_MAX_BYTES
    ShareMode.FILES -> false
}
