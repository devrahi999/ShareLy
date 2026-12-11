package com.sharely.share.p2p

import com.sharely.share.data.DuplicateAction
import com.sharely.share.data.IncomingFileSaver
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSaveOptions
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.ShareMode
import com.sharely.share.data.VOICE_NOTE_MIME
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.IncomingSaveResult
import com.sharely.share.data.repository.PartialChannel
import com.sharely.share.data.repository.PartialTransferStore
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.data.repository.ResumeFile
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.repository.finishSha256
import com.sharely.share.data.repository.sha256
import com.sharely.share.p2p.P2pProtocol.Control
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.BINARY_MIME_TYPE
import com.sharely.share.server.ExistingDownload
import com.sharely.share.server.MemoryTransferStorage
import com.sharely.share.server.PendingUpload
import com.sharely.share.server.SavedUpload
import com.sharely.share.server.TransferStorage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class P2pTransferEngineTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun streamsUnknownSizeUriWithFixedChunksAndRecordsOnlyAcknowledgedFiles() = runBlocking {
        val data = ByteArray(P2pProtocol.MAX_BUFFERED_BYTES.toInt() + P2pProtocol.CHUNK_BYTES + 3) { (it * 13).toByte() }
        val file = StagedFile("content://test/source", "明細.bin", null, BINARY_MIME_TYPE)
        val senderStorage = Storage { data }
        val receiverStorage = Storage()
        val sent = History()
        val received = History()
        val sender = P2pTransferEngine(senderStorage, sent, temp.newFolder())
        val receiverCache = temp.newFolder()
        val receiver = P2pTransferEngine(receiverStorage, received, receiverCache)
        val link = Link()
        var lastProgress: P2pTransferProgress? = null
        val receipts = mutableListOf<IncomingReceipt>()

        withTimeout(10_000) {
            val download = async {
                receiver.receive(link.receiver, "Sender", null, emptyList(), { receipts.add(it) }) { lastProgress = it }
            }
            sender.send(link.sender, listOf(file), "Sender", "Receiver") { }
            download.await()
        }

        assertEquals(2, senderStorage.opened)
        assertTrue(link.chunks.dropLast(1).all { it == P2pProtocol.CHUNK_BYTES })
        assertEquals(3, link.chunks.last())
        assertEquals(listOf(Control.WindowAck(0, P2pProtocol.MAX_BUFFERED_BYTES)), link.responses.filterIsInstance<Control.WindowAck>())
        assertArrayEquals(data, receiverStorage.uploads.single().data.toByteArray())
        assertTrue(receiverStorage.uploads.single().published)
        assertTrue(receiverCache.resolve("partial_transfers/online").listFiles().orEmpty().isEmpty())
        assertEquals(100, lastProgress?.percent)
        assertEquals(1, lastProgress?.verifiedFiles)
        assertEquals(data.size.toLong(), sent.rows.value.single().fileSize)
        assertEquals(file.source.reference, sent.rows.value.single().uriString)
        assertEquals("Online P2P · Receiver", sent.rows.value.single().browserDevice)
        assertEquals("Online P2P · Sender", received.rows.value.single().browserDevice)
        assertEquals(TransferEntity.DIRECTION_RECEIVED, received.rows.value.single().direction)
        val receipt = receipts.single()
        assertEquals(IncomingSource.ONLINE, receipt.source)
        assertEquals(received.rows.value.single(), receipt.firstSavedFile)
        assertEquals(data.size.toLong(), receipt.totalBytes)
        assertFalse(receipt.needsReview)
    }

    @Test
    fun keepsSplitAndBaseApksPrivateUntilReviewAndCleansBothInboxesIndependently() = runBlocking {
        val cache = temp.newFolder()
        val base = temp.newFile("base.apk").apply { writeText("base contents") }
        val split = temp.newFile("config.arm64_v8a.apk").apply { writeText("split contents") }
        val files = listOf(
            StagedFile(ApkSource(base, listOf(split), "example.split"), "Split_v1.apks", null, BINARY_MIME_TYPE),
            StagedFile(ApkSource(base, emptyList(), "example.base"), "Base_v1.apk", null, APK_MIME_TYPE, relativePath = "Folder/Apps"),
        )
        val lan = PendingIncomingRepository(cache).beginSession()
        val lanFile = lan.prepareUpload("offline.txt")
        val online = PendingIncomingRepository(cache, "incoming_online_pending")
        val review = online.beginSession()
        val storage = Storage()
        val history = History()
        val engine = P2pTransferEngine(storage, history, cache)
        val link = Link()
        val receipts = mutableListOf<IncomingReceipt>()
        withTimeout(10_000) {
            val download = async { engine.receive(link.receiver, "Sender", review, emptyList(), { receipts.add(it) }) { } }
            engine.send(link.sender, files, "Sender", "Receiver") { }
            download.await()
        }
        val (privateBundle, privateBase) = online.files.value
        val receipt = receipts.single()
        assertTrue(receipt.needsReview)
        assertEquals(2, receipt.fileCount)
        assertEquals(privateBundle.fileSize + privateBase.fileSize, receipt.totalBytes)
        assertTrue(storage.uploads.isEmpty())
        assertEquals(listOf("package:example.split", "package:example.base"), history.rows.value.map(TransferEntity::uriString))
        assertTrue(cache.resolve("p2p_outgoing").listFiles().orEmpty().isEmpty())
        ZipFile(privateBundle.tempFile).use {
            assertEquals(setOf("base.apk", split.name), it.entries().asSequence().map { entry -> entry.name }.toSet())
            assertArrayEquals(base.readBytes(), it.getInputStream(it.getEntry("base.apk")).readBytes())
            assertArrayEquals(split.readBytes(), it.getInputStream(it.getEntry(split.name)).readBytes())
        }
        assertArrayEquals(base.readBytes(), privateBase.tempFile.readBytes())
        assertEquals("Folder/Apps", privateBase.relativePath)
        lan.close()
        assertFalse(lanFile.file.exists())
        assertTrue(privateBundle.tempFile.exists())
        assertEquals(IncomingSaveResult(1, 0), online.save(setOf(privateBundle.id), IncomingFileSaver(storage), history))
        assertEquals(1, online.decline(setOf(privateBase.id)))
        assertEquals(listOf("Split_v1.apks"), history.rows.value.filter { it.direction == TransferEntity.DIRECTION_RECEIVED }.map { it.fileName })
        assertTrue(online.files.value.isEmpty())
        assertFalse(privateBundle.tempFile.exists())
        assertFalse(privateBase.tempFile.exists())
    }

    @Test
    fun verifiedOnlineFolderFilesKeepTheirPathsAndAutoSaveDefersOnlyMatchingDownloads() = runBlocking {
        val cache = temp.newFolder()
        val inbox = PendingIncomingRepository(cache, IncomingSource.ONLINE.pendingCacheDirectoryName)
        val review = inbox.beginSession()
        val folder = "Notes/日本語"
        val first = StagedFile("content://test/one", "summary.txt", 2, "text/plain", relativePath = folder)
        val second = first.copy(id = "other", relativePath = "Notes/Other")
        val third = first.copy(id = "loose", name = "notes.txt", relativePath = null)
        val destination = MemoryTransferStorage(detectDuplicates = true)
        val old = destination.prepareUpload(first.name, first.mimeType, folder).apply {
            openOutputStream().use { it.write(byteArrayOf(1, 2)) }
            publish()
        }
        val saver = IncomingFileSaver(destination)
        val received = History()
        val sender = P2pTransferEngine(Storage { byteArrayOf(3, 4) }, History(), cache)
        val receiver = P2pTransferEngine(destination, received, cache, saver)
        val link = Link()
        val receipts = mutableListOf<IncomingReceipt>()
        val options = IncomingSaveOptions(autoSort = true)
        try {
            withTimeout(10_000) {
                val download = async {
                    receiver.receive(link.receiver, "Sender", review, inbox.files.value, { receipts.add(it) }, autoSave = true, options = options) { }
                }
                sender.send(link.sender, listOf(first, second, third), "Sender", "Receiver") { }
                download.await()
            }
            assertEquals(listOf(folder, "Notes/Other", null), link.senderControls.filterIsInstance<Control.FileStart>().map { it.relativePath })
            assertEquals(listOf("Notes/Other", "Documents"), destination.uploads.drop(1).filter { it.published }.map { it.relativePath })
            assertEquals(2, received.rows.value.size)
            assertEquals(2, receipts.single().fileCount)
            assertEquals(4L, receipts.single().totalBytes)
            val pending = inbox.files.value.single()
            assertEquals(folder, pending.relativePath)
            assertEquals(folder, pending.conflict?.target?.relativePath)
            assertTrue(pending.conflict?.autoSave == true)
            assertArrayEquals(byteArrayOf(3, 4), pending.tempFile.readBytes())
            assertEquals(3, destination.uploads.size) // The known duplicate streamed straight to the private inbox.
            assertEquals(IncomingSaveResult(1, 0), inbox.save(setOf(pending.id), saver, received, action = DuplicateAction.REPLACE))
            assertFalse(old.published)
            assertEquals(folder, destination.uploads.last().relativePath)
            assertEquals(first.name, destination.uploads.last().savedName)
            assertEquals(3, received.rows.value.size)
            assertTrue(inbox.files.value.isEmpty())
        } finally {
            review.close()
        }
    }

    @Test
    fun backToBackOnlineBatchesKeepEveryVerifiedFileWithTheSameName() = runBlocking {
        val cache = temp.newFolder()
        val inbox = PendingIncomingRepository(cache, IncomingSource.ONLINE.pendingCacheDirectoryName)
        val review = inbox.beginSession()
        val data = listOf(ByteArray(P2pProtocol.CHUNK_BYTES + 3) { it.toByte() }, "same name, new content".encodeToByteArray(), byteArrayOf())
        val files = data.mapIndexed { index, bytes ->
            StagedFile("content://test/$index", "report.txt", bytes.size.toLong(), "text/plain")
        }
        val contents = files.map { it.id }.zip(data).toMap()
        val origin = Storage { file -> contents.getValue(file.id) }
        val destination = Storage()
        val received = History()
        val sender = P2pTransferEngine(origin, History(), cache)
        val receiver = P2pTransferEngine(destination, received, cache)
        val receipts = mutableListOf<IncomingReceipt>()
        try {
            for (batch in listOf(files.take(2), files.takeLast(1))) withTimeout(10_000) {
                val link = Link()
                val download = async {
                    receiver.receive(link.receiver, "Sender", review, inbox.files.value, { receipts.add(it) }) { }
                }
                sender.send(link.sender, batch, "Sender", "Receiver") { }
                download.await()
            }

            val queued = inbox.files.value
            assertEquals(List(3) { "report.txt" }, queued.map { it.fileName })
            assertEquals(3, queued.map { it.tempFile }.toSet().size)
            queued.zip(data).forEach { (file, bytes) ->
                assertEquals(cache.resolve(IncomingSource.ONLINE.pendingCacheDirectoryName), file.tempFile.parentFile)
                assertArrayEquals(bytes, file.tempFile.readBytes())
            }
            assertEquals(listOf(2, 1), receipts.map { it.fileCount })
            assertTrue(receipts.all { it.needsReview && it.source == IncomingSource.ONLINE })
            assertTrue(destination.uploads.isEmpty())
            assertTrue(received.rows.value.isEmpty())
        } finally {
            review.close()
        }
    }

    @Test
    fun concurrentPeersVerifyTheSameSplitAppWithoutDeletingEachOthersBundles() = runBlocking {
        val cache = temp.newFolder()
        val base = temp.newFile("multi-base.apk").apply { writeText("base") }
        val split = temp.newFile("multi-config.apk").apply { writeText("split") }
        val files = listOf(StagedFile(ApkSource(base, listOf(split), "example.multi"), "App.apks", null, BINARY_MIME_TYPE))
        val sent = History()
        val engine = P2pTransferEngine(Storage(), sent, cache)
        val first = Link()
        val second = Link()
        val firstStorage = Storage()
        val secondStorage = Storage()
        val firstPrepared = CompletableDeferred<Unit>()
        val resumeFirst = CompletableDeferred<Unit>()
        val slow = object : P2pDataTransport by first.sender {
            override suspend fun send(frame: P2pProtocol.Frame) {
                if (!frame.binary && P2pProtocol.decode(frame) is Control.Manifest) {
                    firstPrepared.complete(Unit)
                    resumeFirst.await()
                }
                first.sender.send(frame)
            }
        }

        withTimeout(10_000) {
            val firstDownload = async { P2pTransferEngine(firstStorage, History(), cache).receive(first.receiver, "Sender", null, emptyList()) {} }
            val firstSend = async { engine.send(slow, files, "Sender", "First") {} }
            firstPrepared.await()
            val secondDownload = async { P2pTransferEngine(secondStorage, History(), cache).receive(second.receiver, "Sender", null, emptyList()) {} }
            engine.send(second.sender, files, "Sender", "Second") {}
            secondDownload.await()
            assertEquals(listOf("Online P2P · Second"), sent.rows.value.map { it.browserDevice })
            resumeFirst.complete(Unit)
            firstSend.await()
            firstDownload.await()
        }

        assertTrue(cache.resolve("p2p_outgoing").listFiles().orEmpty().isEmpty())
        for (storage in listOf(firstStorage, secondStorage)) {
            val saved = storage.uploads.single()
            assertTrue(saved.published)
            val bundle = temp.newFile().apply { writeBytes(saved.data.toByteArray()) }
            ZipFile(bundle).use { zip ->
                assertArrayEquals(base.readBytes(), zip.getInputStream(zip.getEntry("base.apk")).readBytes())
                assertArrayEquals(split.readBytes(), zip.getInputStream(zip.getEntry(split.name)).readBytes())
            }
        }
        assertEquals(listOf("Online P2P · Second", "Online P2P · First"), sent.rows.value.map { it.browserDevice })
    }

    @Test
    fun discardsCorruptDataWithoutPublishingLoggingOrAcknowledging() = runBlocking {
        val cache = temp.newFolder()
        val expected = "abc".encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").apply { update(expected) }.finishSha256()
        val storage = Storage()
        val history = History()
        val engine = P2pTransferEngine(storage, history, cache)
        val inbound = ArrayDeque(listOf(
            P2pProtocol.encode(Control.Manifest("Sender", 1, 3)),
            P2pProtocol.encode(Control.FileStart(0, "test.txt", 3, "text/plain", hash)),
            P2pProtocol.Frame("abd".encodeToByteArray(), binary = true),
            P2pProtocol.encode(Control.FileEnd(0, hash)),
        ))
        val transport = object : P2pDataTransport {
            override suspend fun send(frame: P2pProtocol.Frame) = error("Corrupt file was acknowledged")
            override suspend fun receive(timeoutMillis: Long) = inbound.removeFirst()
        }
        val receipts = mutableListOf<IncomingReceipt>()
        val failure = runCatching { engine.receive(transport, "Sender", null, emptyList(), { receipts.add(it) }) { } }.exceptionOrNull()
        assertEquals(P2pFailure.FILE_NOT_VERIFIED, (failure as? P2pException)?.failure)
        assertTrue(storage.uploads.isEmpty())
        assertTrue(cache.resolve("partial_transfers/online").listFiles().orEmpty().isEmpty())
        assertTrue(history.rows.value.isEmpty())
        assertTrue(receipts.isEmpty())
    }

    @Test
    fun cancellingBeforeVerificationRemovesLegacyStagingWithoutOpeningDownloads() = runBlocking {
        val cache = temp.newFolder()
        val data = "report".encodeToByteArray()
        val storage = Storage()
        val history = History()
        val engine = P2pTransferEngine(storage, history, cache)
        val waitingForVerification = CompletableDeferred<Unit>()
        val inbound = ArrayDeque(listOf(
            P2pProtocol.encode(Control.Manifest("Sender", 1, data.size.toLong())),
            P2pProtocol.encode(Control.FileStart(0, "report.txt", data.size.toLong(), "text/plain", sha256(data))),
            P2pProtocol.Frame(data, binary = true),
        ))
        val transport = object : P2pDataTransport {
            override suspend fun send(frame: P2pProtocol.Frame) = error("An unfinished file was acknowledged")
            override suspend fun receive(timeoutMillis: Long): P2pProtocol.Frame {
                inbound.removeFirstOrNull()?.let { return it }
                waitingForVerification.complete(Unit)
                awaitCancellation()
            }
        }
        withTimeout(10_000) {
            val receive = async { engine.receive(transport, "Sender", null, emptyList()) {} }
            waitingForVerification.await()
            val workspace = cache.resolve("partial_transfers/online")
            assertArrayEquals(data, workspace.listFiles().orEmpty().single().readBytes())
            assertTrue(storage.uploads.isEmpty())
            receive.cancelAndJoin()
            assertTrue(workspace.listFiles().orEmpty().isEmpty())
            assertTrue(history.rows.value.isEmpty())
        }
    }

    @Test
    fun privateModesUseVerifiedChunksButBypassDownloadsHistoryAndManualSave() = runBlocking {
        val cache = temp.newFolder()
        val media = PrivateMediaStore(cache, "online")
        val ordinary = PendingIncomingRepository(cache, IncomingSource.ONLINE.pendingCacheDirectoryName)
        val review = ordinary.beginSession()
        val data = ByteArray(P2pProtocol.CHUNK_BYTES + 17) { it.toByte() }
        val recording = temp.newFile("voice.m4a").apply { writeBytes(data) }
        val ticket = StagedFile("content://test/ticket", "ticket.pdf", data.size.toLong(), "application/pdf")
        val origin = Storage { data }
        val destination = MemoryTransferStorage().apply { receiveUploads = false }
        val sent = History()
        val received = History()
        val receiver = P2pTransferEngine(destination, received, cache)
        val sender = P2pTransferEngine(origin, sent, cache)
        try {
            for (mode in listOf(ShareMode.VIEW_ONCE, ShareMode.VOICE_NOTE)) {
                val session = media.beginSession()
                val link = Link()
                val voice = mode == ShareMode.VOICE_NOTE
                val manifest = Control.Manifest("Sender", 1, data.size.toLong(), mode)
                withTimeout(10_000) {
                    val receive = async {
                        receiver.receive(link.receiver, "Sender", review, emptyList(),
                            onIncoming = { error("Temporary media should not reach the save notification") }, autoSave = true, privateMedia = session) {}
                    }
                    sender.send(link.sender, if (voice) emptyList() else listOf(ticket), "Sender", "Receiver", mode,
                        voiceRecording = recording.takeIf { voice }) {}
                    receive.await()
                }
                assertEquals(manifest, link.senderControls.first())
                assertEquals(manifest, link.responses.first())
                assertEquals(listOf(P2pProtocol.CHUNK_BYTES, 17), link.chunks)
                assertEquals(Control.SessionComplete, link.responses.last())
                val message = media.inbox.value.single()
                assertEquals(mode, message.mode)
                assertEquals(if (voice) VOICE_NOTE_MIME else "application/pdf", message.mimeType)
                assertArrayEquals(data, message.file.readBytes())
                session.close()
                assertFalse(message.file.exists())
            }
            assertTrue(ordinary.files.value.isEmpty())
            assertTrue(destination.uploads.isEmpty())
            assertTrue(sent.rows.value.isEmpty())
            assertTrue(received.rows.value.isEmpty())
        } finally {
            media.endSession()
            review.close()
        }
    }

    @Test
    fun privateSenderNeverSendsFileHeadersOrBytesWithoutModeConfirmation() = runBlocking {
        val link = Link()
        val cache = temp.newFolder()
        val engine = P2pTransferEngine(Storage { byteArrayOf(1) }, History(), cache)
        val ticket = StagedFile("content://test/ticket", "ticket.pdf", 1L, "application/pdf")
        link.receiver.send(P2pProtocol.encode(Control.Manifest("Sender", 1, 1))) // Only the ordinary mode was confirmed.
        val failure = runCatching { engine.send(link.sender, listOf(ticket), "Sender", "Receiver", ShareMode.VIEW_ONCE) {} }.exceptionOrNull()
        assertEquals(P2pFailure.PRIVATE_UNAVAILABLE, (failure as? P2pException)?.failure)
        assertEquals(listOf(Control.Manifest("Sender", 1, 1, ShareMode.VIEW_ONCE)), link.senderControls)
        assertTrue(link.chunks.isEmpty())
    }

    @Test
    fun corruptPrivateBatchDiscardsEvenAnEarlierVerifiedFile() = runBlocking {
        val cache = temp.newFolder()
        val media = PrivateMediaStore(cache, "online")
        val session = media.beginSession()
        val storage = MemoryTransferStorage()
        val history = History()
        val engine = P2pTransferEngine(storage, history, cache)
        val manifest = Control.Manifest("Sender", 2, 6, ShareMode.VIEW_ONCE)
        val contents = "abc".encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(contents).joinToString("") { "%02x".format(it) }
        val inbound = ArrayDeque(listOf(
            P2pProtocol.encode(manifest),
            P2pProtocol.encode(Control.FileStart(0, "first.png", 3, "image/png", hash)),
            P2pProtocol.Frame(contents, binary = true),
            P2pProtocol.encode(Control.FileEnd(0, hash)),
            P2pProtocol.encode(Control.FileStart(1, "second.png", 3, "image/png", hash)),
            P2pProtocol.Frame("abd".encodeToByteArray(), binary = true),
            P2pProtocol.encode(Control.FileEnd(1, hash)),
        ))
        val replies = ArrayList<Control>()
        val transport = object : P2pDataTransport {
            override suspend fun send(frame: P2pProtocol.Frame) { replies += P2pProtocol.decode(frame) }
            override suspend fun receive(timeoutMillis: Long) = inbound.removeFirst()
        }
        val failure = runCatching { engine.receive(transport, "Sender", null, emptyList(), privateMedia = session) {} }.exceptionOrNull()
        assertEquals(P2pFailure.FILE_NOT_VERIFIED, (failure as? P2pException)?.failure)
        assertEquals(listOf(manifest, Control.FileEnd(0, hash)), replies)
        assertTrue(media.inbox.value.isEmpty())
        assertTrue(cache.resolve("view_once/online").listFiles().orEmpty().isEmpty())
        assertTrue(storage.uploads.isEmpty())
        assertTrue(history.rows.value.isEmpty())
    }

    @Test
    fun interruptedBatchStillOffersReviewForJustTheVerifiedFiles() = runBlocking {
        val cache = temp.newFolder()
        val inbox = PendingIncomingRepository(cache, "incoming_online_pending")
        val review = inbox.beginSession()
        val history = History()
        val engine = P2pTransferEngine(Storage(), history, cache)
        val contents = "abc".encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").apply { update(contents) }.finishSha256()
        val inbound = ArrayDeque(listOf(
            P2pProtocol.encode(Control.Manifest("Sender", 2, 6)),
            P2pProtocol.encode(Control.FileStart(0, "first.txt", 3, "text/plain", hash)),
            P2pProtocol.Frame(contents, binary = true),
            P2pProtocol.encode(Control.FileEnd(0, hash)),
        ))
        val transport = object : P2pDataTransport {
            override suspend fun send(frame: P2pProtocol.Frame) {
                assertEquals(Control.FileEnd(0, hash), P2pProtocol.decode(frame))
            }
            override suspend fun receive(timeoutMillis: Long) = inbound.removeFirstOrNull() ?: throw P2pException("Disconnected")
        }
        val receipts = mutableListOf<IncomingReceipt>()
        val failure = runCatching { engine.receive(transport, "Sender", review, emptyList(), { receipts.add(it) }) { } }.exceptionOrNull()
        assertTrue(failure is P2pException)
        val receipt = receipts.single()
        assertEquals(IncomingSource.ONLINE, receipt.source)
        assertEquals("first.txt", receipt.firstFileName)
        assertEquals(1, receipt.fileCount)
        assertEquals(3L, receipt.totalBytes)
        assertTrue(receipt.needsReview)
        assertArrayEquals(contents, inbox.files.value.single().tempFile.readBytes())
        assertTrue(history.rows.value.isEmpty())
    }

    @Test
    fun reconnectResendsOnlyTheSuffixAndDoesNotDuplicateAFileWhenItsAcknowledgementIsLost() = runBlocking {
        val cache = temp.newFolder()
        val chunk = P2pProtocol.CHUNK_BYTES
        val contents = listOf("first".encodeToByteArray(), ByteArray(chunk * 2 + 17) { (it % 251).toByte() })
        val files = contents.mapIndexed { index, data -> StagedFile("content://test/$index", "$index.bin", data.size.toLong(), BINARY_MIME_TYPE) }
        val source = Storage { file -> contents[files.indexOf(file)] }
        val destination = MemoryTransferStorage()
        val sent = History()
        val received = History()
        val sender = P2pTransferEngine(source, sent, cache)
        val receiver = P2pTransferEngine(destination, received, cache)
        val sendState = P2pTransferEngine.SendResume("sender-uid")
        val receiveState = P2pTransferEngine.ReceiveResume("approved-peer")
        val receipts = mutableListOf<IncomingReceipt>()

        suspend fun exchange(outgoing: P2pDataTransport, incoming: P2pDataTransport, interrupted: Boolean) = withTimeout(10_000) {
            val download = async {
                runCatching { receiver.receive(incoming, "Sender", null, emptyList(), { receipts.add(it) }, resume = receiveState) {} }.exceptionOrNull()
            }
            val upload = runCatching { sender.send(outgoing, files, "Sender", "Receiver", resume = sendState) {} }.exceptionOrNull()
            val downloadError = download.await()
            if (interrupted) {
                assertTrue("sender: $upload", upload is OnlineConnectionLost)
                assertTrue("receiver: $downloadError", downloadError is OnlineConnectionLost)
            } else {
                assertEquals(null, upload)
                assertEquals(null, downloadError)
            }
        }

        sendState.use {
            val first = Link()
            var chunks = 0
            val interruptedSender = object : P2pDataTransport by first.sender {
                override suspend fun send(frame: P2pProtocol.Frame) {
                    if (frame.binary && ++chunks == 3) first.disconnect()
                    first.sender.send(frame)
                }
            }
            exchange(interruptedSender, first.receiver, interrupted = true)
            assertEquals(listOf(contents[0].size, chunk), first.chunks)
            assertEquals(1, destination.uploads.size)
            assertEquals(listOf("0.bin"), received.rows.value.map { it.fileName })
            assertEquals(listOf(chunk.toLong()), cache.resolve("partial_transfers/online").listFiles().orEmpty()
                .filter { it.extension == "part" }.map { it.length() })

            val second = Link()
            val lostAcknowledgement = object : P2pDataTransport by second.receiver {
                override suspend fun send(frame: P2pProtocol.Frame) {
                    val control = P2pProtocol.decode(frame)
                    if (control is Control.FileEnd && control.index == 1) second.disconnect()
                    second.receiver.send(frame)
                }
            }
            exchange(second.sender, lostAcknowledgement, interrupted = true)
            assertEquals(listOf(Control.FileResumeOffset(0, contents[0].size.toLong()), Control.FileResumeOffset(1, chunk.toLong())),
                second.responses.filterIsInstance<Control.FileResumeOffset>())
            assertEquals(listOf(chunk, 17), second.chunks)
            assertEquals(listOf("0.bin", "1.bin"), received.rows.value.map { it.fileName })
            assertEquals(listOf("0.bin"), sent.rows.value.map { it.fileName })

            val third = Link()
            exchange(third.sender, third.receiver, interrupted = false)
            assertTrue(third.chunks.isEmpty())
            assertEquals(contents.mapIndexed { index, data -> Control.FileResumeOffset(index, data.size.toLong()) },
                third.responses.filterIsInstance<Control.FileResumeOffset>())
            assertTrue(sendState.ready && sendState.delivered && receiveState.delivered)
            assertEquals(5, source.opened) // Two fingerprints, two initial sends, one suffix stream.
            assertEquals(listOf("0.bin", "1.bin"), sent.rows.value.map { it.fileName })
            assertEquals(listOf("0.bin", "1.bin"), received.rows.value.map { it.fileName })
            assertEquals(listOf("0.bin", "1.bin"), receipts.map { it.firstFileName })
            assertEquals(2, destination.uploads.size)
            destination.uploads.zip(contents).forEach { (upload, data) ->
                assertTrue(upload.published)
                assertArrayEquals(data, upload.data.toByteArray())
            }
            assertTrue(cache.resolve("partial_transfers/online").listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun onlineRehashesTheCachedPrefixAndDiscardsItOnAMismatch() = runBlocking {
        val cache = temp.newFolder()
        val chunk = P2pProtocol.CHUNK_BYTES
        val contents = ByteArray(chunk + 7) { 3 }
        val store = PartialTransferStore(cache)
        val file = ResumeFile("file.bin", BINARY_MIME_TYPE, contents.size.toLong(), sha256(contents))
        val state = P2pTransferEngine.ReceiveResume("approved-peer")
        store.open(PartialChannel.ONLINE, state.scope, 0, file).use { lease -> lease.append().use { it.write(ByteArray(chunk)) } }
        val destination = Storage()
        val history = History()
        val engine = P2pTransferEngine(destination, history, cache, partials = store)
        val inbound = ArrayDeque(listOf(
            P2pProtocol.encode(Control.Manifest("Sender", 1, file.size, resumeSenderId = "sender-uid")),
            P2pProtocol.encode(Control.FileStart(0, file.name, file.size, file.mimeType, file.sha256)),
            P2pProtocol.Frame(contents.copyOfRange(chunk, contents.size), binary = true),
            P2pProtocol.encode(Control.FileEnd(0, file.sha256)),
        ))
        val replies = mutableListOf<Control>()
        val transport = object : P2pDataTransport {
            override suspend fun send(frame: P2pProtocol.Frame) { replies += P2pProtocol.decode(frame) }
            override suspend fun receive(timeoutMillis: Long) = inbound.removeFirst()
        }
        val failure = runCatching { engine.receive(transport, "Sender", null, emptyList(), resume = state) {} }.exceptionOrNull()
        assertEquals(P2pFailure.FILE_NOT_VERIFIED, (failure as? P2pException)?.failure)
        assertEquals(listOf(Control.ResumeReady, Control.FileResumeOffset(0, chunk.toLong())), replies)
        assertTrue(cache.resolve("partial_transfers/online").listFiles().orEmpty().isEmpty())
        assertTrue(destination.uploads.isEmpty())
        assertTrue(history.rows.value.isEmpty())
    }

    @Test
    fun anInterruptedPrivateTransferNeverCreatesAResumeStateOrLeavesCachedBytes() = runBlocking {
        val cache = temp.newFolder()
        val media = PrivateMediaStore(cache, "online")
        val contents = ByteArray(P2pProtocol.CHUNK_BYTES + 7) { 3 }
        val storage = MemoryTransferStorage()
        val history = History()
        val receiver = P2pTransferEngine(storage, history, cache)
        val resume = P2pTransferEngine.ReceiveResume("approved-peer")
        for ((mode, mime) in listOf(ShareMode.VIEW_ONCE to "image/png", ShareMode.VOICE_NOTE to VOICE_NOTE_MIME)) {
            val session = media.beginSession()
            val manifest = Control.Manifest("Sender", 1, contents.size.toLong(), mode)
            val inbound = ArrayDeque(listOf(
                P2pProtocol.encode(manifest),
                P2pProtocol.encode(Control.FileStart(0, "note", contents.size.toLong(), mime, sha256(contents))),
                P2pProtocol.Frame(contents.copyOf(P2pProtocol.CHUNK_BYTES), binary = true),
            ))
            val replies = mutableListOf<Control>()
            val transport = object : P2pDataTransport {
                override suspend fun send(frame: P2pProtocol.Frame) { replies += P2pProtocol.decode(frame) }
                override suspend fun receive(timeoutMillis: Long) = inbound.removeFirstOrNull() ?: throw OnlineConnectionLost("Interrupted")
            }
            try {
                val failure = runCatching { receiver.receive(transport, "Sender", null, emptyList(), privateMedia = session, resume = resume) {} }.exceptionOrNull()
                assertTrue(failure is OnlineConnectionLost)
                assertEquals(listOf(manifest), replies)
                assertEquals(null, resume.senderId)
                assertTrue(media.inbox.value.isEmpty())
                assertTrue(cache.walkTopDown().none { it.isFile })
            } finally {
                session.close()
            }
        }
        assertTrue(storage.uploads.isEmpty())
        assertTrue(history.rows.value.isEmpty())
    }

    @Test
    fun doesNotFinishOrLogAFileThatChangedAfterFingerprinting() = runBlocking {
        var firstRead = true
        val storage = Storage {
            if (firstRead) "abc".encodeToByteArray().also { firstRead = false } else "abd".encodeToByteArray()
        }
        val history = History()
        val engine = P2pTransferEngine(storage, history, temp.newFolder())
        val link = Link()
        val failure = runCatching {
            engine.send(link.sender, listOf(StagedFile("content://test/mutable", "test.txt", 3, "text/plain")), "Sender", "Receiver") { }
        }.exceptionOrNull()
        assertEquals(P2pFailure.FILE_CHANGED, (failure as? P2pException)?.failure)
        assertTrue(history.rows.value.isEmpty())
        assertEquals(2, link.senderControls.size)
        assertTrue(link.senderControls.none { it is Control.FileEnd })
    }

    private class History : TransferDao {
        val rows = MutableStateFlow<List<TransferEntity>>(emptyList())
        override fun observeAll() = rows
        override suspend fun insertAll(entries: List<TransferEntity>) { rows.value += entries }
        override suspend fun clearAll() { rows.value = emptyList() }
    }

    private class Storage(private val payload: (StagedFile) -> ByteArray = { error("Unexpected document open") }) : TransferStorage {
        val uploads = mutableListOf<Upload>()
        var opened = 0
        override fun openDownload(file: StagedFile): ByteArrayInputStream {
            opened++
            return object : ByteArrayInputStream(payload(file)) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    assertTrue(length <= P2pProtocol.CHUNK_BYTES)
                    return super.read(buffer, offset, minOf(length, 7_000))
                }
            }
        }
        override fun canReceiveUploads() = true
        override fun prepareUpload(name: String, mimeType: String, relativePath: String?) = Upload(name).also(uploads::add)

        class Upload(private val name: String) : PendingUpload {
            val data = ByteArrayOutputStream()
            var published = false
            var discarded = false
            override fun openOutputStream() = data
            override fun openInputStream() = ByteArrayInputStream(data.toByteArray())
            override fun publish(replacing: ExistingDownload?) = SavedUpload(name, "content://test/download/$name").also { published = true }
            override fun discard() { discarded = true }
        }
    }

    private class Link {
        private val outgoing = Channel<P2pProtocol.Frame>(64)
        private val incoming = Channel<P2pProtocol.Frame>(2)
        val chunks = mutableListOf<Int>()
        val senderControls = mutableListOf<Control>()
        val responses = mutableListOf<Control>()

        fun disconnect(): Nothing {
            val failure = OnlineConnectionLost("Test connection dropped")
            outgoing.close(failure)
            incoming.close(failure)
            throw failure
        }

        val sender = object : P2pDataTransport {
            override suspend fun send(frame: P2pProtocol.Frame) {
                if (frame.binary) chunks += frame.bytes.size else senderControls += P2pProtocol.decode(frame)
                outgoing.send(frame)
            }
            override suspend fun receive(timeoutMillis: Long) = withTimeout(timeoutMillis) { incoming.receive() }
        }
        val receiver = object : P2pDataTransport {
            override suspend fun send(frame: P2pProtocol.Frame) {
                responses += P2pProtocol.decode(frame)
                incoming.send(frame)
            }
            override suspend fun receive(timeoutMillis: Long) = withTimeout(timeoutMillis) { outgoing.receive() }
        }
    }
}
