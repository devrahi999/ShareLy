package com.sharely.share.server

import io.ktor.http.Headers
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readUTF8Line
import io.ktor.utils.io.readUntil
import io.ktor.utils.io.skipIfFound
import io.ktor.utils.io.writeFully
import java.io.IOException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.io.bytestring.ByteString

internal class UploadRejected(val status: HttpStatusCode) : IOException("Upload rejected: ${status.value}")

private val boundaryCharacters = Regex("[a-zA-Z0-9'()+_,./:=? -]{1,70}")
private val crlf = ByteString(byteArrayOf(13, 10))
private val finalSuffix = ByteString(byteArrayOf(45, 45))

/** Browser FormData contains only files. Frame parts without aggregating form fields or epilogues. */
internal suspend fun ByteReadChannel.forEachFilePart(boundary: String?, handle: suspend (PartData.FileItem) -> Unit) {
    if (boundary == null || !boundaryCharacters.matches(boundary) || boundary.endsWith(' ')) invalidMultipart()
    val first = ByteString("--$boundary\r\n".encodeToByteArray())
    val next = ByteString("\r\n--$boundary".encodeToByteArray())
    if (!readFraming { skipIfFound(first) }) invalidMultipart()

    while (true) {
        val headers = readFraming { readPartHeaders() }
        val lastPart = coroutineScope {
            val bytes = ByteChannel(autoFlush = true)
            val file = readFraming { PartData.FileItem({ bytes }, { bytes.cancel(null) }, headers) }
            if (file.originalFileName.isNullOrBlank()) invalidMultipart()
            val reader = async {
                // A framing failure cancels the part writer and propagates out of this scope.
                val last = readFraming { copyPartBody(next, bytes) }
                bytes.flushAndClose()
                last
            }
            try {
                handle(file)
                reader.await()
            } finally {
                file.dispose()
                reader.cancel()
            }
        }
        if (lastPart) return
    }
}

/** Returns true at the closing delimiter; boundary-like bytes with a different suffix are payload. */
private suspend fun ByteReadChannel.copyPartBody(delimiter: ByteString, output: ByteChannel): Boolean {
    while (true) {
        readUntil(delimiter, output)
        if (skipIfFound(crlf)) return false

        val closing = skipIfFound(finalSuffix)
        if (closing) {
            val hasNewline = skipIfFound(crlf) // Some FormData encoders omit the final CRLF.
            val hasMore = awaitContent()
            if (closedCause != null || (hasNewline && hasMore)) invalidMultipart()
            if (!hasMore) return true
        }

        output.writeFully(delimiter.toByteArray())
        if (closing) output.writeFully(finalSuffix.toByteArray())
    }
}

private suspend fun ByteReadChannel.readPartHeaders(): Headers {
    val headers = HeadersBuilder()
    var remaining = 8 * 1024
    repeat(16) {
        if (remaining <= 0) invalidMultipart()
        val line = readUTF8Line(remaining) ?: invalidMultipart()
        if (line.isEmpty()) return headers.build()
        remaining -= line.length + 2
        val colon = line.indexOf(':')
        if (colon <= 0) invalidMultipart()
        headers.append(line.substring(0, colon), line.substring(colon + 1).trim())
    }
    invalidMultipart()
}

private suspend inline fun <T> readFraming(block: () -> T): T = try {
    block()
} catch (_: IOException) {
    invalidMultipart()
} catch (_: IllegalArgumentException) {
    invalidMultipart()
}

private fun invalidMultipart(): Nothing = throw UploadRejected(HttpStatusCode.BadRequest)
