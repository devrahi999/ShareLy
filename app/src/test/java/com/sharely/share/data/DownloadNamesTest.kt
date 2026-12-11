package com.sharely.share.data

import com.sharely.share.server.MAX_UPLOAD_FILES
import com.sharely.share.server.numberedFileName
import com.sharely.share.server.safeFileName
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadNamesTest {
    @Test
    fun receivedAppAliasesAllowOnlyTheShareLyFolderAndSafeSubfolders() {
        val root = "Download/ShareLy"
        assertTrue(isInsideDownloadFolder("$root/", root))
        assertTrue(isInsideDownloadFolder("$root/Apps/授業/", root))
        assertFalse(isInsideDownloadFolder("Download/ShareLyElsewhere/", root))
        assertFalse(isInsideDownloadFolder("$root/../Other/", root))
        assertFalse(isInsideDownloadFolder("$root/..\\Other/", root))
        assertFalse(isInsideDownloadFolder(null, root))
    }

    @Test
    fun mediaStoreCanReserveAnEntireSameNameBatchAfterNumberedNamesRunOut() {
        val name = safeFileName("${"café ".repeat(60)}.pdf")
        val reserved = mutableSetOf<String>()
        val downloads = List(MAX_UPLOAD_FILES) {
            reserveMediaStoreDownload(name) { candidate ->
                (0..32).asSequence().map { if (it == 0) candidate else numberedFileName(candidate, it) }
                    .firstOrNull(reserved::add) ?: error("Failed to build unique file: $candidate")
            }
        }

        assertEquals(MAX_UPLOAD_FILES, downloads.map { it.second }.toSet().size)
        assertTrue(downloads.take(33).all { it.first == name })
        assertTrue(downloads.drop(33).all { it.first != name })
        assertTrue(reserved.all { it.endsWith(".pdf") && it.encodeToByteArray().size <= 255 })
    }

    @Test
    fun unrelatedProviderFailureDoesNotRetryAsADuplicate() {
        var attempts = 0
        val cause = IllegalStateException("Provider unavailable")
        val failure = assertThrows(IOException::class.java) {
            reserveMediaStoreDownload<String>("report.pdf") {
                attempts++
                throw cause
            }
        }
        assertEquals(1, attempts)
        assertEquals(cause, failure.cause)
    }
}
