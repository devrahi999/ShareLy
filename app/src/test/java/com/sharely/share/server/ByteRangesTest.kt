package com.sharely.share.server

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ByteRangesTest {
    @Test
    fun parsesSingleExplicitOpenEndedAndSuffixRanges() {
        assertEquals(PreviewRange.Slice(0, 1), parsePreviewRange("bytes=0-1", 123))
        assertEquals(PreviewRange.Slice(100, 122), parsePreviewRange("bytes=100-", 123))
        assertEquals(PreviewRange.Slice(115, 122), parsePreviewRange("bytes=-8", 123))
        assertEquals(PreviewRange.Slice(0, 122), parsePreviewRange("bytes=-999", 123))
        assertEquals(PreviewRange.Slice(80, 122), parsePreviewRange("bytes=80-999", 123))
        assertEquals(PreviewRange.Slice(0, 0), parsePreviewRange("ByTeS=0000-000", 123))
        val large = parsePreviewRange("bytes=4294967296-4294967298", 5_000_000_000) as PreviewRange.Slice
        assertEquals(4_294_967_296L, large.first)
        assertEquals(3L, large.length)
    }

    @Test
    fun rejectsInvalidAndUnsatisfiableRangesWithoutOverflows() {
        for (range in listOf("bytes=123-", "bytes=-0", "bytes=-", "bytes=8-2", "bytes=bogus", "bytes=92233720368547758080-")) {
            assertEquals(range, PreviewRange.Unsatisfiable, parsePreviewRange(range, 123))
        }
        assertEquals(PreviewRange.Unsatisfiable, parsePreviewRange("bytes=0-0", 0))
        assertEquals(PreviewRange.Slice(50, 99), parsePreviewRange("bytes=50-99999999999999999999999", 100))
        assertEquals(PreviewRange.Full, parsePreviewRange("bytes=0-1,10-11", 123))
        assertEquals(PreviewRange.Full, parsePreviewRange("items=0-1", 123))
        assertEquals(PreviewRange.Full, parsePreviewRange(null, 123))
    }

    @Test
    fun fallsBackToBoundedReadsForPipesAndDoesNotReadBeyondTheSlice() = runBlocking {
        val source = ByteArray(TRANSFER_BUFFER_SIZE * 6) { (it % 251).toByte() }
        var position = 0
        val pipe = object : InputStream() {
            override fun skip(count: Long): Long = throw IOException("Not seekable")
            override fun read(): Int = error("Expected chunked reads")
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                check(count <= TRANSFER_BUFFER_SIZE)
                val available = minOf(count, source.size - position)
                if (available <= 0) return -1
                source.copyInto(bytes, offset, position, position + available)
                position += available
                return available
            }
        }
        val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
        val first = TRANSFER_BUFFER_SIZE * 2 + 11
        val count = TRANSFER_BUFFER_SIZE * 2 + 7
        val output = ByteArrayOutputStream()
        pipe.skipToByte(first.toLong(), buffer)
        pipe.copyByteSlice(output, count.toLong(), buffer)
        assertEquals(first + count, position)
        assertArrayEquals(source.copyOfRange(first, first + count), output.toByteArray())
    }

    @Test
    fun failsIfTheSourceEndsBeforeItsAdvertisedSlice() {
        assertThrows(EOFException::class.java) {
            runBlocking { byteArrayOf(1).inputStream().copyByteSlice(ByteArrayOutputStream(), 2, ByteArray(16)) }
        }
    }

    @Test
    fun doesNotWriteAChunkIfAccessIsRevokedWhileTheSourceIsReading() {
        var published = true
        val source = object : ByteArrayInputStream(byteArrayOf(1, 2)) {
            override fun read(bytes: ByteArray, offset: Int, count: Int): Int {
                published = false
                return super.read(bytes, offset, count)
            }
        }
        val destination = ByteArrayOutputStream()
        assertThrows(IOException::class.java) {
            runBlocking {
                source.copyByteSlice(destination, 2, ByteArray(16)) {
                    if (!published) throw IOException("Publication revoked")
                }
            }
        }
        assertEquals(0, destination.size())
    }
}
