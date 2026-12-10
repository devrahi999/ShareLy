package com.sharely.share.p2p

import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.IncomingSaveResult
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.p2p.P2pProtocol.Control
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.BINARY_MIME_TYPE
import com.sharely.share.server.PendingUpload
import com.sharely.share.server.SavedUpload
import com.sharely.share.server.TransferStorage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.zip.ZipFile
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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
        val receiver = P2pTransferEngine(receiverStorage, received, temp.newFolder())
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
            StagedFile(ApkSource(base, emptyList(), "example.base"), "Base_v1.apk", null, APK_MIME_TYPE),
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
        lan.close()
        assertFalse(lanFile.file.exists())
        assertTrue(privateBundle.tempFile.exists())
        assertEquals(IncomingSaveResult(1, 0), online.save(setOf(privateBundle.id), storage, history))
        assertEquals(1, online.decline(setOf(privateBase.id)))
        assertEquals(listOf("Split_v1.apks"), history.rows.value.filter { it.direction == TransferEntity.DIRECTION_RECEIVED }.map { it.fileName })
        assertTrue(online.files.value.isEmpty())
        assertFalse(privateBundle.tempFile.exists())
        assertFalse(privateBase.tempFile.exists())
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
        val expected = "abc".encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").apply { update(expected) }.finishSha256()
        val storage = Storage()
        val history = History()
        val engine = P2pTransferEngine(storage, history, temp.newFolder())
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
        assertTrue(storage.uploads.single().discarded)
        assertFalse(storage.uploads.single().published)
        assertTrue(history.rows.value.isEmpty())
        assertTrue(receipts.isEmpty())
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

    private class Storage(private val payload: () -> ByteArray = { error("Unexpected document open") }) : TransferStorage {
        val uploads = mutableListOf<Upload>()
        var opened = 0
        override fun openDownload(file: StagedFile): ByteArrayInputStream {
            opened++
            return object : ByteArrayInputStream(payload()) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    assertTrue(length <= P2pProtocol.CHUNK_BYTES)
                    return super.read(buffer, offset, minOf(length, 7_000))
                }
            }
        }
        override fun canReceiveUploads() = true
        override fun prepareUpload(name: String, mimeType: String) = Upload(name).also(uploads::add)

        class Upload(private val name: String) : PendingUpload {
            val data = ByteArrayOutputStream()
            var published = false
            var discarded = false
            override fun openOutputStream() = data
            override fun publish() = SavedUpload(name, "content://test/download/$name").also { published = true }
            override fun discard() { discarded = true }
        }
    }

    private class Link {
        private val outgoing = Channel<P2pProtocol.Frame>(64)
        private val incoming = Channel<P2pProtocol.Frame>(2)
        val chunks = mutableListOf<Int>()
        val senderControls = mutableListOf<Control>()
        val responses = mutableListOf<Control>()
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
