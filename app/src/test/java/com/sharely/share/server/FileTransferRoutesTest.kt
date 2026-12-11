package com.sharely.share.server

import com.sharely.share.data.IncomingFileSaver
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSaveOptions
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.IncomingSaveResult
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.StagedFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipInputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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

class FileTransferRoutesTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun browserPresenceCountsOnlyAuthorizedWorkspacePollsAndClearsOnPinChange() = runBlocking {
        val pin = AtomicReference(PinPolicy("4390", 1))
        val pairing = PairingGate(policySource = pin::get)
        val browsers = BrowserPresence(revisionSource = { pin.get().revision })
        val tab = "cafecafecafecafecafecafe"
        withServer(LocalFileQueue(), MemoryTransferStorage(), pairing, browsers = browsers) { url ->
            assertEquals(200, request(url, "/api/status", tab = tab).statusCode())
            assertEquals(401, request(url, "/api/files", tab = tab).statusCode())
            assertTrue(browsers.recent().isEmpty())

            val auth = request(url, "/api/auth", """{"pin":"4390"}""".encodeToByteArray())
            val token = auth.field("token")
            repeat(2) { assertEquals(200, request(url, "/api/files", token = token, tab = tab).statusCode()) }
            assertEquals(listOf("iPhone Safari"), browsers.recent())

            pin.set(PinPolicy("0246", 2))
            assertEquals(401, request(url, "/api/files", token = token, tab = tab).statusCode())
            assertTrue(browsers.recent().isEmpty())
        }
    }

    @Test
    fun draftFilesStayPrivateUntilConfirmationEvenWhenThePortalIsAlreadyLive() = runBlocking {
        val draft = StagedFile("content://local/draft", "private.txt", 3, "text/plain")
        val next = StagedFile("content://local/next", "next.txt", 3, "text/plain")
        val queue = LocalFileQueue().apply { stage(listOf(draft)) }
        val bytes = "hey".encodeToByteArray()
        val storage = MemoryTransferStorage().apply { contents[draft.id] = bytes; contents[next.id] = bytes }
        withServer(queue, storage) { url ->
            assertEquals("[]", request(url, "/api/files").text())
            assertEquals(404, request(url, "/api/download/${draft.id}").statusCode())
            assertEquals(404, request(url, "/api/download-zip").statusCode())
            assertTrue(storage.opens.isEmpty())
            assertTrue(queue.publish(listOf(draft.id)))
            queue.stage(listOf(next))
            assertTrue(request(url, "/api/files").text().contains(draft.name))
            assertFalse(request(url, "/api/files").text().contains(next.name))
            assertEquals(404, request(url, "/api/download/${next.id}").statusCode())
            assertArchive(request(url, "/api/download-zip").body(), draft.name to bytes)
            assertTrue(queue.publish(listOf(draft.id, next.id)))
            assertArrayEquals(bytes, request(url, "/api/download/${next.id}").body())
            queue.unpublish()
            assertEquals("[]", request(url, "/api/files").text())
            assertEquals(404, request(url, "/api/download/${draft.id}").statusCode())
        }
    }

    @Test
    fun streamsSizedAndUnknownDocumentsAndUnicodeZipWithoutLeakingUris() = runBlocking {
        val storage = MemoryTransferStorage()
        val first = ByteArray(205_113) { (it * 17).toByte() }
        val second = ByteArray(70_229) { (it * 23).toByte() }
        val name = "café 📷 report.pdf"
        val a = StagedFile("content://local/known", name, first.size.toLong(), "application/pdf")
        val b = StagedFile("content://local/unknown", "../$name", null, "application/pdf")
        val empty = StagedFile("content://local/empty", "empty.txt", 0L, "text/plain")
        val missing = StagedFile("content://local/missing", "missing.pdf", 12L, "application/pdf")
        val queue = publishedQueue(a, b, empty, missing)
        storage.contents[a.id] = first
        storage.contents[b.id] = second
        storage.contents[empty.id] = ByteArray(0)

        withServer(queue, storage) { url ->
            assertFalse(request(url, "/api/files").text().contains("content://"))
            val single = request(url, "/api/download/${a.id}")
            assertEquals(200, single.statusCode())
            assertEquals(first.size.toString(), single.header("Content-Length"))
            assertEquals("", single.header("Transfer-Encoding"))
            assertEquals("application/pdf", single.header("Content-Type"))
            assertTrue(single.header("Content-Disposition").startsWith("attachment; filename=\"cafe"))
            assertTrue(single.header("Content-Disposition").endsWith("filename*=UTF-8''caf%C3%A9%20%F0%9F%93%B7%20report.pdf"))
            assertArrayEquals(first, single.body())
            assertEquals(1, storage.opens[a.id]?.get())

            val unknown = request(url, "/api/download/${b.id}")
            assertEquals(200, unknown.statusCode())
            assertEquals(second.size.toString(), unknown.header("Content-Length"))
            assertArrayEquals(second, unknown.body())
            assertEquals(2, storage.opens[b.id]?.get())

            val zero = request(url, "/api/download/${empty.id}")
            assertEquals(200, zero.statusCode())
            assertEquals("0", zero.header("Content-Length"))
            assertEquals(0, zero.body().size)
            assertEquals(410, request(url, "/api/download/${missing.id}").statusCode())
            queue.remove(missing.id)
            assertEquals(404, request(url, "/api/download/${missing.id}").statusCode())

            val archive = request(url, "/api/download-zip")
            assertEquals(200, archive.statusCode())
            assertEquals("application/zip", archive.header("Content-Type"))
            assertTrue(archive.header("Content-Disposition").contains("filename=\"ShareLy_Bundle.zip\""))
            assertEquals("", archive.header("Content-Length"))
            assertEquals("chunked", archive.header("Transfer-Encoding"))
            ZipInputStream(archive.body().inputStream()).use { zip ->
                assertEquals(name, zip.nextEntry.name)
                assertArrayEquals(first, zip.readBytes())
                assertEquals("café 📷 report (2).pdf", zip.nextEntry.name)
                assertArrayEquals(second, zip.readBytes())
                assertEquals("empty.txt", zip.nextEntry.name)
                assertEquals(0, zip.readBytes().size)
                assertEquals(null, zip.nextEntry)
            }
            queue.clear()
            assertEquals(404, request(url, "/api/download-zip").statusCode())
        }
    }

    @Test
    fun streamsStagedAppsAsDirectAttachmentsAndKeepsEachSplitBundleInDownloadAll() = runBlocking {
        val singleBytes = ByteArray(TRANSFER_BUFFER_SIZE * 2 + 31) { (it * 13).toByte() }
        val baseBytes = ByteArray(TRANSFER_BUFFER_SIZE + 19) { (it * 31).toByte() }
        val armBytes = ByteArray(TRANSFER_BUFFER_SIZE + 23) { (it * 29).toByte() }
        val languageBytes = byteArrayOf(7, 0, 42)
        val singleBase = temporary.newFolder("installed-single").resolve("base.apk").apply { writeBytes(singleBytes) }
        val splitDir = temporary.newFolder("installed-split")
        val base = splitDir.resolve("base.apk").apply { writeBytes(baseBytes) }
        val arm = splitDir.resolve("split_config.arm64_v8a.apk").apply { writeBytes(armBytes) }
        val language = splitDir.resolve("split_config.en.apk").apply { writeBytes(languageBytes) }
        val single = StagedFile(
            ApkSource(singleBase, emptyList(), "com.example.single"),
            installedApkFileName("Café", "1.2", false), singleBase.length(), APK_MIME_TYPE,
        )
        val split = StagedFile(
            ApkSource(base, listOf(arm, language), "com.example.split"),
            installedApkFileName("Split & Co", "4.2", true), base.length() + arm.length() + language.length(), BINARY_MIME_TYPE,
        )
        val noteBytes = "A normal document".encodeToByteArray()
        val note = StagedFile("content://local/note", "note.txt", noteBytes.size.toLong(), "text/plain")
        val queue = LocalFileQueue().apply {
            assertTrue(stage(listOf(single, split, note)))
            assertTrue(stage(listOf(single.copy(id = "duplicate"))))
            assertEquals(listOf(single, split, note), state.value.files)
            assertTrue(publish(state.value.files.map(StagedFile::id)))
        }
        val storage = MemoryTransferStorage().apply { contents[note.id] = noteBytes }
        val history = RecordingHistory()
        val pin = AtomicReference(PinPolicy("4390", 1))
        withServer(queue, storage, PairingGate(policySource = pin::get), history = history) { url ->
            assertEquals(401, request(url, "/api/files").statusCode())
            assertEquals(401, request(url, "/api/download/${split.id}").statusCode())
            assertEquals(401, request(url, "/api/download-zip").statusCode())
            val token = request(url, "/api/auth", """{"pin":"4390"}""".encodeToByteArray()).field("token")
            val listing = request(url, "/api/files", token = token).text()
            assertTrue(listing.contains(single.name) && listing.contains(split.name))
            assertFalse(listing.contains("installed-") || listing.contains("com.example.") || listing.contains("content://"))

            val apk = request(url, "/api/download/${single.id}?token=$token")
            assertEquals(200, apk.statusCode())
            assertEquals(APK_MIME_TYPE, apk.header("Content-Type"))
            assertEquals(singleBytes.size.toString(), apk.header("Content-Length"))
            assertEquals("", apk.header("Transfer-Encoding"))
            assertEquals("attachment; filename=\"Cafe_v1.2.apk\"; filename*=UTF-8''Caf%C3%A9_v1.2.apk", apk.header("Content-Disposition"))
            assertArrayEquals(singleBytes, apk.body())
            withTimeout(5000) { history.entries.first { it.size == 1 } }

            val apks = request(url, "/api/download/${split.id}?token=$token")
            assertEquals(200, apks.statusCode())
            assertEquals(BINARY_MIME_TYPE, apks.header("Content-Type"))
            assertEquals("", apks.header("Content-Length"))
            assertEquals("chunked", apks.header("Transfer-Encoding"))
            assertTrue(apks.header("Content-Disposition").startsWith("attachment; filename=\"${split.name}\""))
            val parts = arrayOf("base.apk" to baseBytes, arm.name to armBytes, language.name to languageBytes)
            assertArchive(apks.body(), *parts)
            withTimeout(5000) { history.entries.first { it.size == 2 } }

            val zipResponse = request(url, "/api/download-zip?token=$token")
            assertEquals(200, zipResponse.statusCode())
            ZipInputStream(zipResponse.body().inputStream()).use { zip ->
                assertEquals(single.name, zip.nextEntry.name)
                assertArrayEquals(singleBytes, zip.readBytes())
                assertEquals(split.name, zip.nextEntry.name)
                assertArchive(zip.readBytes(), *parts)
                assertEquals(note.name, zip.nextEntry.name)
                assertArrayEquals(noteBytes, zip.readBytes())
                assertEquals(null, zip.nextEntry)
            }
            val sent = withTimeout(5000) { history.entries.first { it.size == 5 } }
            val sources = listOf(single, split, single, split, note)
            assertEquals(sources.map { it.source.reference }, sent.map { it.uriString })
            assertEquals(sources.map { it.size }, sent.map { it.fileSize })
            assertTrue(sent.all { it.direction == TransferEntity.DIRECTION_SENT })

            assertTrue(arm.delete())
            assertEquals(410, request(url, "/api/download/${split.id}?token=$token").statusCode())
            assertEquals(410, request(url, "/api/download-zip?token=$token").statusCode())
            assertEquals(sent, history.entries.value)
            assertEquals(setOf(note.id), storage.opens.keys)
        }
    }

    @Test
    fun appTransferNamesKeepTheVersionAndExtensionAfterSanitization() {
        assertEquals("_CON_v1_2.apk", installedApkFileName("CON", "1/2", false))
        assertEquals("Café_100%_v2_.apks", installedApkFileName("  Café/100%  ", "2\u202e", true))
        val longName = installedApkFileName("🧩".repeat(100), "1.0", true)
        assertTrue(longName.endsWith("_v1.0.apks"))
        assertTrue(longName.encodeToByteArray().size <= 200)
    }

    @Test
    fun receivesAnApkWithInstallerMimeEvenWhenBrowserSendsOctetStream() = runBlocking {
        val apk = ByteArray(TRANSFER_BUFFER_SIZE + 23) { (it * 23).toByte() }
        val history = RecordingHistory()
        val storage = MemoryTransferStorage()
        withServer(LocalFileQueue(), storage, history = history) { url ->
            val upload = request(url, "/api/upload", multipart("BrowserApp.ApK" to apk), MULTIPART)
            assertEquals(201, upload.statusCode())
            val saved = storage.uploads.single()
            assertTrue(saved.published)
            assertArrayEquals(apk, saved.data.toByteArray())
            assertEquals(APK_MIME_TYPE, saved.mimeType)
            val entry = history.entries.value.single()
            assertEquals(TransferEntity.DIRECTION_RECEIVED, entry.direction)
            assertEquals("BrowserApp.ApK", entry.fileName)
            assertEquals(APK_MIME_TYPE, entry.mimeType)
        }
    }

    @Test
    fun nativeAttachmentsUseTheExistingPairingTokenAndRespectRevocation() = runBlocking {
        val file = StagedFile("content://local/1", "sample.txt", 3, "text/plain")
        val queue = publishedQueue(file)
        val storage = MemoryTransferStorage().apply { contents[file.id] = "hey".encodeToByteArray() }
        val pin = AtomicReference(PinPolicy("4390", 1))
        withServer(queue, storage, PairingGate(policySource = pin::get)) { url ->
            val path = "/api/download/${file.id}"
            assertEquals(401, request(url, path).statusCode())
            val auth = request(url, "/api/auth", """{"pin":"4390"}""".encodeToByteArray(), "application/json")
            assertEquals(200, auth.statusCode())
            val token = auth.field("token")
            val cookies = auth.headers().allValues("Set-Cookie")
            assertEquals(2, cookies.size)
            assertTrue(cookies.all { it.contains("HttpOnly", true) && it.contains("SameSite=Strict", true) })
            val paths = cookies.map { it.substringAfter("Path=").substringBefore(';') }.toSet()
            assertEquals(setOf("/api/download", "/api/download-zip"), paths)
            val cookie = cookies.first().substringBefore(';')
            assertTrue(cookie.endsWith("=$token"))
            assertEquals("hey", request(url, path, cookie = cookie).text())
            assertEquals(200, request(url, "/api/download-zip", cookie = cookie).statusCode())
            assertEquals(200, request(url, path, bearer = token).statusCode())
            assertEquals(200, request(url, path, token = token).statusCode())
            assertEquals("hey", request(url, "$path?token=$token").text())
            assertEquals(200, request(url, "/api/download-zip?token=$token").statusCode())
            assertEquals(401, request(url, "$path?token=invalid").statusCode())
            assertEquals(401, request(url, "$path?token=$token&token=$token").statusCode())
            assertEquals(401, request(url, "$path?token=$token", token = "invalid").statusCode())
            assertEquals(401, request(url, path, cookie = cookie, site = "same-site").statusCode())
            assertEquals(401, request(url, "/api/files", cookie = cookie).statusCode())
            assertEquals(401, request(url, "/api/upload", byteArrayOf(), MULTIPART, cookie = cookie).statusCode())
            assertEquals(401, request(url, "/api/upload?token=$token", byteArrayOf(), MULTIPART).statusCode())
            val form = multipart("authenticated.txt" to "received".encodeToByteArray())
            assertEquals(201, request(url, "/api/upload", form, MULTIPART, token = token).statusCode())
            pin.set(PinPolicy("9999", 2))
            assertEquals(401, request(url, path, cookie = cookie).statusCode())
            assertEquals(401, request(url, path, token = token).statusCode())
            assertEquals(401, request(url, "$path?token=$token").statusCode())
        }
    }

    @Test
    fun recordsSentFilesOnlyAfterStreamingAndKeepsOpenableSourcesForZip() = runBlocking {
        val history = RecordingHistory()
        val data = ByteArray(TRANSFER_BUFFER_SIZE + 32) { 42 }
        val first = StagedFile("content://local/first", "first.txt", data.size.toLong(), "text/plain")
        val second = StagedFile("content://local/second", "second.txt", null, "text/plain")
        val shortened = StagedFile("content://local/short", "short.txt", data.size + 1L, "text/plain")
        val missing = StagedFile("content://local/missing", "missing.txt", 7L, "text/plain")
        val queue = publishedQueue(first, missing, second, shortened)
        val storage = MemoryTransferStorage().apply {
            contents[first.id] = data
            contents[second.id] = data
            contents[shortened.id] = data
        }
        withServer(queue, storage, history = history) { url ->
            assertEquals(410, request(url, "/api/download/${missing.id}").statusCode())
            assertTrue(runCatching { request(url, "/api/download/${shortened.id}") }.exceptionOrNull() is IOException)
            // Abort a ZIP after one source was streamed; none of its entries should be recorded.
            requestFailedZip(url)
            queue.remove(missing.id)
            queue.remove(shortened.id)

            assertArrayEquals(data, request(url, "/api/download/${first.id}", userAgent = WINDOWS_EDGE).body())
            withTimeout(5000) { history.entries.first { it.isNotEmpty() } }
            assertEquals(listOf(first.source.reference), history.entries.value.map { it.uriString })

            assertEquals(200, request(url, "/api/download-zip").statusCode())
            withTimeout(5000) { history.entries.first { it.size >= 3 } }
        }
        val entries = history.entries.value
        assertEquals(listOf(first.source.reference, first.source.reference, second.source.reference), entries.map { it.uriString })
        assertEquals(listOf(first.name, first.name, second.name), entries.map { it.fileName })
        assertTrue(entries.all {
            it.direction == TransferEntity.DIRECTION_SENT && it.mimeType == "text/plain" && it.fileSize == data.size.toLong()
        })
        assertEquals(entries[1].timestamp, entries[2].timestamp)
        assertEquals("Windows Edge", entries.first().browserDevice)
    }

    @Test
    fun manualUploadsStayPrivateUntilSavedAndCleanUpOnDeclineOrInterruptedUpload() = runBlocking {
        val root = temporary.newFolder("review")
        val directory = root.resolve("incoming_pending")
        val repository = PendingIncomingRepository(root)
        val session = repository.beginSession()
        val storage = MemoryTransferStorage().apply { receiveUploads = false }
        val history = RecordingHistory()
        val autoSave = AtomicBoolean(false)
        val receipts = CopyOnWriteArrayList<IncomingReceipt>()
        val browsers = BrowserPresence()
        val pairing = PairingGate(policySource = { PinPolicy("0246", 0) })
        val data = ByteArray(TRANSFER_BUFFER_SIZE * 2 + 7) { (it * 11).toByte() }
        val form = multipart("../../café.apk" to data, "note.txt" to byteArrayOf(0))
        val tab = "a".repeat(24)
        try {
            withServer(
                LocalFileQueue(), storage, pairing, history = history, browsers = browsers, incoming = session,
                autoSave = autoSave::get, onIncoming = { receipts.add(it) },
            ) { url ->
                assertEquals(401, request(url, "/api/upload", form, MULTIPART, tab = tab).statusCode())
                assertTrue(browsers.recent().isEmpty())
                assertFalse(directory.exists())
                val token = request(url, "/api/auth", """{"pin":"0246"}""".encodeToByteArray()).field("token")
                val truncated = form.copyOf(form.size - "--$BOUNDARY--\r\n".length)
                assertEquals(400, request(url, "/api/upload", truncated, MULTIPART, token = token).statusCode())
                assertTrue(directory.listFiles().orEmpty().isEmpty())
                assertTrue(repository.files.value.isEmpty())
                assertTrue(receipts.isEmpty())

                val upload = request(url, "/api/upload", form, MULTIPART, token = token, tab = tab, userAgent = WINDOWS_EDGE)
                assertEquals(201, upload.statusCode())
                assertEquals("true", upload.field("pendingReview"))
                assertEquals("2", upload.field("count"))
                assertEquals(listOf("Windows Edge"), browsers.recent())
                assertEquals("[]", request(url, "/api/files", token = token).text())
                assertTrue(storage.uploads.isEmpty())
                assertTrue(history.entries.value.isEmpty())
                val (apk, note) = repository.files.value
                assertEquals("café.apk", apk.fileName)
                assertEquals(APK_MIME_TYPE, apk.mimeType)
                assertEquals("Windows Edge", apk.senderDevice)
                assertEquals(directory.resolve("${apk.id}_café.apk"), apk.tempFile)
                assertArrayEquals(data, apk.tempFile.readBytes())
                val receipt = receipts.single()
                assertTrue(receipt.needsReview)
                assertEquals(2, receipt.fileCount)
                assertEquals(data.size + 1L, receipt.totalBytes)

                storage.receiveUploads = true
                storage.failPublishing = "café.apk"
                assertEquals(IncomingSaveResult(0, 1), repository.save(setOf(apk.id), IncomingFileSaver(storage), history))
                assertTrue(apk.tempFile.exists()) // An unsuccessful write is still pending, not a completed transfer.
                assertTrue(storage.uploads.single().discarded)
                assertTrue(history.entries.value.isEmpty())
                storage.failPublishing = null
                assertEquals(IncomingSaveResult(1, 0), repository.save(setOf(apk.id), IncomingFileSaver(storage), history))
                assertFalse(apk.tempFile.exists())
                assertArrayEquals(data, storage.uploads.last().data.toByteArray())
                assertEquals("Windows Edge", history.entries.value.single().browserDevice)
                assertEquals(TransferEntity.DIRECTION_RECEIVED, history.entries.value.single().direction)
                assertEquals(listOf(note), repository.files.value)
                assertEquals(1, repository.decline(setOf(note.id)))
                assertTrue(directory.listFiles().orEmpty().isEmpty())
                assertTrue(repository.files.value.isEmpty())
                assertEquals(1, history.entries.value.size)

                autoSave.set(true)
                val direct = request(url, "/api/upload", multipart("saved.bin" to data), MULTIPART, token = token, userAgent = WINDOWS_EDGE)
                assertEquals(201, direct.statusCode())
                assertFalse(direct.text().contains("pendingReview"))
                assertTrue(repository.files.value.isEmpty())
                assertEquals("saved.bin", history.entries.value.last().fileName)
                assertEquals("Windows Edge", history.entries.value.last().browserDevice)
                assertEquals(history.entries.value.last(), receipts.last().firstSavedFile)

                autoSave.set(false)
                assertEquals(201, request(url, "/api/upload", form, MULTIPART, token = token).statusCode())
                assertEquals(2, repository.files.value.size)
            }
        } finally {
            session.close()
        }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        assertTrue(repository.files.value.isEmpty())
    }

    @Test
    fun backToBackBrowserBatchesKeepDuplicateNamesAndAllFileBytes() = runBlocking {
        val cache = temporary.newFolder("repeated-uploads")
        val repository = PendingIncomingRepository(cache)
        val session = repository.beginSession()
        val storage = MemoryTransferStorage()
        val history = RecordingHistory()
        val name = "café-${"long filename ".repeat(12).trimEnd()}.txt"
        val first = ByteArray(TRANSFER_BUFFER_SIZE + 19) { (it * 11).toByte() } +
            "\r\n--${BOUNDARY}suffix\r\n--$BOUNDARY--still part of the file".encodeToByteArray()
        val second = "a different file with the same name".encodeToByteArray()
        val last = ByteArray(TRANSFER_BUFFER_SIZE * 2 + 1) { (it * 37).toByte() }
        try {
            withServer(LocalFileQueue(), storage, history = history, incoming = session, autoSave = { false }) { url ->
                val firstReply = request(url, "/api/upload", multipart(name to first, "empty.bin" to byteArrayOf(), name to second), MULTIPART)
                assertEquals(201, firstReply.statusCode())
                assertEquals("3", firstReply.field("count"))
                assertEquals("true", firstReply.field("pendingReview"))
                val nextForm = multipart(name to last).let { it.copyOf(it.size - 2) } // Omit the optional final CRLF.
                val nextReply = request(url, "/api/upload", nextForm, MULTIPART)
                assertEquals(201, nextReply.statusCode())
                assertEquals("1", nextReply.field("count"))
                assertEquals("true", nextReply.field("pendingReview"))

                val files = repository.files.value
                val expected = listOf(first, byteArrayOf(), second, last)
                assertEquals(listOf(name, "empty.bin", name, name), files.map { it.fileName })
                assertEquals(expected.map { it.size.toLong() }, files.map { it.fileSize })
                assertEquals(files.size, files.map { it.id }.toSet().size)
                assertEquals(files.size, files.map { it.tempFile }.toSet().size)
                files.zip(expected).forEach { (file, bytes) ->
                    assertEquals(cache.resolve("incoming_pending"), file.tempFile.parentFile)
                    assertArrayEquals(bytes, file.tempFile.readBytes())
                }
                assertTrue(storage.uploads.isEmpty())
                assertTrue(history.entries.value.isEmpty())
            }
        } finally {
            session.close()
        }
    }

    @Test
    fun autoSavePublishesAllDuplicateNamesFromSuccessiveBrowserBatches() = runBlocking {
        val history = RecordingHistory()
        val receipts = CopyOnWriteArrayList<IncomingReceipt>()
        val publishedCount = AtomicInteger()
        val storage = MemoryTransferStorage { name ->
            val index = publishedCount.getAndIncrement()
            if (index == 0) name else numberedFileName(name, index)
        }
        val name = "report.txt"
        val contents = listOf("first", "second", "third").map { it.encodeToByteArray() }
        withServer(LocalFileQueue(), storage, history = history, onIncoming = { receipts.add(it) }) { url ->
            for (batch in listOf(contents.take(2), contents.takeLast(1))) {
                val form = multipart(*batch.map { name to it }.toTypedArray())
                val reply = request(url, "/api/upload", form, MULTIPART, userAgent = WINDOWS_EDGE)
                assertEquals(201, reply.statusCode())
                assertEquals(batch.size.toString(), reply.field("count"))
                assertFalse(reply.text().contains("pendingReview"))
            }

            assertEquals(List(3) { name }, storage.uploads.map { it.name })
            storage.uploads.zip(contents).forEach { (upload, bytes) ->
                assertTrue(upload.published && !upload.discarded)
                assertArrayEquals(bytes, upload.data.toByteArray())
            }
            val completed = history.entries.value
            assertEquals(listOf(name, numberedFileName(name, 1), numberedFileName(name, 2)), completed.map { it.fileName })
            assertEquals(contents.map { it.size.toLong() }, completed.map { it.fileSize })
            assertEquals(3, completed.map { it.uriString }.toSet().size)
            assertEquals(listOf(2, 1), receipts.map { it.fileCount })
            assertEquals(listOf(completed.first(), completed.last()), receipts.map { it.firstSavedFile })
            assertTrue(receipts.all { !it.needsReview && it.senderDevice == "Windows Edge" })
        }
    }

    @Test
    fun portalListsFolderPathsAndTheStreamedZipKeepsTheTree() = runBlocking {
        val first = StagedFile("content://local/one", "Album", 1, BINARY_MIME_TYPE)
        val second = StagedFile("content://local/two", "notes.txt", 1, "text/plain", relativePath = "Album/物理")
        val third = second.copy(id = "third", relativePath = "../Album/物理/..")
        val fourth = second.copy(id = "fourth", relativePath = "Album/Other")
        val files = listOf(first, second, third, fourth)
        val storage = MemoryTransferStorage().apply {
            files.forEachIndexed { index, file -> contents[file.id] = byteArrayOf(index.toByte()) }
        }
        withServer(publishedQueue(*files.toTypedArray()), storage) { url ->
            val metadata = Json.parseToJsonElement(request(url, "/api/files").text()).jsonArray.map { it.jsonObject }
            assertEquals(listOf(null, "Album/物理", "Album/物理", "Album/Other"), metadata.map { it["relativePath"]?.jsonPrimitive?.content })
            assertFalse(metadata.any { "uri" in it || "source" in it })
            assertArchive(
                request(url, ZIP_PATH).body(), "Album (2)" to byteArrayOf(0), "Album/物理/notes.txt" to byteArrayOf(1),
                "Album/物理/notes (2).txt" to byteArrayOf(2), "Album/Other/notes.txt" to byteArrayOf(3),
            )
            assertArrayEquals(byteArrayOf(2), request(url, "$DOWNLOAD_PATH/${third.id}").body())
        }
    }

    @Test
    fun browserAutoSaveSortsAndReportsOnlyExactDuplicatesForReview() = runBlocking {
        val storage = MemoryTransferStorage(detectDuplicates = true)
        val history = RecordingHistory()
        val receipts = CopyOnWriteArrayList<IncomingReceipt>()
        val inbox = PendingIncomingRepository(temporary.newFolder())
        val review = inbox.beginSession()
        val shield = AtomicBoolean(true)
        try {
            withServer(LocalFileQueue(), storage, history = history, incoming = review, onIncoming = receipts::add,
                incomingSaveOptions = { IncomingSaveOptions(autoSort = true, duplicateShield = shield.get()) },
            ) { url ->
                fun send(vararg files: Pair<String, ByteArray>) = request(url, "/api/upload", multipart(*files), MULTIPART)
                assertEquals(201, send("café.jpg" to byteArrayOf(1, 2), "archives.tar" to byteArrayOf()).statusCode())
                assertEquals(listOf("Photos", "Archives"), storage.uploads.map { it.relativePath })

                val reply = send("café.jpg" to byteArrayOf(3, 4), "café.jpg" to byteArrayOf(5), "note.txt" to byteArrayOf(6, 7, 8))
                assertEquals(201, reply.statusCode())
                assertEquals("3", reply.field("count"))
                assertEquals("1", reply.field("pendingCount"))
                assertEquals("true", reply.field("pendingReview"))
                val pending = inbox.files.value.single()
                assertEquals("Photos", pending.conflict?.target?.relativePath)
                assertTrue(pending.conflict?.autoSave == true)
                assertArrayEquals(byteArrayOf(3, 4), pending.tempFile.readBytes())
                assertTrue(storage.uploads[2].discarded)
                assertEquals(listOf("café.jpg", "archives.tar", "café (1).jpg", "note.txt"), history.entries.value.map { it.fileName })
                assertEquals(2, receipts.last().fileCount)
                assertEquals(4L, receipts.last().totalBytes)

                storage.failPublishing = "fail.txt"
                val failed = send("café.jpg" to byteArrayOf(9, 10), "new.txt" to byteArrayOf(11), "fail.txt" to byteArrayOf())
                assertEquals(507, failed.statusCode())
                assertEquals(listOf(pending), inbox.files.value)
                assertEquals(listOf(pending.tempFile), pending.tempFile.parentFile?.listFiles().orEmpty().toList())
                assertTrue(storage.uploads.takeLast(3).all { it.discarded && !it.published })
                assertEquals(4, history.entries.value.size)

                shield.set(false)
                val allowed = send("café.jpg" to byteArrayOf(12, 13))
                assertEquals(201, allowed.statusCode())
                assertFalse(allowed.text().contains("pendingReview"))
                assertEquals("café (2).jpg", history.entries.value.last().fileName)
                assertEquals(listOf(pending), inbox.files.value)
            }
        } finally {
            review.close()
        }
    }

    @Test
    fun multipartWritesFilesAndRollsBackAnIncompleteOrFailedBatch() = runBlocking {
        val history = RecordingHistory()
        val storage = MemoryTransferStorage { if (it == "empty.zip") "empty (1).zip" else it }
        withServer(LocalFileQueue(), storage, history = history) { url ->
            val contents = "Line\r\n--${BOUNDARY.dropLast(1)}X is data\r\n".encodeToByteArray() +
                ByteArray(225_531) { (it * 37).toByte() }
            val form = multipart("../../café 📄.txt" to contents, "empty.zip" to byteArrayOf())
            storage.receiveUploads = false
            assertEquals(403, request(url, "/api/upload", form, MULTIPART).statusCode())
            storage.receiveUploads = true

            val reply = request(url, "/api/upload", form, MULTIPART)
            assertEquals(201, reply.statusCode())
            assertEquals("2", reply.field("count"))
            val saved = storage.uploads.toList()
            assertEquals(listOf("café 📄.txt", "empty.zip"), saved.map { it.name })
            assertTrue(saved.all { it.published && !it.discarded })
            assertEquals("application/octet-stream", saved.first().mimeType)
            assertArrayEquals(contents, saved.first().data.toByteArray())
            assertEquals(0, saved.last().data.size())
            val completed = history.entries.value
            assertEquals(listOf("café 📄.txt", "empty (1).zip"), completed.map { it.fileName })
            assertEquals(listOf(contents.size.toLong(), 0L), completed.map { it.fileSize })
            assertEquals(listOf("memory://uploads/café 📄.txt", "memory://uploads/empty (1).zip"), completed.map { it.uriString })
            assertTrue(completed.all { it.direction == TransferEntity.DIRECTION_RECEIVED })

            val truncated = form.copyOf(form.size - "--$BOUNDARY--\r\n".length)
            assertEquals(400, request(url, "/api/upload", truncated, MULTIPART).statusCode())
            assertEquals(2, storage.uploads.drop(2).size)
            assertTrue(storage.uploads.drop(2).all { it.discarded && !it.published })

            storage.failPublishing = "empty.zip"
            assertEquals(507, request(url, "/api/upload", form, MULTIPART).statusCode())
            val failed = storage.uploads.drop(4)
            assertEquals(2, failed.size)
            assertTrue(failed.all { it.discarded && !it.published })
            assertTrue(saved.all { it.published })
            assertEquals(completed, history.entries.value)

            storage.failPublishing = null
            assertEquals(201, request(url, "/api/upload", multipart("retry.txt" to byteArrayOf(42)), MULTIPART).statusCode())
            assertEquals("retry.txt", history.entries.value.last().fileName)
        }
    }

    @Test
    fun transferProgressIsVisibleWhileAnAttachmentStreams() = runBlocking {
        val data = ByteArray(TRANSFER_BUFFER_SIZE * 3) { it.toByte() }
        val writing = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val storage = object : TransferStorage by MemoryTransferStorage() {
            override fun openDownload(file: StagedFile): InputStream = object : ByteArrayInputStream(data) {
                override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                    if (pos == TRANSFER_BUFFER_SIZE) {
                        writing.countDown()
                        check(resume.await(5, TimeUnit.SECONDS))
                    }
                    return super.read(buffer, offset, length)
                }
            }
        }
        val file = StagedFile("content://local/slow", "slow.bin", data.size.toLong(), "application/octet-stream")
        val queue = publishedQueue(file)
        val transfers = TransferProgress()
        withServer(queue, storage, transfers = transfers) { url ->
            val streaming = client.sendAsync(makeRequest(url, "/api/download/${file.id}").build(), HttpResponse.BodyHandlers.ofByteArray())
            try {
                assertTrue(writing.await(5, TimeUnit.SECONDS))
                assertEquals(TransferDirection.DOWNLOAD, transfers.active.value.single().direction)
                assertEquals(TRANSFER_BUFFER_SIZE.toLong(), transfers.active.value.single().bytesTransferred)
                assertEquals("1", request(url, "/api/files").header(DOWNLOAD_COUNT_HEADER))
            } finally {
                resume.countDown()
            }
            assertArrayEquals(data, streaming.get(5, TimeUnit.SECONDS).body())
            withTimeout(5000) { transfers.active.first(List<*>::isEmpty) }
            assertEquals("0", request(url, "/api/files").header(DOWNLOAD_COUNT_HEADER))
        }
    }

    @Test
    fun uploadWritesBeforeTheRequestEndsAndDiscardsOnDisconnect() = runBlocking {
        val firstWrite = CompletableDeferred<Unit>()
        val discarded = AtomicBoolean()
        val published = AtomicBoolean()
        val history = RecordingHistory()
        val storage = object : TransferStorage by MemoryTransferStorage() {
            override fun prepareUpload(name: String, mimeType: String, relativePath: String?) = object : PendingUpload {
                override fun openOutputStream() = object : OutputStream() {
                    override fun write(value: Int) = error("Expected a byte chunk")
                    override fun write(bytes: ByteArray, offset: Int, length: Int) {
                        if (length > 0) firstWrite.complete(Unit)
                    }
                }

                override fun openInputStream() = error("Unexpected read")
                override fun publish(replacing: ExistingDownload?): SavedUpload {
                    published.set(true)
                    return SavedUpload(name, "memory://uploads/$name")
                }

                override fun discard() { discarded.set(true) }
            }
        }
        val transfers = TransferProgress()
        withServer(LocalFileQueue(), storage, transfers = transfers, history = history) { url ->
            val address = URI.create(url)
            val body = multipart("partial.bin" to ByteArray(TRANSFER_BUFFER_SIZE * 4) { 42 })
            val head = "POST /api/upload HTTP/1.1\r\nHost: ${address.authority}\r\n" +
                "Content-Type: $MULTIPART\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
            Socket(address.host, address.port).use { socket ->
                val output = socket.getOutputStream()
                output.write(head.encodeToByteArray())
                output.write(body, 0, body.size / 2)
                output.flush()
                withTimeout(5000) { firstWrite.await() }
                assertEquals(TransferDirection.UPLOAD, transfers.active.value.single().direction)
                assertFalse(published.get())
                val busy = request(url, "/api/upload", multipart("second.bin" to byteArrayOf(1)), MULTIPART)
                assertEquals(503, busy.statusCode())
                assertEquals("2", busy.header("Retry-After"))
            }
            withTimeout(5000) { transfers.active.first { it.isEmpty() } }
            assertTrue(discarded.get())
            assertFalse(published.get())
            assertTrue(history.entries.value.isEmpty())
        }
    }

    private fun assertArchive(bytes: ByteArray, vararg entries: Pair<String, ByteArray>) {
        // A streaming reader would otherwise accept entries even without a finalized central directory.
        assertArrayEquals(byteArrayOf(0x50, 0x4b, 0x05, 0x06), bytes.copyOfRange(bytes.size - 22, bytes.size - 18))
        ZipInputStream(bytes.inputStream()).use { zip ->
            for ((name, content) in entries) {
                assertEquals(name, zip.nextEntry.name)
                assertArrayEquals(content, zip.readBytes())
            }
            assertEquals(null, zip.nextEntry)
        }
    }

    private fun requestFailedZip(url: String) {
        val failure = runCatching { request(url, "/api/download-zip") }
        // Depending on when the connection closes, the client may see an I/O error or a partial ZIP.
        if (failure.isFailure) {
            assertTrue(failure.exceptionOrNull() is IOException)
        } else {
            val archive = failure.getOrThrow().body()
            val directoryEnd = byteArrayOf(0x50, 0x4b, 0x05, 0x06)
            assertFalse((0..archive.size - directoryEnd.size).any { offset ->
                directoryEnd.indices.all { archive[offset + it] == directoryEnd[it] }
            })
        }
    }

    private suspend fun withServer(
        queue: LocalFileQueue,
        storage: TransferStorage,
        pairing: PairingGate = PairingGate(policySource = { PinPolicy(null, 0) }),
        transfers: TransferProgress = TransferProgress(),
        history: TransferDao? = null,
        browsers: BrowserPresence = BrowserPresence(),
        incoming: PendingIncomingRepository.Session? = null,
        autoSave: () -> Boolean = { true },
        onIncoming: (IncomingReceipt) -> Unit = {},
        incomingSaveOptions: () -> IncomingSaveOptions = { IncomingSaveOptions() },
        block: suspend (String) -> Unit,
    ) {
        val assetsDir = listOf(File("src/main/assets/web"), File("app/src/main/assets/web")).first(File::isDirectory)
        val assets = DashboardAssets.load { assetsDir.resolve(it).readBytes() }
        val server = KtorFileServer(
            "127.0.0.1", 0, assets, queue, ClipboardRepository(), pairing, storage, transfers, history, browsers,
            incoming = incoming, autoSaveIncoming = autoSave, onIncoming = onIncoming,
            incomingSaveOptions = incomingSaveOptions,
        )
        try {
            block("http://127.0.0.1:${server.start()}")
        } finally {
            server.stop()
        }
    }

    private fun request(
        url: String,
        path: String,
        body: ByteArray? = null,
        type: String = "application/json",
        token: String? = null,
        cookie: String? = null,
        site: String? = null,
        bearer: String? = null,
        tab: String? = null,
        userAgent: String? = if (tab != null) "Mozilla/5.0 (iPhone) Version/18.0 Mobile/15E148 Safari/605.1.15" else null,
    ): HttpResponse<ByteArray> = client.send(makeRequest(url, path).apply {
        if (body != null) {
            header("Content-Type", type)
            header("Origin", url)
            POST(HttpRequest.BodyPublishers.ofByteArray(body))
        }
        if (token != null) header(AUTH_TOKEN_HEADER, token)
        if (bearer != null) header("Authorization", "Bearer $bearer")
        if (cookie != null) header("Cookie", cookie)
        if (site != null) header("Sec-Fetch-Site", site)
        if (tab != null) header(BrowserPresence.TAB_HEADER, tab)
        if (userAgent != null) header("User-Agent", userAgent)
    }.build(), HttpResponse.BodyHandlers.ofByteArray())

    private fun makeRequest(url: String, path: String) = HttpRequest.newBuilder(URI.create("$url$path")).timeout(Duration.ofSeconds(8))

    private fun publishedQueue(vararg files: StagedFile) = LocalFileQueue().apply {
        assertTrue(stage(files.toList()))
        assertTrue(publish(files.map(StagedFile::id)))
    }

    private fun HttpResponse<ByteArray>.header(name: String) = headers().firstValue(name).orElse("")
    private fun HttpResponse<ByteArray>.text() = body().decodeToString()
    private fun HttpResponse<ByteArray>.field(name: String) = Json.parseToJsonElement(text()).jsonObject.getValue(name).jsonPrimitive.content

    private fun multipart(vararg parts: Pair<String, ByteArray>) = ByteArrayOutputStream().apply {
        for ((name, data) in parts) {
            write("--$BOUNDARY\r\nContent-Disposition: form-data; name=\"files\"; filename=\"$name\"\r\n".encodeToByteArray())
            write("Content-Type: application/octet-stream\r\n\r\n".encodeToByteArray())
            write(data)
            write("\r\n".encodeToByteArray())
        }
        write("--$BOUNDARY--\r\n".encodeToByteArray())
    }.toByteArray()

    private class RecordingHistory : TransferDao {
        val entries = MutableStateFlow<List<TransferEntity>>(emptyList())

        override fun observeAll() = entries

        override suspend fun insertAll(entries: List<TransferEntity>) {
            this.entries.update { it + entries }
        }

        override suspend fun clearAll() { entries.value = emptyList() }
    }

    private companion object {
        const val BOUNDARY = "sharely-test-boundary"
        const val MULTIPART = "multipart/form-data; boundary=$BOUNDARY"
        const val WINDOWS_EDGE = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/145.0 Safari/537.36 Edg/145.0"
        val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()
    }
}
