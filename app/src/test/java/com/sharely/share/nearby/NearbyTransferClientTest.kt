package com.sharely.share.nearby

import com.sharely.share.data.IncomingFileSaver
import com.sharely.share.data.IncomingSaveOptions
import com.sharely.share.data.NetworkKind
import com.sharely.share.data.ShareMode
import com.sharely.share.data.VOICE_NOTE_MIME
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.IncomingSaveResult
import com.sharely.share.data.repository.PartialTransferStore
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.AUTH_TOKEN_HEADER
import com.sharely.share.server.DashboardAssets
import com.sharely.share.server.FILE_ID_HEADER
import com.sharely.share.server.KtorFileServer
import com.sharely.share.server.LanAddress
import com.sharely.share.server.LocalIdleTracker
import com.sharely.share.server.MemoryTransferStorage
import com.sharely.share.server.PairingGate
import com.sharely.share.server.PinPolicy
import com.sharely.share.server.RESUME_OFFSET_HEADER
import com.sharely.share.server.TRANSFER_BUFFER_SIZE
import com.sharely.share.server.TransferProgress
import com.sharely.share.server.TransferStorage
import com.sharely.share.server.UPLOAD_CHECKPOINT_PATH
import com.sharely.share.server.UPLOAD_PATH
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.io.InputStream
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NearbyTransferClientTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun approvedClientStreamsLocalFilesAndApksWithOrWithoutAutomaticSaving() = runBlocking {
        val queues = FileQueueRepository()
        val documents = MemoryTransferStorage()
        val data = ByteArray(TRANSFER_BUFFER_SIZE * 3 + 11) { (it % 251).toByte() }
        val photo = StagedFile("content://local/photo", "café.jpg", null, "image/jpeg", relativePath = "Album/旅行")
        documents.contents[photo.id] = data
        val base = temporary.newFile("base.apk").apply { writeBytes(byteArrayOf(1, 2)) }
        val split = temporary.newFile("split_config.en.apk").apply { writeBytes(data) }
        val apk = StagedFile(ApkSource(base, emptyList(), "com.example.single"), "App.apk", base.length(), APK_MIME_TYPE)
        val apks = StagedFile(ApkSource(base, listOf(split), "com.example.split"), "App.apks", base.length() + split.length(), "application/zip")
        val other = StagedFile("content://online/draft", "Online.txt", 1, "text/plain")
        queues.localQueue.stage(listOf(photo, apk, apks))
        queues.onlineQueue.stage(listOf(other))

        val approvals = NearbyPairing().apply { setForeground(true) }
        val receiverCache = temporary.newFolder("receiver")
        val inbox = PendingIncomingRepository(receiverCache)
        val review = inbox.beginSession()
        val destination = MemoryTransferStorage()
        val receiverHistory = History()
        val senderHistory = History()
        val cache = temporary.newFolder("sender")
        val autoSave = AtomicBoolean(true)
        val nowMs = AtomicLong()
        val receiverIdle = LocalIdleTracker(nowMs::get)
        val server = KtorFileServer(LOCALHOST, 0, DashboardAssets.load { ByteArray(0) }, queues.localQueue, ClipboardRepository(),
            PairingGate(policySource = { PinPolicy("1234", 1) }), destination, TransferProgress(), receiverHistory,
            incoming = review, autoSaveIncoming = autoSave::get, nearby = approvals, nearbyAllowsRemote = { it == LOCALHOST },
            incomingSaveOptions = { IncomingSaveOptions(autoSort = true) }, partialTransfers = PartialTransferStore(receiverCache),
            idleActivity = receiverIdle)
        try {
            val peer = NearbyPeer(UUID.randomUUID().toString(), "Receiving phone", InetAddress.getByName(LOCALHOST) as Inet4Address, server.start(), true)
            val client = NearbyTransferClient(this, LanAddress(LOCALHOST, NetworkKind.WIFI), 8080, "Sending phone", documents,
                TransferProgress(), senderHistory, cache)
            suspend fun send(accept: Boolean): NearbyPhase = withTimeout(10_000) {
                val outgoing = async { client.sendBatch(peer, queues.localQueue.currentFiles) {} }
                val request = approvals.request.filterNotNull().first()
                assertEquals(3, request.offer.fileCount)
                assertEquals(LOCALHOST, request.offer.senderIp)
                assertEquals("Sending phone", request.offer.senderDeviceName)
                assertTrue(request.offer.resume != null)
                nowMs.addAndGet(20 * 60_000L)
                assertFalse(receiverIdle.stopIfIdle(15))
                approvals.decide(request.id, accept)
                outgoing.await()
            }

            assertEquals(NearbyPhase.DELIVERED, send(accept = true))
            assertTrue(inbox.files.value.isEmpty())
            assertEquals(listOf("café.jpg", "App.apk", "App.apks"), destination.uploads.map { it.name })
            assertEquals(listOf("Album/旅行", "Apps", "Apps"), destination.uploads.map { it.relativePath })
            assertTrue(destination.uploads.all { it.published })
            assertEquals(APK_MIME_TYPE, destination.uploads[1].mimeType)
            assertArrayEquals(data, destination.uploads[0].data.toByteArray())
            assertArrayEquals(base.readBytes(), destination.uploads[1].data.toByteArray())
            ZipInputStream(destination.uploads[2].data.toByteArray().inputStream()).use { bundle ->
                assertEquals("base.apk", bundle.nextEntry.name)
                assertArrayEquals(base.readBytes(), bundle.readBytes())
                assertEquals(split.name, bundle.nextEntry.name)
                assertArrayEquals(data, bundle.readBytes())
            }
            assertEquals(3, senderHistory.entries.value.size)
            assertEquals(3, receiverHistory.entries.value.size)
            assertTrue(receiverHistory.entries.value.all { it.browserDevice == "Nearby · Sending phone" && it.direction == TransferEntity.DIRECTION_RECEIVED })

            autoSave.set(false)
            assertEquals(NearbyPhase.REVIEW, send(accept = true))
            val firstBatch = inbox.files.value
            assertEquals(3, firstBatch.size)
            assertEquals(NearbyPhase.REVIEW, send(accept = true))
            val pendingFiles = inbox.files.value
            assertEquals(firstBatch + pendingFiles.takeLast(3), pendingFiles)
            assertEquals(6, pendingFiles.map { it.tempFile }.toSet().size)
            assertEquals(destination.uploads.map { it.name }.let { it + it }, pendingFiles.map { it.fileName })
            pendingFiles.filter { it.fileName == photo.name }.forEach {
                assertEquals(photo.relativePath, it.relativePath)
                assertArrayEquals(data, it.tempFile.readBytes())
            }
            assertEquals(3, receiverHistory.entries.value.size)
            assertEquals(3, destination.uploads.size)
            val pending = pendingFiles.first()
            assertEquals(IncomingSaveResult(1, 0), inbox.save(setOf(pending.id), IncomingFileSaver(destination), receiverHistory))
            assertEquals("Album/旅行", destination.uploads.last().relativePath)
            assertEquals(pendingFiles.drop(1), inbox.files.value)
            assertEquals(4, receiverHistory.entries.value.size)

            assertEquals(NearbyPhase.DECLINED, send(accept = false))
            assertEquals(9, senderHistory.entries.value.size)
            assertTrue(queues.localQueue.state.value.publishedIds.isEmpty())
            assertEquals(listOf(other), queues.onlineQueue.currentFiles)
            assertTrue(cache.listFiles().orEmpty().isEmpty())
        } finally {
            approvals.close()
            server.stop()
            review.close()
        }
    }

    @Test
    fun outgoingIdleProtectionStartsBeforePreparingFilesAndEndsOnCancellation() = runBlocking {
        val clock = AtomicLong()
        val idle = LocalIdleTracker(clock::get)
        val preparing = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val storage = object : TransferStorage by MemoryTransferStorage() {
            override fun openDownload(file: StagedFile): InputStream {
                preparing.complete(Unit)
                check(release.await(5, TimeUnit.SECONDS))
                throw IOException("Test source closed before contacting the peer")
            }
        }
        val lan = LanAddress("192.168.12.2", NetworkKind.WIFI, prefix = 24)
        val peer = NearbyPeer("receiver", "Receiving phone", InetAddress.getByName("192.168.12.3") as Inet4Address, 8080, false)
        val client = NearbyTransferClient(this, lan, 8080, "Sending phone", storage, TransferProgress(), null,
            temporary.newFolder("outgoing"), idle)
        val file = StagedFile("content://local/photo", "photo.jpg", 3L, "image/jpeg")
        assertTrue(client.start(peer, listOf(file)))
        try {
            withTimeout(5_000) { preparing.await() }
            clock.set(20 * 60_000L)
            assertFalse(idle.stopIfIdle(15))
        } finally {
            client.cancel()
            release.countDown()
        }
        client.awaitStopped()
        assertFalse(idle.stopIfIdle(15))
        clock.addAndGet(15 * 60_000L)
        assertTrue(idle.stopIfIdle(15))
    }

    @Test
    fun clientSendsOnlyTheNegotiatedSuffixAndUsesTheReceiptAfterAReplyIsLost() = runBlocking {
        val data = ByteArray(TRANSFER_BUFFER_SIZE * 2 + 13) { (it % 251).toByte() }
        val prefix = TRANSFER_BUFFER_SIZE + 7
        val uploaded = CopyOnWriteArrayList<Pair<Long, ByteArray>>()
        val grants = CopyOnWriteArrayList<String>()
        val uploadGrants = CopyOnWriteArrayList<String>()
        val uploadIds = CopyOnWriteArrayList<String>()
        val fixture = HttpServer.create(InetSocketAddress(LOCALHOST, 0), 0)
        fixture.createContext(NEARBY_PAIR_PATH) { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val token = UUID.randomUUID().toString().also(grants::add)
            exchange.json("""{"pairToken":"$token","resume":true}""")
        }
        fixture.createContext(UPLOAD_CHECKPOINT_PATH) { exchange ->
            exchange.requestBody.use { it.readBytes() }
            uploadIds.add(exchange.requestHeaders.getFirst(FILE_ID_HEADER))
            exchange.json(when (uploaded.size) {
                0 -> """{"offsets":[0]}"""
                1 -> """{"offsets":[$prefix]}"""
                else -> """{"offsets":[0],"receipt":{"count":1}}"""
            })
        }
        fixture.createContext(UPLOAD_PATH) { exchange ->
            uploadGrants.add(exchange.requestHeaders.getFirst(PAIR_TOKEN_HEADER))
            val offset = exchange.requestHeaders.getFirst(RESUME_OFFSET_HEADER).toLong()
            uploaded.add(offset to exchange.requestBody.use { it.readBytes() })
            if (uploaded.size == 1) exchange.sendResponseHeaders(408, -1L)
            // On the second attempt the receiver already committed, but the sender never gets the response.
            exchange.close()
        }
        fixture.start()
        try {
            val file = StagedFile("content://local/video", "video.mp4", data.size.toLong(), "video/mp4")
            val storage = MemoryTransferStorage().apply { contents[file.id] = data }
            val history = History()
            val peer = NearbyPeer(UUID.randomUUID().toString(), "Receiver", InetAddress.getByName(LOCALHOST) as Inet4Address,
                fixture.address.port, true)
            val client = NearbyTransferClient(this, LanAddress(LOCALHOST, NetworkKind.WIFI), 8080, "Sender", storage,
                TransferProgress(), history, temporary.root)
            val phases = mutableListOf<NearbyPhase>()
            assertEquals(NearbyPhase.DELIVERED, withTimeout(15_000) { client.sendBatch(peer, listOf(file)) { phases.add(it) } })
            assertEquals(2, phases.count { it == NearbyPhase.RECONNECTING })
            assertEquals(3, grants.toSet().size)
            assertEquals(grants.take(2), uploadGrants)
            assertEquals(3, uploadIds.size)
            assertEquals(1, uploadIds.toSet().size)
            assertEquals(listOf(0L, prefix.toLong()), uploaded.map { it.first })
            assertArrayEquals(data, uploaded[0].second)
            assertArrayEquals(data.copyOfRange(prefix, data.size), uploaded[1].second)
            assertEquals("video.mp4", history.entries.value.single().fileName)
        } finally {
            fixture.stop(0)
        }
    }

    @Test
    fun privateBatchesRequireApprovalAndStayOutOfAutoSaveAndThePortal() = runBlocking {
        val cache = temporary.newFolder()
        val queue = FileQueueRepository().localQueue
        val data = ByteArray(131) { it.toByte() }
        val image = StagedFile("content://local/pass", "Pass.png", data.size.toLong(), "image/png")
        val notes = PrivateMediaStore(cache, "local")
        val media = notes.beginSession()
        val ordinaryInbox = PendingIncomingRepository(cache)
        val review = ordinaryInbox.beginSession()
        val approvals = NearbyPairing().apply { setForeground(true) }
        val receiverStorage = MemoryTransferStorage().apply { receiveUploads = false }
        val receiverHistory = History()
        val senderHistory = History()
        val receipts = AtomicInteger()
        queue.stage(listOf(image))
        queue.toggleViewOnce()
        val server = KtorFileServer(LOCALHOST, 0, DashboardAssets.load { ByteArray(0) }, queue, ClipboardRepository(),
            PairingGate(policySource = { PinPolicy("1234", 1) }), receiverStorage, TransferProgress(), receiverHistory,
            incoming = review, nearby = approvals, nearbyAllowsRemote = { it == LOCALHOST }, privateMedia = media,
            onIncoming = { receipts.incrementAndGet() }, partialTransfers = PartialTransferStore(cache))
        try {
            val peer = NearbyPeer(UUID.randomUUID().toString(), "Receiver", InetAddress.getByName(LOCALHOST) as Inet4Address, server.start(), true)
            val senderStorage = MemoryTransferStorage().apply { contents[image.id] = data }
            val client = NearbyTransferClient(this, LanAddress(LOCALHOST, NetworkKind.WIFI), 8080, "Sender", senderStorage,
                TransferProgress(), senderHistory, cache)
            withTimeout(10_000) {
                val pending = async { client.sendBatch(peer, queue.currentFiles, viewOnce = true) {} }
                val offer = approvals.request.filterNotNull().first()
                assertEquals(ShareMode.VIEW_ONCE, offer.offer.mode)
                assertEquals(null, offer.offer.resume)
                assertTrue(notes.inbox.value.isEmpty())
                approvals.decide(offer.id, accept = true)
                assertEquals(NearbyPhase.DELIVERED, pending.await())
            }
            val protected = notes.inbox.value.single()
            assertArrayEquals(data, notes.openOnce(protected.id)?.file?.readBytes())
            notes.closeView(protected.id)
            assertTrue(!protected.file.exists())

            val recording = temporary.newFile("note.m4a").apply { writeBytes(data) }
            withTimeout(10_000) {
                // Like sendBatch above, exercise the transport directly on loopback;
                // the production start methods only accept a discovered private-LAN peer.
                val pending = async { client.sendVoice(peer, recording) {} }
                val offer = approvals.request.filterNotNull().first()
                assertEquals(ShareMode.VOICE_NOTE, offer.offer.mode)
                assertEquals(null, offer.offer.resume)
                assertTrue(notes.inbox.value.isEmpty())
                approvals.decide(offer.id, accept = true)
                assertEquals(NearbyPhase.DELIVERED, pending.await())
            }
            val note = notes.inbox.value.single()
            assertEquals(VOICE_NOTE_MIME, note.mimeType)
            assertArrayEquals(data, note.file.readBytes())
            assertTrue(media.browserVoices().isEmpty())
            assertTrue(queue.state.value.publishedIds.isEmpty())
            assertTrue(receiverStorage.uploads.isEmpty())
            assertTrue(ordinaryInbox.files.value.isEmpty())
            assertTrue(receiverHistory.entries.value.isEmpty())
            assertTrue(senderHistory.entries.value.isEmpty())
            assertTrue(!cache.resolve("partial_transfers").exists())
            assertEquals(0, receipts.get())
            media.close()
            assertTrue(!note.file.exists())
        } finally {
            approvals.close()
            server.stop()
            media.close()
            review.close()
        }
    }

    private fun HttpExchange.json(body: String) {
        val response = body.encodeToByteArray()
        responseHeaders.set("Content-Type", "application/json")
        sendResponseHeaders(200, response.size.toLong())
        responseBody.use { it.write(response) }
    }

    @Test
    fun legacyApprovalWithoutPrivateModeNeverReceivesAnUpload() = runBlocking {
        val uploads = AtomicInteger()
        val legacy = HttpServer.create(InetSocketAddress(LOCALHOST, 0), 0)
        legacy.createContext(NEARBY_PAIR_PATH) { exchange ->
            exchange.requestBody.use { it.readBytes() }
            val response = """{"pairToken":"${UUID.randomUUID()}"}""".encodeToByteArray()
            exchange.responseHeaders.set("Content-Type", "application/json")
            exchange.sendResponseHeaders(200, response.size.toLong())
            exchange.responseBody.use { it.write(response) }
        }
        legacy.createContext("/api/upload") { exchange ->
            uploads.incrementAndGet()
            exchange.sendResponseHeaders(400, -1L)
            exchange.close()
        }
        legacy.start()
        try {
            val peer = NearbyPeer(UUID.randomUUID().toString(), "Older ShareLy", InetAddress.getByName(LOCALHOST) as Inet4Address,
                legacy.address.port, false)
            val client = NearbyTransferClient(this, LanAddress(LOCALHOST, NetworkKind.WIFI), 8080, "Sender", MemoryTransferStorage(),
                TransferProgress(), null, temporary.root)
            val recording = temporary.newFile("note.m4a").apply { writeBytes(byteArrayOf(1, 2)) }
            assertEquals(NearbyPhase.PRIVATE_UNSUPPORTED, withTimeout(6_000) { client.sendVoice(peer, recording) {} })
            assertEquals(0, uploads.get())
        } finally {
            legacy.stop(0)
        }
    }

    @Test
    fun onlyAnApprovedMatchingBatchCanUseAnUploadTokenAndItCannotUnlockThePortal() = runBlocking {
        val approvals = NearbyPairing().apply { setForeground(true) }
        val storage = MemoryTransferStorage()
        val server = KtorFileServer(LOCALHOST, 0, DashboardAssets.load { ByteArray(0) }, FileQueueRepository().localQueue, ClipboardRepository(),
            PairingGate(policySource = { PinPolicy("1234", 1) }), storage, TransferProgress(), nearby = approvals, nearbyAllowsRemote = { it == LOCALHOST })
        try {
            val origin = "http://$LOCALHOST:${server.start()}"
            val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
            fun post(path: String, type: String, body: String, headers: Map<String, String> = emptyMap()): HttpResponse<String> {
                val request = HttpRequest.newBuilder(URI.create(origin + path)).timeout(Duration.ofSeconds(5))
                    .header("Content-Type", type).POST(HttpRequest.BodyPublishers.ofString(body)).apply {
                        headers.forEach { (key, value) -> header(key, value) }
                    }.build()
                return client.send(request, HttpResponse.BodyHandlers.ofString())
            }
            val offer = NearbyOffer("Sending phone", LOCALHOST, 8080, 2, 3)
            assertEquals(403, post(NEARBY_PAIR_PATH, "application/json", offer.toJson().toString(), mapOf("Origin" to origin)).statusCode())
            assertEquals(400, post(NEARBY_PAIR_PATH, "application/json", offer.copy(senderIp = "192.168.1.5").toJson().toString()).statusCode())
            val form = "--test\r\nContent-Disposition: form-data; name=\"files\"; filename=\"one.txt\"\r\n\r\nabc\r\n--test--\r\n"
            fun upload(token: String) = post("/api/upload", "multipart/form-data; boundary=test", form, mapOf(PAIR_TOKEN_HEADER to token)).statusCode()
            assertEquals(401, upload(UUID.randomUUID().toString()))
            assertTrue(storage.uploads.isEmpty())

            val approval = async { approvals.ask(offer) }
            val request = withTimeout(5000L) { approvals.request.filterNotNull().first() }
            approvals.decide(request.id, accept = true)
            val token = (approval.await() as NearbyDecision.Approved).pairToken
            val meta = HttpRequest.newBuilder(URI.create("$origin/api/files")).header(AUTH_TOKEN_HEADER, token).build()
            assertEquals(401, client.send(meta, HttpResponse.BodyHandlers.discarding()).statusCode())
            assertEquals(400, upload(token)) // The approved batch had two files.
            assertTrue(storage.uploads.single().discarded)
            assertEquals(401, upload(token))
        } finally {
            approvals.close()
            server.stop()
        }
    }

    private class History : TransferDao {
        val entries = MutableStateFlow<List<TransferEntity>>(emptyList())
        override fun observeAll() = entries
        override suspend fun insertAll(entries: List<TransferEntity>) { this.entries.update { it + entries } }
        override suspend fun clearAll() { entries.value = emptyList() }
    }

    private companion object { const val LOCALHOST = "127.0.0.1" }
}
