package com.sharely.share.ui.main

import com.sharely.share.data.IncomingSource
import com.sharely.share.data.repository.PendingIncomingFile
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PendingPreviewContentTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun selectsTheNativeViewerFromNormalizedMime() {
        assertEquals(PendingPreviewType.IMAGE, incomingPreviewType("image/webp", "photo"))
        assertEquals(PendingPreviewType.VIDEO, incomingPreviewType("Video/MP4", "clip"))
        assertEquals(PendingPreviewType.AUDIO, incomingPreviewType("audio/ogg", "music.ogg"))
        assertEquals(PendingPreviewType.PDF, incomingPreviewType(" Application/PDF; version=1.7", "manual"))
        assertEquals(PendingPreviewType.TEXT, incomingPreviewType("text/plain; charset=utf-8", "readme"))
        assertEquals(PendingPreviewType.TEXT, incomingPreviewType("text/html", "example.html"))
    }

    @Test
    fun genericMimeUsesOnlyKnownFileExtensions() {
        assertEquals(PendingPreviewType.IMAGE, incomingPreviewType("application/octet-stream", "snow.JPG"))
        assertEquals(PendingPreviewType.PDF, incomingPreviewType(null, "form.PdF"))
        assertEquals(PendingPreviewType.VIDEO, incomingPreviewType("*/*", "video.MOV"))
        assertEquals(PendingPreviewType.AUDIO, incomingPreviewType(null, "track.FLAC"))
        assertEquals(PendingPreviewType.TEXT, incomingPreviewType(null, "results.csv"))
        listOf("archive.zip", "photo.jpg.apk", "bundle.apks", "txt", "file").forEach {
            assertNull(incomingPreviewType("application/octet-stream", it))
        }
    }

    @Test
    fun concreteMimeIsNotOverriddenByAConflictingFileExtension() {
        assertEquals(PendingPreviewType.IMAGE, incomingPreviewType("image/png", "picture.pdf"))
        assertNull(incomingPreviewType("application/zip", "archive.png"))
        assertNull(incomingPreviewType("application/vnd.android.package-archive", "something.pdf"))
    }

    @Test
    fun routesPrivateLocalAndOnlineFilesByMimeOrDisplayName() = runBlocking {
        val cache = folder.newFolder()
        val fixtures = listOf(
            Triple("image/jpeg", "photo", PendingPreviewType.IMAGE),
            Triple("application/octet-stream", "Clip.MP4", PendingPreviewType.VIDEO),
            Triple("audio/mpeg", "song", PendingPreviewType.AUDIO),
            Triple("application/pdf", "manual", PendingPreviewType.PDF),
            Triple("*/*", "Notes.TXT", PendingPreviewType.TEXT),
        )
        for (source in IncomingSource.entries) {
            val directory = cache.resolve(source.pendingCacheDirectoryName)
            assertTrue(directory.mkdir())
            for ((mime, name, type) in fixtures) {
                val cachedFile = directory.resolve("$type.cache").apply { writeText("File for routing only") }
                val entry = pendingFile(cachedFile, mime, name)
                assertEquals(PendingPreviewTarget(type, cachedFile.canonicalFile), resolvePendingPreview(cache, source, entry))
            }
        }
    }

    @Test
    fun missingPrivateFileAndDeletionBetweenRoutingAndReadingAreSafe() = runBlocking {
        val cache = folder.newFolder()
        val source = IncomingSource.LAN
        val directory = cache.resolve(source.pendingCacheDirectoryName)
        assertTrue(directory.mkdir())
        val file = directory.resolve("notes.cache").apply { writeText("Hello") }
        val entry = pendingFile(file, "text/plain", "Notes.txt")
        val target = checkNotNull(resolvePendingPreview(cache, source, entry))
        assertTrue(file.delete())
        assertNull(resolvePendingPreview(cache, source, entry))
        assertNull(loadPendingPreview { readPendingText(target.file) })
    }

    @Test
    fun refusesDirectoriesAndFilesOutsideTheSelectedPrivateInbox() = runBlocking {
        val cache = folder.newFolder()
        val source = IncomingSource.LAN
        val lan = cache.resolve(source.pendingCacheDirectoryName)
        val online = cache.resolve(IncomingSource.ONLINE.pendingCacheDirectoryName)
        val sibling = cache.resolve("${lan.name}_other")
        for (directory in listOf(lan, online, sibling)) assertTrue(directory.mkdir())
        val inside = lan.resolve("file.cache").apply { writeText("Hello") }
        val onlineFile = online.resolve("file.cache").apply { writeText("Hello") }
        sibling.resolve("file.cache").writeText("Hello")
        assertNull(resolvePendingPreview(cache, source, pendingFile(inside, "application/zip", "Fake.txt")))
        for (invalid in listOf(lan, onlineFile, lan.resolve("../${sibling.name}/file.cache"))) {
            assertNull(resolvePendingPreview(cache, source, pendingFile(invalid, "text/plain", "Notes.txt")))
        }
    }

    @Test
    fun bitmapSamplingBoundsBothAxesAndRejectsInvalidDimensions() {
        assertEquals(1, incomingImageSampleSize(176, 100, 176))
        assertEquals(2, incomingImageSampleSize(177, 175, 176))
        assertEquals(32, incomingImageSampleSize(4_096, 512, 176))
        assertEquals(32, incomingImageSampleSize(512, 4_096, 176))
        assertEquals(4, incomingImageSampleSize(6_000, 4_000, PREVIEW_BITMAP_EDGE))
        assertNull(incomingImageSampleSize(-1, 22, 176))
    }

    @Test
    fun textPreviewReadsUnicodeAndKeepsMarkupLiteral() {
        val text = "नमस्ते\n<b>not HTML</b>"
        val file = folder.newFile()
        file.writeBytes(text.toByteArray(Charsets.UTF_16))
        assertEquals(PendingTextPreview(text, false), readPendingText(file))
        file.writeText("\uFEFF$text")
        assertEquals(PendingTextPreview(text, false), readPendingText(file))
    }

    @Test
    fun textLimitDoesNotSplitASurrogatePairOrCountTheBom() {
        val file = folder.newFile()
        val almostFull = "x".repeat(PREVIEW_TEXT_LIMIT - 1)
        file.writeText("\uFEFF${almostFull}y")
        assertFalse(readPendingText(file).truncated)
        file.writeText("$almostFull🙂\nafter the limit")
        val result = readPendingText(file)
        assertTrue(result.truncated)
        assertEquals(almostFull, result.text)
    }

    private fun pendingFile(file: File, mime: String, name: String) = PendingIncomingFile(
        id = file.name, fileName = name, fileSize = file.length(), mimeType = mime,
        senderDevice = "Test phone", tempFile = file, timestamp = 0L,
    )
}
