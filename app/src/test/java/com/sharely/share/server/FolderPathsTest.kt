package com.sharely.share.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderPathsTest {
    @Test
    fun preservesUnicodeButStripsTraversalAndPathRoots() {
        val path = safeRelativeDirectory("/../College notes/./物理\\..\\cafe\u0301///PRN")
        assertEquals("College notes/物理/café/_PRN", path)
        assertNull(safeRelativeDirectory("../ ./..\\\\"))
        assertEquals("C_/Notes", safeRelativeDirectory("C:\\Notes"))
        assertEquals("Folder", safeFolderSegment(".."))
        assertEquals("album_sub", safeFolderSegment("album/sub"))
        assertEquals(path, decodeFolderHeader(encodeFolderHeader(checkNotNull(path))))
    }

    @Test
    fun boundsTransferMetadataAndRejectsMalformedFolderHeaders() {
        val longPath = List(9) { "図".repeat(60) }.joinToString("/")
        assertEquals(longPath, decodeFolderHeader(encodeFolderHeader(longPath)))
        val oversized = (longPath + "/").repeat(2)
        assertNull(safeRelativeDirectory(oversized))
        assertThrows(IllegalArgumentException::class.java) { decodeFolderHeader(encodeFolderHeader(oversized)) }
        assertThrows(IllegalArgumentException::class.java) { decodeFolderHeader("#not-valid") }
        assertTrue(encodeFolderHeader(longPath).all { it.isLetterOrDigit() || it in "-_=" })
    }
}
