package com.sharely.share.data

import com.sharely.share.data.repository.IncomingSaveResult
import com.sharely.share.data.repository.PendingIncomingFile
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.server.MemoryTransferStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class IncomingFileSaverTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun sortsLooseFilesIntoFiveFoldersWithoutFlatteningExplicitPaths() {
        val examples = mapOf(
            ("photo" to "image/heic") to "Photos", ("clip.MKV" to "application/octet-stream") to "Videos",
            ("letter" to "text/plain") to "Documents", ("report.PDF" to "application/pdf") to "Documents",
            ("slides.pptx" to "application/zip") to "Documents", ("App.apk" to "application/octet-stream") to "Apps",
            ("App.apks" to "application/zip") to "Apps", ("backup.7Z" to "application/octet-stream") to "Archives",
            ("backup.rar" to "application/vnd.rar") to "Archives", ("backup.tgz" to "application/gzip") to "Archives",
        )
        for ((file, folder) in examples) {
            val (name, mime) = file
            assertEquals(folder, incomingTarget(name, mime, null, autoSort = true).relativePath)
            assertNull(incomingTarget(name, mime, null, autoSort = false).relativePath)
            assertEquals("Project/Attachments", incomingTarget(name, mime, "Project/../Attachments", autoSort = true).relativePath)
        }
        assertNull(incomingTarget("song.mp3", "audio/mpeg", null, autoSort = true).relativePath)
        assertFalse(IncomingSaveOptions().autoSort)
        assertTrue(IncomingSaveOptions().duplicateShield)
    }

    @Test
    fun manualSaveChecksExactSizeInTheChosenFolderAndOffersAllThreeDecisions() = runBlocking {
        val inbox = PendingIncomingRepository(temp.newFolder())
        val review = inbox.beginSession()
        val storage = MemoryTransferStorage(detectDuplicates = true)
        val saver = IncomingFileSaver(storage)
        val name = "notes.txt"
        val mime = "text/plain"
        val docs = "Documents"
        val older = storage.prepareUpload(name, mime, docs).apply {
            openOutputStream().use { it.write(byteArrayOf(1, 2)) }
            publish()
        }
        val firstConflict = review.enqueueFile(name, byteArrayOf(3, 4))
        val sameNameDifferentSize = review.enqueueFile(name, byteArrayOf(5))
        val sameNameOtherPath = review.enqueueFile(name, byteArrayOf(6, 7), relativePath = "Class/Week 1")
        val options = IncomingSaveOptions(autoSort = true)
        val all = setOf(firstConflict.id, sameNameDifferentSize.id, sameNameOtherPath.id)

        assertEquals(IncomingSaveResult(2, 0, duplicates = setOf(firstConflict.id)), inbox.save(all, saver, null, options))
        assertEquals(listOf(docs, docs, "Class/Week 1"), storage.uploads.filter { it.published }.map { it.relativePath })
        assertEquals(firstConflict.copy(conflict = IncomingConflict(incomingTarget(name, mime, null, true), older, false)), inbox.files.value.single())
        assertTrue(older.published)
        assertEquals(IncomingSaveResult(0, 0, skipped = 1), inbox.save(setOf(firstConflict.id), saver, null, options, DuplicateAction.SKIP))
        assertTrue(older.published)
        assertFalse(firstConflict.tempFile.exists())

        val keep = review.enqueueFile(name, byteArrayOf(8, 9))
        assertEquals(IncomingSaveResult(0, 0, duplicates = setOf(keep.id)), inbox.save(setOf(keep.id), saver, null, options))
        assertEquals(IncomingSaveResult(1, 0), inbox.save(setOf(keep.id), saver, null, options, DuplicateAction.KEEP_BOTH))
        assertEquals("notes (2).txt", storage.uploads.last().savedName)
        assertTrue(older.published)

        val conflict = IncomingConflict(incomingTarget(name, mime, null, autoSort = true), older, autoSave = true)
        val replace = review.enqueueFile(name, byteArrayOf(10, 11), conflict = conflict)
        // An Auto-Save conflict keeps its original destination even if Auto-Sort is changed later.
        storage.failPublishing = name
        assertEquals(IncomingSaveResult(0, 1), inbox.save(setOf(replace.id), saver, null, IncomingSaveOptions(), DuplicateAction.REPLACE))
        assertTrue(older.published)
        assertTrue(replace.tempFile.exists())
        storage.failPublishing = null
        assertEquals(IncomingSaveResult(1, 0), inbox.save(setOf(replace.id), saver, null, IncomingSaveOptions(), DuplicateAction.REPLACE))
        assertEquals(name, storage.uploads.last().savedName)
        assertEquals(docs, storage.uploads.last().relativePath)
        assertArrayEquals(byteArrayOf(10, 11), storage.uploads.last().data.toByteArray())
        assertFalse(older.published)
        assertTrue(inbox.files.value.isEmpty())
        review.close()
    }

    @Test
    fun replacementNeverOverwritesANewMatchWithoutReviewAndSkippingNeverSaves() = runBlocking {
        val inbox = PendingIncomingRepository(temp.newFolder())
        val review = inbox.beginSession()
        val storage = MemoryTransferStorage(detectDuplicates = true)
        val saver = IncomingFileSaver(storage)
        val name = "notes.txt"
        fun saveOldCopy(byte: Int) = storage.prepareUpload(name, "text/plain", null).apply {
            openOutputStream().use { it.write(byte) }
            publish()
        }
        val first = saveOldCopy(1)
        val waiting = review.enqueueFile(name, byteArrayOf(2))
        val ids = setOf(waiting.id)
        val conflict = IncomingSaveResult(0, 0, duplicates = ids)
        assertEquals(conflict, inbox.save(ids, saver, null))
        first.discard()
        val differentMatch = saveOldCopy(3)

        assertEquals(conflict, inbox.save(ids, saver, null, action = DuplicateAction.REPLACE))
        assertTrue(differentMatch.published)
        assertEquals(differentMatch, inbox.files.value.single().conflict?.existing)
        differentMatch.discard()
        val ordinaryFile = review.enqueueFile("leave.txt", byteArrayOf(4))
        assertEquals(IncomingSaveResult(0, 0, skipped = 1), inbox.save(ids + ordinaryFile.id, saver, null, action = DuplicateAction.SKIP))
        assertTrue(storage.uploads.none { it.published })
        assertEquals(listOf(ordinaryFile), inbox.files.value)
        assertFalse(waiting.tempFile.exists())
        review.close()
    }

    @Test
    fun simultaneousManualSavesFromSeparateInboxesOnlyPublishOneExactMatch() = runBlocking {
        val cache = temp.newFolder()
        val lan = PendingIncomingRepository(cache)
        val online = PendingIncomingRepository(cache, IncomingSource.ONLINE.pendingCacheDirectoryName)
        val localFile = lan.beginSession().enqueueFile("same.txt", byteArrayOf(0))
        val onlineFile = online.beginSession().enqueueFile("same.txt", byteArrayOf(1))
        val storage = MemoryTransferStorage(detectDuplicates = true)
        val saver = IncomingFileSaver(storage)
        val results = listOf(lan to localFile, online to onlineFile).map { (inbox, file) ->
            async(Dispatchers.IO) { inbox.save(setOf(file.id), saver, null) }
        }.awaitAll()
        assertEquals(1, results.sumOf { it.saved })
        assertEquals(1, results.sumOf { it.duplicates.size })
        assertEquals(1, storage.uploads.count { it.published })
        val pending = (lan.files.value + online.files.value).single()
        assertEquals(results.flatMap { it.duplicates }.single(), pending.id)
        assertTrue(pending.tempFile.exists())
    }

    private fun PendingIncomingRepository.Session.enqueueFile(
        name: String, bytes: ByteArray, relativePath: String? = null, conflict: IncomingConflict? = null,
    ): PendingIncomingFile {
        val cached = prepareUpload(name)
        cached.openOutputStream().use { it.write(bytes) }
        return PendingIncomingFile(
            cached.id, name, bytes.size.toLong(), "text/plain", "Sender", cached.file, 1L, relativePath, conflict,
        ).also { enqueue(listOf(it)) }
    }
}
