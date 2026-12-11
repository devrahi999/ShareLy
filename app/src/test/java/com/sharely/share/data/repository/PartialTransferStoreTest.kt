package com.sharely.share.data.repository

import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PartialTransferStoreTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun isolatesCheckpointsByTransportPeerPositionAndFileIdentity() {
        val store = PartialTransferStore(temporary.root)
        val file = ResumeFile("report.txt", "text/plain", 10, sha256(ByteArray(10)), "Work")
        store.open(PartialChannel.NEARBY, "first peer", 0, file).use { lease ->
            lease.append().use { it.write(byteArrayOf(1, 2, 3)) }
            assertThrows(IOException::class.java) { store.open(PartialChannel.NEARBY, "first peer", 0, file) }
        }
        assertEquals(3L, store.offset(PartialChannel.NEARBY, "first peer", 0, file))
        assertEquals(0L, store.offset(PartialChannel.NEARBY, "second peer", 0, file))
        assertEquals(0L, store.offset(PartialChannel.NEARBY, "first peer", 1, file))
        assertEquals(0L, store.offset(PartialChannel.BROWSER, "first peer", 0, file))
        assertEquals(0L, store.offset(PartialChannel.ONLINE, "first peer", 0, file))
        assertEquals(0L, store.offset(PartialChannel.NEARBY, "first peer", 0, file.copy(relativePath = "Home")))
        assertEquals(0L, store.offset(PartialChannel.NEARBY, "first peer", 0, file.copy(sha256 = sha256(ByteArray(10) { 1 }))))
    }

    @Test
    fun resumesOnlyFromAnAlignedPrefixUnlessTheEntireFileWasReceived() {
        val store = PartialTransferStore(temporary.root)
        val alignment = 64 * 1024
        val contents = ByteArray(alignment * 2 + 7) { (it * 13).toByte() }
        val file = ResumeFile("clip.mp4", "video/mp4", contents.size.toLong(), sha256(contents))
        store.open(PartialChannel.ONLINE, "peer", 0, file).use { lease ->
            lease.append().use { it.write(contents, 0, alignment + 3) }
        }
        store.open(PartialChannel.ONLINE, "peer", 0, file, alignment).use { lease ->
            assertEquals(alignment.toLong(), lease.offset)
            assertEquals(lease.offset, lease.part.length())
            lease.append().use { it.write(contents, alignment, contents.size - alignment) }
        }
        store.open(PartialChannel.ONLINE, "peer", 0, file, alignment).use { lease ->
            assertEquals(contents.size.toLong(), lease.offset)
            assertArrayEquals(contents, lease.openInputStream().use { it.readBytes() })
            store.discard(PartialChannel.ONLINE, "peer", 0, file)
            assertTrue(lease.part.exists()) // Revocation does not delete a stream out from under its writer.
        }
        assertEquals(0L, store.offset(PartialChannel.ONLINE, "peer", 0, file))
        assertTrue(temporary.root.resolve("partial_transfers/online").listFiles().orEmpty().isEmpty())
    }

    @Test
    fun startupRetainsOnlyNearbyAndExpiresInactiveBytesAfter24Hours() {
        var clock = 10_000L
        val file = ResumeFile("report.txt", "text/plain", 3, sha256(byteArrayOf(1, 2, 3)))
        val store = PartialTransferStore(temporary.root, now = { clock })
        for (channel in PartialChannel.entries) {
            store.open(channel, "batch", 0, file).use { lease -> lease.append().use { it.write(1) } }
        }
        val restarted = PartialTransferStore(temporary.root, now = { clock })
        restarted.pruneOrphans()
        assertEquals(0L, restarted.offset(PartialChannel.BROWSER, "batch", 0, file))
        assertEquals(0L, restarted.offset(PartialChannel.ONLINE, "batch", 0, file))
        clock += PARTIAL_LIFETIME_MS - 1
        assertEquals(1L, restarted.offset(PartialChannel.NEARBY, "batch", 0, file))
        clock++
        restarted.pruneExpired()
        assertEquals(0L, restarted.offset(PartialChannel.NEARBY, "batch", 0, file))
        assertFalse(temporary.root.walkTopDown().any { it.isFile })
    }

    @Test
    fun reservesSpaceForEveryWriterWithoutEvictingAnUnexpiredCheckpoint() {
        val store = PartialTransferStore(temporary.root, maxBytes = 12, maxFiles = 2)
        val file = ResumeFile("report.txt", "text/plain", 8, sha256(ByteArray(8)))
        store.open(PartialChannel.NEARBY, "batch", 0, file).use { lease ->
            assertThrows(IOException::class.java) { store.open(PartialChannel.NEARBY, "batch", 1, file) }
            lease.append().use { it.write(byteArrayOf(1, 2, 3, 4)) }
        }
        store.open(PartialChannel.NEARBY, "batch", 1, file).use {
            val empty = file.copy(size = 0, sha256 = sha256(ByteArray(0)))
            assertThrows(IOException::class.java) { store.open(PartialChannel.NEARBY, "batch", 2, empty) }
        }
        assertEquals(4L, store.offset(PartialChannel.NEARBY, "batch", 0, file))
    }
}
