package com.sharely.share.server

import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.data.repository.StagedFile
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

internal const val PREVIEW_PATH = "/api/preview"
internal const val THUMBNAIL_PATH = "/api/thumbnail"
internal const val VOICE_NOTES_PATH = "/api/voice-notes"

internal fun Route.mediaPreviews(
    queue: LocalFileQueue, storage: TransferStorage, pairing: PairingGate, gate: ViewOnceGate, privateMedia: PrivateMediaStore.Session?,
    idleActivity: LocalIdleTracker,
) {
    val previews = Semaphore(4)
    val thumbnails = Semaphore(2)
    get("$THUMBNAIL_PATH/{id}") {
        if (!call.authorize(pairing, attachment = true)) return@get
        val publication = queue.state.value
        val file = publication.publishedFiles.firstOrNull { it.id == call.parameters["id"] }
        if (file == null) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        if (publication.hasProtectedPublication) {
            call.respond(HttpStatusCode.Forbidden)
            return@get
        }
        if (!normalizedMimeType(file.mimeType).startsWith("image/")) {
            call.respond(HttpStatusCode.UnsupportedMediaType)
            return@get
        }
        call.withLocalTransfer(idleActivity) {
            thumbnails.withPermit {
                call.serveMedia {
                    if (!call.mediaStillAccessible(file, queue, pairing)) return@serveMedia
                    val bytes = storage.makeThumbnail(file)
                    if (!call.mediaStillAccessible(file, queue, pairing)) return@serveMedia
                    if (bytes == null) call.respond(HttpStatusCode.UnsupportedMediaType) else {
                        call.response.header(HttpHeaders.CacheControl, "private, max-age=300")
                        call.response.header("Cross-Origin-Resource-Policy", "same-origin")
                        call.respondBytes(bytes, ContentType.Image.JPEG)
                    }
                }
            }
        }
    }
    get("$PREVIEW_PATH/{id}") {
        if (!call.authorize(pairing, attachment = true)) return@get
        val publication = queue.state.value
        val file = publication.publishedFiles.firstOrNull { it.id == call.parameters["id"] }
        if (file == null) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        val protected = publication.hasProtectedPublication
        val token = call.pairingToken(attachment = true)
        val lease = call.request.queryParameters.getAll("view")?.singleOrNull()
        fun available() = if (protected) gate.allows(file.id, lease, token) else queue.state.value.containsPublication(file.id)
        suspend fun permitted(): Boolean {
            if (!call.authorize(pairing, attachment = true)) return false
            if (available()) return true
            call.respond(if (protected) HttpStatusCode.Forbidden else HttpStatusCode.NotFound)
            return false
        }
        if (!permitted()) return@get
        val mime = normalizedMimeType(file.mimeType)
        if (!isPreviewMime(mime)) {
            call.respond(HttpStatusCode.UnsupportedMediaType)
            return@get
        }
        call.withTransferSlot(previews, idleActivity) {
            call.serveMedia {
                if (protected && mime == "application/pdf") {
                    val index = call.request.queryParameters.getAll("page")?.singleOrNull()?.toIntOrNull()?.takeIf { it >= 0 }
                    if (index == null) call.respond(HttpStatusCode.BadRequest)
                    else {
                        val page = storage.renderProtectedPdfPage(file, index)
                        if (permitted()) {
                            if (page == null) call.respond(HttpStatusCode.UnsupportedMediaType) else {
                                call.inlineHeaders(ContentType.Image.JPEG.toString(), "Page ${index + 1}.jpg")
                                call.response.header("X-ShareLy-Page-Count", page.pageCount.toString())
                                call.respondBytes(page.jpeg, ContentType.Image.JPEG)
                            }
                        }
                    }
                } else {
                    val length = storage.previewLength(file) ?: storage.openSource(file).use { streamBytes(it, null, ByteArray(TRANSFER_BUFFER_SIZE)) }
                    call.preview(length, mime, file.name, { storage.openSource(file) }, ::permitted) { available() && pairing.allows(token) }
                }
            }
        }
    }
    get("$VOICE_NOTES_PATH/{id}") {
        if (!call.authorize(pairing, attachment = true)) return@get
        val id = call.parameters["id"]
        val media = privateMedia
        val note = media?.browserVoices()?.firstOrNull { it.id == id }
        if (media == null || note == null) {
            call.respond(HttpStatusCode.NotFound)
            return@get
        }
        val token = call.pairingToken(attachment = true)
        val revision = pairing.authorizedRevision(token) ?: return@get call.respondUnauthorized()
        fun available() = media.browserVoices().any { it.id == note.id } && pairing.authorizedRevision(token) == revision
        call.withTransferSlot(previews, idleActivity) {
            call.serveMedia {
                call.preview(note.size, note.mimeType, note.name, note.file::inputStream, {
                    if (!call.authorize(pairing, attachment = true)) false else if (available()) true
                    else { call.respond(HttpStatusCode.Gone); false }
                }, ::available)
            }
        }
    }
}

private fun isPreviewMime(mime: String): Boolean = mime.startsWith("video/") || mime.startsWith("audio/") || mime == "application/pdf" ||
    mime.startsWith("image/")

private suspend fun ApplicationCall.mediaStillAccessible(file: StagedFile, queue: LocalFileQueue, pairing: PairingGate): Boolean {
    if (!authorize(pairing, attachment = true)) return false
    if (queue.state.value.containsPublication(file.id)) return true
    respond(HttpStatusCode.NotFound)
    return false
}

private suspend fun ApplicationCall.preview(
    length: Long, mime: String, name: String, open: () -> InputStream, permitted: suspend () -> Boolean, checkAccess: () -> Boolean,
) {
    val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
    val headers = request.headers.getAll(HttpHeaders.Range)
    // There is no stable validator for an arbitrary content URI; If-Range must get the full representation.
    val range = parsePreviewRange(headers?.singleOrNull().takeUnless { request.headers[HttpHeaders.IfRange] != null }, length)
    if (!permitted()) return
    response.header(HttpHeaders.AcceptRanges, "bytes")
    if (range is PreviewRange.Unsatisfiable) {
        response.header(HttpHeaders.ContentRange, "bytes */$length")
        respond(HttpStatusCode.RequestedRangeNotSatisfiable)
        return
    }
    val slice = range as? PreviewRange.Slice
    val bytes = slice?.length ?: length
    open().use { input ->
        if (slice != null) input.skipToByte(slice.first, buffer)
        if (!permitted()) return
        inlineHeaders(mime, name)
        if (slice != null) response.header(HttpHeaders.ContentRange, "bytes ${slice.first}-${slice.last}/$length")
        respondOutputStream(ContentType.parse(mime), if (slice == null) HttpStatusCode.OK else HttpStatusCode.PartialContent, contentLength = bytes) {
            input.copyByteSlice(this, bytes, buffer) {
                if (!checkAccess()) throw IOException("Preview access was revoked")
            }
        }
    }
}

private fun ApplicationCall.inlineHeaders(mime: String, name: String) {
    // A preview URL can be opened directly as a document. Do not let active formats run on the portal origin.
    val policy = "default-src 'none'; base-uri 'none'; frame-ancestors 'self'; form-action 'none'"
    response.header("Content-Security-Policy", if (mime == "application/pdf") policy else "$policy; sandbox")
    response.header("Cross-Origin-Resource-Policy", "same-origin")
    response.header(HttpHeaders.ContentDisposition, attachmentDisposition(name, inline = true))
}

private suspend inline fun ApplicationCall.serveMedia(crossinline block: suspend () -> Unit) = withContext(Dispatchers.IO) {
    try {
        block()
    } catch (error: FileNotFoundException) {
        if (response.isCommitted) throw error else respond(HttpStatusCode.Gone)
    } catch (error: SecurityException) {
        if (response.isCommitted) throw error else respond(HttpStatusCode.Gone)
    } catch (error: IOException) {
        if (response.isCommitted) throw error else respond(HttpStatusCode.Conflict)
    }
}
