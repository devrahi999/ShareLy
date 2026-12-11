package com.sharely.share.server

import com.sharely.share.data.ShareMode
import com.sharely.share.data.VOICE_NOTE_MIME
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.PartialChannel
import com.sharely.share.data.repository.PartialTransferStore
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.data.repository.ResumeFile
import com.sharely.share.data.repository.sha256
import com.sharely.share.nearby.NearbyDecision
import com.sharely.share.nearby.NearbyOffer
import com.sharely.share.nearby.NearbyPairing
import com.sharely.share.nearby.NearbyResume
import com.sharely.share.nearby.PAIR_TOKEN_HEADER
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ResumableUploadRoutesTest {
    @get:Rule val temporary = TemporaryFolder()
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()

    @Test
    fun browserContinuesAtExactOffsetsAndDoesNotSaveTwiceAfterALostReceipt() = runBlocking {
        val storage = MemoryTransferStorage()
        val history = History()
        val body = ByteArray(TRANSFER_BUFFER_SIZE * 2 + 11) { (it * 37 % 251).toByte() }
        val first = "one".encodeToByteArray()
        val manifest = ResumeManifest(listOf(file("café.txt", first), file("旅.bin", body), file("empty.txt", byteArrayOf())))
        val id = newId()
        withServer(storage, history) { url ->
            assertEquals(listOf(0L, 0L, 0L), checkpoint(url, id, manifest).offsets())
            val prefixLength = TRANSFER_BUFFER_SIZE + 13
            assertEquals(408, suffix(url, id, 0, first + body.copyOf(prefixLength), interrupted = true).statusCode())
            assertTrue(storage.uploads.isEmpty())
            assertTrue(history.rows.value.isEmpty())

            val checkpoint = checkpoint(url, id, manifest)
            val offset = (first.size + prefixLength).toLong()
            assertEquals(listOf(first.size.toLong(), prefixLength.toLong(), 0L), checkpoint.offsets())
            assertEquals(offset.toString(), checkpoint.headers().firstValue(RESUME_OFFSET_HEADER).orElseThrow())
            assertEquals(409, suffix(url, id, 0, first + body).statusCode())
            assertTrue(storage.uploads.isEmpty())
            val reply = suffix(url, id, offset, body.copyOfRange(prefixLength, body.size))
            assertEquals(201, reply.statusCode())
            assertEquals(reply.json(), checkpoint(url, id, manifest).json()["receipt"])
            assertEquals(listOf("café.txt", "旅.bin", "empty.txt"), history.rows.value.map(TransferEntity::fileName))
            assertEquals(3, storage.uploads.size)
            assertTrue(storage.uploads.all { it.published })
            assertArrayEquals(first, storage.uploads[0].data.toByteArray())
            assertArrayEquals(body, storage.uploads[1].data.toByteArray())
            assertEquals(0, storage.uploads[2].data.size())
            assertTrue(partialFiles().isEmpty())
        }
    }

    @Test
    fun uploadIdsAreBoundToBrowserAuthorizationAndLocalStopAndCancelRevokeThem() = runBlocking {
        val policy = AtomicReference(PinPolicy("1234", 1))
        val gate = PairingGate(policy::get)
        val storage = MemoryTransferStorage()
        val contents = "report".encodeToByteArray()
        val manifest = ResumeManifest(listOf(file("report.txt", contents)))
        val partials = PartialTransferStore(temporary.root)
        val id = newId()
        withServer(storage, pairing = gate, partials = partials) { url ->
            val first = mapOf(AUTH_TOKEN_HEADER to pair(url, "1234"))
            val second = mapOf(AUTH_TOKEN_HEADER to pair(url, "1234"))
            assertEquals(listOf(0L), checkpoint(url, id, manifest, first).offsets())
            assertEquals(408, suffix(url, id, 0, contents.copyOf(2), first, interrupted = true).statusCode())
            assertEquals(listOf(2L), checkpoint(url, id, manifest, first).offsets())
            assertEquals(listOf(0L), checkpoint(url, id, manifest, second).offsets())
            policy.set(PinPolicy("4321", 2))
            assertEquals(401, checkpoint(url, id, manifest, first).statusCode())
            assertEquals(401, suffix(url, id, 2, contents.copyOfRange(2, contents.size), first).statusCode())
            assertEquals(401, discard(url, id, first).statusCode())

            val current = mapOf(AUTH_TOKEN_HEADER to pair(url, "4321"))
            assertEquals(listOf(0L), checkpoint(url, id, manifest, current).offsets())
            assertEquals(408, suffix(url, id, 0, contents.copyOf(3), current, interrupted = true).statusCode())
            assertEquals(listOf(3L), checkpoint(url, id, manifest, current).offsets())
            assertEquals(204, discard(url, id, current).statusCode())
            assertEquals(409, checkpoint(url, id, manifest, current).statusCode())
            assertEquals(409, suffix(url, id, 3, contents.copyOfRange(3, contents.size), current).statusCode())

            val cancelBeforeManifest = newId()
            assertEquals(204, discard(url, cancelBeforeManifest, current).statusCode())
            assertEquals(409, checkpoint(url, cancelBeforeManifest, manifest, current).statusCode())
            assertTrue(storage.uploads.isEmpty())
        }
        assertTrue(partialFiles().isEmpty())
        withServer(storage, partials = partials) { url ->
            assertEquals(409, suffix(url, id, 2, contents.copyOfRange(2, contents.size)).statusCode())
            assertEquals(listOf(0L), checkpoint(url, id, manifest).offsets())
        }
    }

    @Test
    fun cancelAndLocalStopRevokeExistingLeasesAndPreventNewOnes() {
        val manifest = ResumeManifest(listOf(file("one.txt", byteArrayOf(1, 2)), file("two.txt", byteArrayOf(3))))
        val partials = PartialTransferStore(temporary.root)
        for (stop in listOf(false, true)) {
            val uploads = LanResumeUploads(partials)
            val key = uploads.browserKey(newId(), 1, null)
            val plan = checkNotNull(uploads.register(key, manifest))
            plan.open(0).use { existing ->
                existing.append().use { it.write(1) }
                if (stop) uploads.close() else uploads.discardBrowser(key)
                assertEquals(401, assertThrows(UploadRejected::class.java) { plan.open(1) }.status.value)
            }
            assertTrue(partialFiles().isEmpty())
        }
    }

    @Test
    fun stoppingLocalRemovesBrowserCheckpointsWithoutTouchingApprovedOnlineBytes() = runBlocking {
        val partials = PartialTransferStore(temporary.root)
        val contents = byteArrayOf(1, 2, 3)
        val file = file("report.txt", contents)
        val manifest = ResumeManifest(listOf(file))
        val onlineScope = "approved-peer"
        val id = newId()
        partials.open(PartialChannel.ONLINE, onlineScope, 0, file).use { online ->
            online.append().use { it.write(contents, 0, 1) }
            withServer(MemoryTransferStorage(), partials = partials) { url ->
                assertEquals(listOf(0L), checkpoint(url, id, manifest).offsets())
                assertEquals(408, suffix(url, id, 0, contents.copyOf(2), interrupted = true).statusCode())
                assertEquals(listOf(2L), checkpoint(url, id, manifest).offsets())
            }
            assertArrayEquals(contents.copyOf(1), online.openInputStream().use { it.readBytes() })
        }
        assertTrue(partialFiles().all { it.parentFile?.name == PartialChannel.ONLINE.directory })
        assertEquals(1L, partials.offset(PartialChannel.ONLINE, onlineScope, 0, file))
        partials.discard(PartialChannel.ONLINE, onlineScope, 0, file)
        assertTrue(partialFiles().isEmpty())
    }

    @Test
    fun aWrongHashDiscardsTheWholeBatchBeforeAnythingReachesReview() = runBlocking {
        val history = History()
        val storage = MemoryTransferStorage()
        val inbox = PendingIncomingRepository(temporary.root)
        val review = inbox.beginSession()
        val manifest = ResumeManifest(listOf(file("one.txt", byteArrayOf(1)), file("two.txt", byteArrayOf(2, 3, 4))))
        val id = newId()
        try {
            withServer(storage, history, review = review) { url ->
                assertEquals(listOf(0L, 0L), checkpoint(url, id, manifest).offsets())
                assertEquals(408, suffix(url, id, 0, byteArrayOf(1, 2), interrupted = true).statusCode())
                assertEquals(listOf(1L, 1L), checkpoint(url, id, manifest).offsets())
                assertTrue(inbox.files.value.isEmpty())
                assertEquals(422, suffix(url, id, 2, byteArrayOf(3, 5)).statusCode())
                assertTrue(inbox.files.value.isEmpty())
                assertTrue(partialFiles().isEmpty())
                assertEquals(listOf(0L, 0L), checkpoint(url, id, manifest).offsets())
                val complete = suffix(url, id, 0, byteArrayOf(1, 2, 3, 4))
                assertEquals(201, complete.statusCode())
                assertEquals("2", complete.json()["pendingCount"]?.jsonPrimitive?.content)
                assertEquals(complete.json(), checkpoint(url, id, manifest).json()["receipt"])
                assertEquals(listOf("one.txt", "two.txt"), inbox.files.value.map { it.fileName })
                assertArrayEquals(byteArrayOf(2, 3, 4), inbox.files.value.last().tempFile.readBytes())
                assertTrue(storage.uploads.isEmpty())
                assertTrue(history.rows.value.isEmpty())
            }
        } finally {
            review.close()
        }
    }

    @Test
    fun nearbyCheckpointSurvivesLocalRestartButTheGrantDoesNot() = runBlocking {
        val storage = MemoryTransferStorage()
        val history = History()
        val partials = PartialTransferStore(temporary.root)
        val body = "nearby folder transfer".encodeToByteArray()
        val manifest = ResumeManifest(listOf(file("report.txt", body, "Notes/旅")))
        val offer = NearbyOffer("Sender", HOST, 8080, 1, body.size.toLong(),
            resume = NearbyResume(sha256(newId().encodeToByteArray()), newId(), manifest.fingerprint))
        val resume = checkNotNull(offer.resume)
        val firstId = resume.attempt
        val firstPairing = NearbyPairing().apply { setForeground(true) }
        val firstGrant = approve(firstPairing, offer)
        withServer(storage, history, partials = partials, nearby = firstPairing) { url ->
            assertEquals(400, checkpoint(url, firstId, ResumeManifest(listOf(file("other.txt", body))), firstGrant).statusCode())
            assertEquals(listOf(0L), checkpoint(url, firstId, manifest, firstGrant).offsets())
            assertEquals(408, suffix(url, firstId, 0, body.copyOf(5), firstGrant, interrupted = true).statusCode())
            assertEquals(401, checkpoint(url, firstId, manifest, firstGrant).statusCode())
            assertEquals(401, suffix(url, firstId, 5, body.copyOfRange(5, body.size), firstGrant).statusCode())
            assertTrue(storage.uploads.isEmpty())
        }
        assertTrue(partialFiles().isNotEmpty())

        val nextPairing = NearbyPairing().apply { setForeground(true) }
        val nextId = newId()
        val next = offer.copy(resume = resume.copy(attempt = nextId))
        withServer(storage, history, partials = partials, nearby = nextPairing) { url ->
            assertEquals(401, checkpoint(url, firstId, manifest, firstGrant).statusCode())
            val nextGrant = approve(nextPairing, next)
            assertNotEquals(firstGrant, nextGrant)
            assertEquals(listOf(5L), checkpoint(url, nextId, manifest, nextGrant).offsets())
            val delivered = suffix(url, nextId, 5, body.copyOfRange(5, body.size), nextGrant)
            assertEquals(201, delivered.statusCode())
            nextPairing.setForeground(false)
            val retry = grant(nextPairing.ask(next))
            assertNotEquals(nextGrant, retry)
            assertEquals(delivered.json(), checkpoint(url, nextId, manifest, retry).json()["receipt"])
            assertEquals(401, checkpoint(url, nextId, manifest, retry).statusCode())
            assertEquals(1, history.rows.value.size)
            assertArrayEquals(body, storage.uploads.single().data.toByteArray())
            assertEquals("Notes/旅", storage.uploads.single().relativePath)
            assertTrue(partialFiles().isEmpty())
        }
    }

    @Test
    fun interruptedNearbyPrivateMediaCannotRegisterACheckpointAndLeavesNoCopy() = runBlocking {
        val storage = MemoryTransferStorage()
        val history = History()
        val nearby = NearbyPairing().apply { setForeground(true) }
        val media = PrivateMediaStore(temporary.root, "local")
        val session = media.beginSession()
        val manifest = ResumeManifest(listOf(file("note.m4a", byteArrayOf(1, 2, 3))))
        try {
            withServer(storage, history, nearby = nearby, privateMedia = session) { url ->
                for ((mode, mime) in listOf(ShareMode.VIEW_ONCE to "image/png", ShareMode.VOICE_NOTE to VOICE_NOTE_MIME)) {
                    val offer = NearbyOffer("Sender", HOST, 8080, 1, 3, mode)
                    val grant = approve(nearby, offer)
                    assertEquals(400, checkpoint(url, newId(), manifest, grant).statusCode())
                    val broken = "--part\r\nContent-Disposition: form-data; name=\"files\"; filename=\"note\"\r\n" +
                        "Content-Type: $mime\r\n\r\nabc"
                    assertEquals(400, post(url, UPLOAD_PATH, "multipart/form-data; boundary=part", broken.encodeToByteArray(), grant).statusCode())
                    val nextGrant = approve(nearby, offer)
                    assertEquals(400, suffix(url, newId(), 0, byteArrayOf(1, 2, 3), nextGrant).statusCode())
                }
                assertTrue(media.inbox.value.isEmpty())
                assertTrue(temporary.root.walkTopDown().none { it.isFile })
                assertTrue(storage.uploads.isEmpty())
                assertTrue(history.rows.value.isEmpty())
            }
        } finally {
            session.close()
        }
    }

    private suspend fun withServer(
        storage: MemoryTransferStorage,
        history: History = History(),
        pairing: PairingGate = PairingGate(policySource = { PinPolicy(null, 0) }),
        partials: PartialTransferStore = PartialTransferStore(temporary.root),
        review: PendingIncomingRepository.Session? = null,
        nearby: NearbyPairing? = null,
        privateMedia: PrivateMediaStore.Session? = null,
        block: suspend (String) -> Unit,
    ) {
        val server = KtorFileServer(HOST, 0, DashboardAssets.load { ByteArray(0) }, LocalFileQueue(), ClipboardRepository(),
            pairing, storage, TransferProgress(), history, incoming = review, autoSaveIncoming = { review == null },
            nearby = nearby, nearbyAllowsRemote = { it == HOST }, privateMedia = privateMedia, partialTransfers = partials)
        try {
            block("http://$HOST:${server.start()}")
        } finally {
            nearby?.close()
            server.stop()
        }
    }

    private fun checkpoint(url: String, id: String, manifest: ResumeManifest, auth: Map<String, String> = emptyMap()) =
        post(url, UPLOAD_CHECKPOINT_PATH, "application/json", manifest.toJson().toString().encodeToByteArray(), auth + (FILE_ID_HEADER to id))

    private fun suffix(url: String, id: String, offset: Long, bytes: ByteArray, auth: Map<String, String> = emptyMap(), interrupted: Boolean = false) =
        post(url, UPLOAD_PATH, "application/octet-stream", bytes, auth + mapOf(FILE_ID_HEADER to id, RESUME_OFFSET_HEADER to offset.toString()), interrupted)

    private fun discard(url: String, id: String, auth: Map<String, String>) =
        post(url, UPLOAD_DISCARD_PATH, "application/octet-stream", byteArrayOf(), auth + (FILE_ID_HEADER to id))

    private fun pair(url: String, pin: String) = post(url, "/api/auth", "application/json", """{"pin":"$pin"}""".encodeToByteArray())
        .json().getValue("token").jsonPrimitive.content

    private fun post(url: String, path: String, type: String, bytes: ByteArray, headers: Map<String, String> = emptyMap(), interrupted: Boolean = false): HttpResponse<String> {
        val body = if (interrupted) HttpRequest.BodyPublishers.ofInputStream { bytes.inputStream() } else HttpRequest.BodyPublishers.ofByteArray(bytes)
        val request = HttpRequest.newBuilder(URI.create(url + path)).timeout(Duration.ofSeconds(5)).header("Content-Type", type).POST(body).apply {
            headers.forEach { (key, value) -> header(key, value) }
        }.build()
        return client.send(request, HttpResponse.BodyHandlers.ofString())
    }

    private suspend fun approve(pairing: NearbyPairing, offer: NearbyOffer) = coroutineScope {
        val pending = async(start = CoroutineStart.UNDISPATCHED) { pairing.ask(offer) }
        pairing.decide(checkNotNull(pairing.request.value).id, accept = true)
        grant(pending.await())
    }

    private fun grant(decision: NearbyDecision) = mapOf(PAIR_TOKEN_HEADER to (decision as NearbyDecision.Approved).pairToken)
    private fun HttpResponse<String>.json(): JsonObject = Json.parseToJsonElement(body()).jsonObject
    private fun HttpResponse<String>.offsets(): List<Long> {
        assertEquals(200, statusCode())
        return json().getValue("offsets").jsonArray.map { it.jsonPrimitive.long }
    }

    private fun partialFiles() = temporary.root.resolve("partial_transfers").walkTopDown().filter { it.isFile }.toList()
    private fun file(name: String, bytes: ByteArray, path: String? = null) =
        ResumeFile(name, "application/octet-stream", bytes.size.toLong(), sha256(bytes), path)

    private class History : TransferDao {
        val rows = MutableStateFlow<List<TransferEntity>>(emptyList())
        override fun observeAll() = rows
        override suspend fun insertAll(entries: List<TransferEntity>) { rows.value += entries }
        override suspend fun clearAll() { rows.value = emptyList() }
    }

    private companion object {
        const val HOST = "127.0.0.1"
        fun newId(): String = UUID.randomUUID().toString()
    }
}
