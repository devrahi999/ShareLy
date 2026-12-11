package com.sharely.share.data.repository

import com.sharely.share.data.IncomingFileSaver
import com.sharely.share.server.ExistingDownload
import com.sharely.share.server.PendingUpload
import com.sharely.share.server.SavedUpload
import com.sharely.share.server.TransferStorage
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PendingIncomingRepositoryTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun startupPurgesOrphansAndStopPreventsLateWritesFromRecreatingThem() {
        val cache = temporary.newFolder("cache")
        val directory = cache.resolve("incoming_pending").apply { mkdir() }
        val orphan = directory.resolve("old-upload").apply { writeText("previous process") }
        val repository = PendingIncomingRepository(cache)
        repository.purgeOrphans()
        assertFalse(orphan.exists())

        val session = repository.beginSession()
        val active = session.prepareUpload("../../safe.txt")
        val beforeOpen = session.prepareUpload("new.txt")
        active.openOutputStream().use { stream ->
            stream.write(42)
            val pending = PendingIncomingFile(active.id, "safe.txt", 1L, "text/plain", "Mac Safari", active.file, 1L)
            session.enqueue(listOf(pending))
            repository.purgeOrphans() // Must not discard a live session if the UI restarts.
            assertEquals(listOf(pending), repository.files.value)
            assertTrue(active.file.exists())
            session.close()
            assertTrue(repository.files.value.isEmpty())
            assertFalse(active.file.exists())
            stream.write(43) // An already-open descriptor stays unlinked.
            assertThrows(IOException::class.java) { beforeOpen.openOutputStream() }
            assertThrows(IOException::class.java) { session.enqueue(listOf(pending)) }
        }
        assertTrue(directory.listFiles().orEmpty().isEmpty())
        val nextSession = repository.beginSession()
        val next = nextSession.prepareUpload("later.txt")
        session.close()
        assertTrue(next.file.exists())
        nextSession.close()
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun concurrentBatchesAppendEveryDuplicateNameInBatchOrder() = runBlocking {
        val cache = temporary.newFolder("concurrent-uploads")
        val repository = PendingIncomingRepository(cache)
        val session = repository.beginSession()
        try {
            val start = CompletableDeferred<Unit>()
            val writes = List(12) { batch ->
                async(Dispatchers.IO) {
                    val files = List(3) { index ->
                        val cached = session.prepareUpload("report.pdf")
                        val bytes = byteArrayOf(batch.toByte(), index.toByte())
                        cached.openOutputStream().use { it.write(bytes) }
                        PendingIncomingFile(cached.id, "report.pdf", 2L, "application/pdf", "Sender $batch", cached.file, 1L) to bytes
                    }
                    start.await()
                    session.enqueue(files.map { it.first })
                    files
                }
            }
            start.complete(Unit)
            val batches = writes.awaitAll()
            val queued = repository.files.value
            assertEquals(36, queued.size)
            assertEquals(36, queued.map { it.id }.toSet().size)
            assertEquals(36, queued.map { it.tempFile }.toSet().size)
            assertEquals(batches.map { batch -> batch.map { it.first } }.toSet(), queued.chunked(3).toSet())
            for ((file, bytes) in batches.flatten()) {
                assertArrayEquals(bytes, file.tempFile.readBytes())
            }
        } finally {
            session.close()
        }
        assertTrue(repository.files.value.isEmpty())
        assertTrue(cache.resolve("incoming_pending").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun stoppingDuringManualSaveDiscardsTheUnpublishedDownload() = runBlocking {
        val repository = PendingIncomingRepository(temporary.newFolder("cache"))
        val session = repository.beginSession()
        val cached = session.prepareUpload("sample.txt")
        cached.openOutputStream().use { it.write(42) }
        session.enqueue(listOf(PendingIncomingFile(cached.id, "sample.txt", 1L, "text/plain", "Mac Safari", cached.file, 1L)))

        var published = false
        var discarded = false
        val storage = object : TransferStorage {
            override fun openDownload(file: StagedFile) = error("Unexpected download")
            override fun canReceiveUploads() = true
            override fun prepareUpload(name: String, mimeType: String, relativePath: String?) = object : PendingUpload {
                override fun openOutputStream() = object : ByteArrayOutputStream() {
                    override fun close() = session.close()
                }
                override fun openInputStream() = error("Unexpected read")
                override fun publish(replacing: ExistingDownload?): SavedUpload {
                    published = true
                    return SavedUpload(name, "content://download/sample.txt")
                }
                override fun discard() { discarded = true }
            }
        }

        assertEquals(IncomingSaveResult(saved = 0, failed = 1), repository.save(setOf(cached.id), IncomingFileSaver(storage), null))
        assertFalse(published)
        assertTrue(discarded)
        assertFalse(cached.file.exists())
        assertTrue(repository.files.value.isEmpty())
    }
}
