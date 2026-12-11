package com.sharely.share.data.repository

import com.sharely.share.data.ShareMode
import com.sharely.share.data.VOICE_NOTE_MAX_BYTES
import com.sharely.share.data.VOICE_NOTE_MIME
import com.sharely.share.data.VOICE_NOTE_NAME
import java.io.IOException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PrivateMediaStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun claimsOnceAndDeletesAfterCloseWithoutAffectingOtherMode() {
        val local = PrivateMediaStore(temp.root, "local")
        val online = PrivateMediaStore(temp.root, "online")
        val localSession = local.beginSession()
        val onlineSession = online.beginSession()
        val view = localSession.receive(ShareMode.VIEW_ONCE, "ticket.pdf", "application/pdf")
        val second = localSession.receive(ShareMode.VIEW_ONCE, "second.png", "image/png")
        val voice = onlineSession.receive(ShareMode.VOICE_NOTE, VOICE_NOTE_NAME, VOICE_NOTE_MIME)

        val file = checkNotNull(local.openOnce(view.id))
        assertEquals(temp.root.resolve("view_once/local"), file.file.parentFile)
        assertArrayEquals(bytes, file.file.readBytes())
        assertEquals(listOf(second.id), local.inbox.value.map(PrivateMedia::id))
        assertNull(local.openOnce(view.id))
        assertNull(local.openOnce(second.id)) // There is only one viewer at a time.
        local.closeView(view.id)
        assertFalse(file.file.exists())
        assertNull(local.openOnce(view.id))
        assertNull(online.openOnce(voice.id))
        assertTrue(onlineSession.browserVoices().isEmpty()) // Incoming app-to-app notes never publish to the portal.

        assertEquals(second.id, local.openOnce(second.id)?.id)
        localSession.close()
        assertNull(local.viewing.value)
        assertFalse(second.file.exists())
        assertTrue(voice.file.exists())
        assertEquals(voice.id, online.inbox.value.single().id)
        onlineSession.close()
        assertTrue(online.inbox.value.isEmpty())
        assertFalse(voice.file.exists())
    }

    @Test
    fun stopDiscardsUncommittedFilesAndOldHandlesCannotWriteToNewSession() {
        val store = PrivateMediaStore(temp.root, "local")
        val first = store.beginSession()
        val upload = first.prepare(ShareMode.VIEW_ONCE)
        upload.openOutputStream().use { it.write(bytes) }
        store.purgeOrphans()
        assertTrue(upload.file.exists())
        val note = first.receive(ShareMode.VOICE_NOTE, VOICE_NOTE_NAME, VOICE_NOTE_MIME)
        first.revoke()
        assertTrue(store.inbox.value.isEmpty())
        assertThrows(IOException::class.java) { upload.openOutputStream() }
        assertThrows(IOException::class.java) { first.commit(listOf(PrivateUpload.Completed(upload, "a.pdf", "application/pdf", "Sender"))) }
        first.close()
        assertFalse(note.file.exists())
        val replacement = store.beginSession()
        val next = replacement.receive(ShareMode.VOICE_NOTE, VOICE_NOTE_NAME, VOICE_NOTE_MIME)
        first.close()
        assertFalse(upload.file.exists())
        assertFalse(first.canReceive(ShareMode.VIEW_ONCE, 1, 4))
        assertFalse(replacement.canReceive(ShareMode.VOICE_NOTE, 1, VOICE_NOTE_MAX_BYTES + 1L))
        assertThrows(IOException::class.java) { upload.openOutputStream() }
        assertTrue(next.file.exists())
        replacement.close()
        assertFalse(next.file.exists())
    }

    private fun PrivateMediaStore.Session.receive(mode: ShareMode, name: String, mime: String) = prepare(mode).also { upload ->
        upload.openOutputStream().use { it.write(bytes) }
        commit(listOf(PrivateUpload.Completed(upload, name, mime, "Sender")))
    }

    private companion object { val bytes = byteArrayOf(2, 5, 7, 1) }
}
