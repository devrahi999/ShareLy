package com.sharely.share.ui.main

import android.content.Intent
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.QueueTarget
import com.sharely.share.data.repository.StagedFile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IncomingShareHandlerTest {
    @Test
    fun singleStreamTakesPrecedenceOverItsTextCaptionAndClipPreview() {
        val uri = "content://gallery/cat"
        assertEquals(ShareInput.Streams(listOf(uri)), decode(Intent.ACTION_SEND, "text/plain", uri,
            listOf("content://gallery/preview"), "Look at this"))
    }

    @Test
    fun collectsOnlyContentUrisAndDeduplicatesMultipleStreamsInOrder() {
        val photo = "content://gallery/1"
        val video = "content://gallery/2"
        val extras = arrayListOf(photo, null, 1, "file:///etc/missing", video, photo)
        assertEquals(ShareInput.Streams(listOf(photo, video)), decode(Intent.ACTION_SEND_MULTIPLE, "*/*", extras))
    }

    @Test
    fun onlyLinkOrNoteSharesGoToClipboardAndPreviewArtIsNotAFile() {
        val text = "A link\nhttps://example.com/✓"
        assertEquals(ShareInput.Text(text), decode(Intent.ACTION_SEND, "text/plain; charset=utf-8",
            clip = listOf("content://chrome/preview"), text = StringBuilder(text)))
        assertEquals(ShareInput.Invalid, decode(Intent.ACTION_SEND, "text/html", text = text))
        assertEquals(ShareInput.Invalid, decode(Intent.ACTION_SEND, "text/plain", stream = 1, text = text))
        assertEquals(ShareInput.Invalid, decode(Intent.ACTION_SEND, "text/plain", text = "  \n"))
        assertNull(decode(Intent.ACTION_VIEW, "text/plain", text = text))
    }

    @Test
    fun acceptsClipOnlyFilesAndKeepsAnOverflowMarkerForTheChooser() {
        val clips = (0..150).map { "content://provider/document/$it" }
        val share = decode(Intent.ACTION_SEND_MULTIPLE, "application/pdf", clip = clips) as ShareInput.Streams
        assertEquals(clips.take(FileQueueRepository.MAX_FILES + 1), share.uris)
    }

    @Test
    fun chooserRoutesOnlyTheCurrentBatchToTheSelectedDraftWithoutPublishing() {
        val queues = FileQueueRepository()
        val live = StagedFile("content://provider/live", "live.txt", 4, "text/plain")
        queues.localQueue.stage(listOf(live))
        assertTrue(queues.localQueue.publish(listOf(live.id)))
        val local = StagedFile("content://provider/local", "photo.png", 8, "image/png")
        val online = StagedFile("content://provider/online", "notes.pdf", 12, "application/pdf")
        val first = ExternalShare.Files("first", listOf(local), incomplete = false)
        val second = ExternalShare.Files("second", listOf(online), incomplete = false)
        assertNull(second.destination("first", "LOCAL"))
        assertNull(second.destination("second", null))

        val localChoice = checkNotNull(first.destination("first", "LOCAL"))
        assertEquals(QueueTarget.LOCAL, localChoice)
        assertTrue(queues.forTarget(localChoice).stage(first.files))
        assertTrue(queues.onlineQueue.currentFiles.isEmpty())

        val onlineChoice = checkNotNull(second.destination("second", "ONLINE"))
        assertEquals(QueueTarget.ONLINE, onlineChoice)
        assertTrue(queues.forTarget(onlineChoice).stage(second.files))
        assertEquals(listOf(online), queues.onlineQueue.currentFiles)
        assertEquals(listOf(live, local), queues.localQueue.currentFiles)
        assertEquals(listOf(live), queues.localQueue.state.value.publishedFiles)
    }

    private fun decode(action: String, mime: String, stream: Any? = null, clip: List<String> = emptyList(), text: CharSequence? = null) =
        decodeShareInput(action, mime, stream, clip.asSequence(), text) { (it as? String)?.takeIf { value -> value.startsWith("content://") } }
}
