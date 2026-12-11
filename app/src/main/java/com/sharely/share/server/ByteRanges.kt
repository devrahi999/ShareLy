package com.sharely.share.server

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal sealed interface PreviewRange {
    data object Full : PreviewRange
    data object Unsatisfiable : PreviewRange
    data class Slice(val first: Long, val last: Long) : PreviewRange {
        val length get() = last - first + 1
    }
}

private val byteRange = Regex("([0-9]*)-([0-9]*)")

/** Native media players use one range at a time. Ignore other units and multipart ranges. */
internal fun parsePreviewRange(header: String?, length: Long): PreviewRange {
    if (header == null || !header.substringBefore('=').trim().equals("bytes", ignoreCase = true)) return PreviewRange.Full
    val value = header.substringAfter('=', "").trim()
    if (',' in value) return PreviewRange.Full
    val (start, end) = byteRange.matchEntire(value)?.destructured ?: return PreviewRange.Unsatisfiable
    if (length <= 0L || (start.isEmpty() && end.isEmpty())) return PreviewRange.Unsatisfiable
    fun String.position() = trimStart('0').ifEmpty { "0" }.toLongOrNull() ?: Long.MAX_VALUE
    if (start.isEmpty()) {
        val suffix = end.position()
        return if (suffix == 0L) PreviewRange.Unsatisfiable else PreviewRange.Slice(length - minOf(length, suffix), length - 1)
    }
    val first = start.position()
    val last = if (end.isEmpty()) length - 1 else minOf(end.position(), length - 1)
    return if (first > last) PreviewRange.Unsatisfiable else PreviewRange.Slice(first, last)
}

/** File-backed streams seek with skip(); pipe-backed providers can still be read in bounded chunks. */
internal suspend fun InputStream.skipToByte(offset: Long, buffer: ByteArray) {
    val context = currentCoroutineContext()
    var remaining = offset
    var trySeek = true
    while (remaining > 0L) {
        context.ensureActive()
        val skipped = if (!trySeek) 0 else try { skip(remaining) } catch (_: IOException) { 0 }
        if (skipped > 0) {
            remaining -= skipped
        } else {
            trySeek = false
            val count = read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
            if (count < 0) throw EOFException("Could not reach the start of the preview range")
            if (count == 0) {
                if (read() < 0) throw EOFException("Could not reach the start of the preview range")
                remaining--
            } else remaining -= count
        }
    }
}

/** Copy exactly the slice, without consuming any adjacent bytes. */
internal suspend fun InputStream.copyByteSlice(output: OutputStream, length: Long, buffer: ByteArray, checkAccess: () -> Unit = {}) {
    val context = currentCoroutineContext()
    var remaining = length
    while (remaining > 0L) {
        context.ensureActive()
        val count = read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
        if (count < 0) throw EOFException("The preview source was shortened")
        if (count == 0) {
            val next = read()
            if (next < 0) throw EOFException("The preview source was shortened")
            checkAccess()
            output.write(next)
            remaining--
        } else {
            checkAccess()
            output.write(buffer, 0, count)
            remaining -= count
        }
    }
}
