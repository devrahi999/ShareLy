package com.sharely.share.server

import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.data.repository.StagedFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivateMediaRoutesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun protectedPublicationDeniesDownloadsAndClaimsOneBrowserViewWithRanges() = runBlocking {
        val bytes = ByteArray(128) { it.toByte() }
        val video = StagedFile("content://media/clip", "café.mp4", bytes.size.toLong(), "video/mp4")
        val extra = StagedFile("content://media/extra", "ticket.pdf", 7L, "application/pdf")
        val queue = LocalFileQueue().apply {
            stage(listOf(video))
            assertTrue(publish(listOf(video.id)))
            toggleViewOnce()
            assertTrue(state.value.publishedFiles.isEmpty())
            assertFalse(publish(listOf(video.id))) // A stale ordinary confirmation cannot downgrade the draft.
            assertTrue(publish(listOf(video.id), expectedViewOnce = true))
        }
        val published = queue.state.value.publishedFiles.single()
        val policy = AtomicReference(PinPolicy("1234", 1))
        val pairing = PairingGate(policySource = policy::get)
        val storage = MemoryTransferStorage().apply { contents[published.id] = bytes }
        val server = server(queue, pairing, storage)
        try {
            val url = "http://127.0.0.1:${server.start()}"
            val key = "$VIEW_ONCE_PATH/${published.id}"
            val preview = "$PREVIEW_PATH/${published.id}"
            val tokens = List(2) { pairing.token("1234") }

            assertEquals(401, get(url, "$DOWNLOAD_PATH/${published.id}").statusCode())
            assertEquals(403, get(url, "$DOWNLOAD_PATH/${published.id}", tokens[0]).statusCode())
            assertEquals(404, get(url, "$DOWNLOAD_PATH/${video.id}", tokens[0]).statusCode())
            assertEquals(403, get(url, ZIP_PATH, tokens[0]).statusCode())
            assertEquals(403, get(url, "$THUMBNAIL_PATH/${published.id}", tokens[0]).statusCode())
            assertEquals(403, get(url, preview, tokens[0]).statusCode())
            assertTrue(storage.opens.isEmpty())
            assertEquals("true", get(url, "/api/files", tokens[0]).json().jsonArray.single().jsonObject["viewOnce"]?.jsonPrimitive?.content)
            assertEquals(401, post(url, "$key/open", null).statusCode())

            val pending = tokens.map { token -> client.sendAsync(postRequest(url, "$key/open", token, "{}"), HttpResponse.BodyHandlers.ofByteArray()) }
            val results = pending.map { it.get(5, TimeUnit.SECONDS) }
            assertEquals(listOf(200, 409), results.map { it.statusCode() }.sorted())
            val winner = results.indexOfFirst { it.statusCode() == 200 }
            val owner = tokens[winner]
            val other = tokens[1 - winner]
            val lease = results[winner].json().jsonObject.getValue("view").jsonPrimitive.content
            val playback = "$preview?view=$lease"
            assertEquals(403, get(url, playback, other).statusCode())
            assertEquals(410, post(url, "$key/close", other, """{"view":"$lease"}""").statusCode())
            val slice = get(url, playback, owner, "bytes=12-31")
            assertEquals(206, slice.statusCode())
            assertEquals("no-store", slice.headers().firstValue("Cache-Control").get())
            assertArrayEquals(bytes.copyOfRange(12, 32), slice.body())
            assertEquals(204, post(url, "$key/renew", owner, """{"view":"$lease"}""").statusCode())
            assertEquals(204, post(url, "$key/close", owner, """{"view":"$lease"}""").statusCode())
            assertEquals(403, get(url, playback, owner).statusCode())

            // Updating the draft with another file never gives an already-opened file a fresh ID.
            queue.stage(listOf(extra))
            assertTrue(queue.publish(listOf(video.id, extra.id), expectedViewOnce = true))
            assertEquals(published.id, queue.state.value.publishedFiles.first().id)
            assertEquals("used", get(url, "/api/files", owner).json().jsonArray.first().jsonObject["viewState"]?.jsonPrimitive?.content)
            assertEquals(409, post(url, "$key/open", other).statusCode())
            queue.remove(video.id)
            assertEquals(404, get(url, playback, owner).statusCode())
        } finally {
            server.stop()
        }
    }

    @Test
    fun protectedPdfServesOnlyRenderedPagesAndOldPinCannotKeepOrReopenTheView() = runBlocking {
        val pdf = StagedFile("content://docs/ticket", "ticket.pdf", 15, "application/pdf")
        val queue = LocalFileQueue().apply {
            stage(listOf(pdf))
            toggleViewOnce()
            assertTrue(publish(listOf(pdf.id), expectedViewOnce = true))
        }
        val id = queue.state.value.publishedFiles.single().id
        val policy = AtomicReference(PinPolicy("1234", 1))
        val pairing = PairingGate(policySource = policy::get)
        val page = byteArrayOf(1, 4, 0, 7)
        val backing = MemoryTransferStorage()
        val storage = object : TransferStorage by backing {
            override fun renderProtectedPdfPage(file: StagedFile, index: Int): ProtectedPdfPage? {
                assertEquals(pdf.source, file.source)
                return if (index == 1) ProtectedPdfPage(page, 2) else null
            }
        }
        val server = server(queue, pairing, storage)
        try {
            val url = "http://127.0.0.1:${server.start()}"
            val token = pairing.token("1234")
            val claim = "$VIEW_ONCE_PATH/$id/open"
            val lease = post(url, claim, token).json().jsonObject.getValue("view").jsonPrimitive.content
            val path = "$PREVIEW_PATH/$id?view=$lease"
            assertEquals(400, get(url, path, token).statusCode()) // Never streams the raw document.
            val jpeg = get(url, "$path&page=1", token)
            assertEquals(200, jpeg.statusCode())
            assertEquals("image/jpeg", jpeg.headers().firstValue("Content-Type").get())
            assertEquals("2", jpeg.headers().firstValue("X-ShareLy-Page-Count").get())
            assertArrayEquals(page, jpeg.body())
            assertTrue(backing.opens.isEmpty())

            policy.set(PinPolicy("4321", 2))
            assertEquals(401, get(url, "$path&page=1", token).statusCode())
            val replacement = pairing.token("4321")
            assertEquals(403, get(url, "$path&page=1", replacement).statusCode())
            assertEquals(409, post(url, claim, replacement).statusCode())
        } finally {
            server.stop()
        }
    }

    @Test
    fun voiceNotesArePinGatedRangeStreamsOutsideOfFileDownloadsAndDisappearOnStop() = runBlocking {
        val store = PrivateMediaStore(temp.newFolder(), "local")
        val media = store.beginSession()
        val bytes = byteArrayOf(0, 1, 2, 3, 4)
        val recording = temp.newFile("recording.m4a").apply { writeBytes(bytes) }
        assertTrue(media.publishVoice(recording))
        assertFalse(recording.exists())
        val note = media.browserVoices().single()
        val pairing = PairingGate(policySource = { PinPolicy("1234", 1) })
        val server = server(LocalFileQueue(), pairing, MemoryTransferStorage(), media)
        try {
            val url = "http://127.0.0.1:${server.start()}"
            val path = "$VOICE_NOTES_PATH/${note.id}"
            val token = pairing.token("1234")
            assertEquals(401, get(url, VOICE_NOTES_PATH).statusCode())
            assertEquals(401, get(url, path).statusCode())
            assertEquals(note.id, get(url, VOICE_NOTES_PATH, token).json().jsonArray.single().jsonObject["id"]?.jsonPrimitive?.content)
            assertEquals(404, get(url, "$DOWNLOAD_PATH/${note.id}", token).statusCode())
            assertTrue(get(url, "/api/files", token).json().jsonArray.isEmpty())
            val slice = get(url, path, token, "bytes=-2")
            assertEquals(206, slice.statusCode())
            assertEquals("audio/mp4", slice.headers().firstValue("Content-Type").get())
            assertEquals("no-store", slice.headers().firstValue("Cache-Control").get())
            assertArrayEquals(bytes.takeLast(2).toByteArray(), slice.body())
            media.close()
            assertFalse(note.file.exists())
            assertEquals(404, get(url, path, token).statusCode())
            assertTrue(get(url, VOICE_NOTES_PATH, token).json().jsonArray.isEmpty())
        } finally {
            media.close()
            server.stop()
        }
    }

    private fun server(queue: LocalFileQueue, pairing: PairingGate, storage: TransferStorage, media: PrivateMediaStore.Session? = null) =
        KtorFileServer("127.0.0.1", 0, DashboardAssets.load { ByteArray(0) }, queue, ClipboardRepository(), pairing, storage,
            TransferProgress(), privateMedia = media)

    private fun get(url: String, path: String, token: String? = null, range: String? = null) =
        client.send(request(url, path, token).apply { if (range != null) header("Range", range) }.build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun post(url: String, path: String, token: String?, body: String = "{}") =
        client.send(postRequest(url, path, token, body), HttpResponse.BodyHandlers.ofByteArray())

    private fun postRequest(url: String, path: String, token: String?, body: String) = request(url, path, token)
        .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build()

    private fun request(url: String, path: String, token: String?) = HttpRequest.newBuilder(URI.create("$url$path")).timeout(Duration.ofSeconds(5))
        .apply { if (token != null) header(AUTH_TOKEN_HEADER, token) }

    private fun PairingGate.token(pin: String) = checkNotNull((pair(pin) as PairingResult.Paired).token)
    private fun HttpResponse<ByteArray>.json() = Json.parseToJsonElement(body().decodeToString())

    private companion object { val client: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build() }
}
