package com.sharely.share.p2p

import com.sharely.share.data.repository.finishSha256
import com.sharely.share.p2p.P2pProtocol.Control
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class P2pProtocolTest {
    @Test
    fun controlFramesRoundTripWithoutLosingUnicodeOrLargeSizes() {
        val controls = listOf(
            Control.Manifest("Téléphone 📱", 2, 5_000_000_000),
            Control.FileStart(0, "資料 \"a\".bin", 5_000_000_000, "application/octet-stream", ABC_SHA),
            Control.WindowAck(0, P2pProtocol.MAX_BUFFERED_BYTES),
            Control.FileEnd(0, ABC_SHA),
            Control.SessionComplete,
        )
        for (control in controls) {
            val frame = P2pProtocol.encode(control)
            assertFalse(frame.binary)
            assertEquals(control, P2pProtocol.decode(frame))
        }
        assertEquals(
            """{"type":"MANIFEST","senderDevice":"Pixel","fileCount":1,"totalBytes":3}""",
            P2pProtocol.encode(Control.Manifest("Pixel", 1, 3)).bytes.decodeToString(),
        )
    }

    @Test
    fun rejectsMalformedOversizedAndOutOfRangeFrames() {
        val invalid = listOf(
            "[]", "{", """{"type":"UNRECOGNIZED"}""",
            """{"type":"MANIFEST","senderDevice":"Pixel","fileCount":"1","totalBytes":3}""",
            """{"type":"MANIFEST","senderDevice":"Pixel","fileCount":101,"totalBytes":3}""",
            """{"type":"MANIFEST","senderDevice":"Pixel","fileCount":1,"totalBytes":8589934593}""",
            """{"type":"FILE_START","index":0,"name":"one","size":-1,"mimeType":"text/plain","sha256":"$ABC_SHA"}""",
            """{"type":"FILE_END","index":0,"sha256":"wrong"}""",
            """{"type":"WINDOW_ACK","index":0,"receivedBytes":32768}""",
            " ".repeat(P2pProtocol.MAX_CONTROL_BYTES + 1),
        )
        for (json in invalid) {
            assertThrows(P2pException::class.java) { P2pProtocol.decode(P2pProtocol.Frame(json.encodeToByteArray(), false)) }
        }
        assertThrows(P2pException::class.java) { P2pProtocol.decode(P2pProtocol.Frame(byteArrayOf(0xc0.toByte()), false)) }
        assertThrows(P2pException::class.java) { P2pProtocol.decode(P2pProtocol.encode(Control.SessionComplete).copy(binary = true)) }
    }

    @Test
    fun verifiesKnownSha256AcrossChunksAndForEmptyFiles() {
        assertEquals(ABC_SHA, MessageDigest.getInstance("SHA-256").apply { update("abc".encodeToByteArray()) }.finishSha256())
        val verifier = P2pFileVerifier(3, ABC_SHA)
        verifier.update("a".encodeToByteArray())
        verifier.update("bc".encodeToByteArray())
        assertTrue(verifier.verify(ABC_SHA))
        assertTrue(P2pFileVerifier(0, EMPTY_SHA).verify(EMPTY_SHA))
    }

    @Test
    fun rejectsAlteredTruncatedOverlengthAndWrongTrailer() {
        assertFalse(P2pFileVerifier(3, ABC_SHA).apply { update("abd".encodeToByteArray()) }.verify(ABC_SHA))
        assertFalse(P2pFileVerifier(3, ABC_SHA).apply { update("ab".encodeToByteArray()) }.verify(ABC_SHA))
        assertFalse(P2pFileVerifier(3, ABC_SHA).apply { update("abc".encodeToByteArray()) }.verify(EMPTY_SHA))
        assertThrows(P2pException::class.java) { P2pFileVerifier(3, ABC_SHA).update("abcd".encodeToByteArray()) }
        assertThrows(P2pException::class.java) { P2pFileVerifier(0, EMPTY_SHA).update(byteArrayOf()) }
    }

    private companion object {
        const val ABC_SHA = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        const val EMPTY_SHA = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
    }
}
