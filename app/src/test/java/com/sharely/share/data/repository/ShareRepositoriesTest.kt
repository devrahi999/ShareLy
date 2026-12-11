package com.sharely.share.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ShareRepositoriesTest {
    @Test
    fun queueDeduplicatesAndClearsWithoutChangingExistingIds() {
        val queue = FileQueueRepository().localQueue
        val photos = (1..101).map { StagedFile("content://phone/$it", "photo-$it.jpg", 2048, "image/jpeg") }
        assertTrue(queue.stage(photos.take(1)))
        assertTrue(queue.stage(listOf(photos.first().copy(id = "new-id"))))
        assertEquals(photos.first().id, queue.state.value.files.single().id)
        assertFalse(queue.stage(photos))
        assertEquals(FileQueueRepository.MAX_FILES, queue.state.value.files.size)
        queue.remove(photos.first().id)
        assertFalse(queue.state.value.files.contains(photos.first()))
        assertTrue(queue.stage(photos.takeLast(1)))
        queue.clear()
        assertTrue(queue.state.value.files.isEmpty())
    }

    @Test
    fun confirmationPublishesOnlyTheExactQueueAndStopKeepsDrafts() {
        val queue = FileQueueRepository().localQueue
        val first = StagedFile("content://phone/1", "first.jpg", 1, "image/jpeg")
        val second = StagedFile("content://phone/2", "second.jpg", 2, "image/jpeg")
        assertFalse(queue.publish(emptyList()))
        queue.stage(listOf(first))
        assertTrue(queue.state.value.publishedFiles.isEmpty())
        assertTrue(queue.publish(listOf(first.id)))

        queue.stage(listOf(second))
        assertFalse(queue.publish(listOf(first.id)))
        assertEquals(listOf(first), queue.state.value.publishedFiles)
        assertTrue(queue.publish(listOf(first.id, second.id)))
        queue.remove(first.id)
        assertEquals(listOf(second), queue.state.value.publishedFiles)
        queue.unpublish()
        assertEquals(listOf(second), queue.state.value.files)
        assertTrue(queue.state.value.publishedFiles.isEmpty())
    }

    @Test
    fun publicationIsCurrentUntilFilesOrAppsChangeAndRemovalRevokesAccessImmediately() {
        val queue = FileQueueRepository().localQueue
        val photo = StagedFile("content://phone/photo", "photo.jpg", 1, "image/jpeg")
        val app = StagedFile(ApkSource(File("base.apk"), emptyList(), "test.app"), "Test.apk", 1, "application/octet-stream")
        queue.stage(listOf(photo))
        assertFalse(queue.state.value.isPublicationCurrent)
        assertTrue(queue.publish(listOf(photo.id)))
        assertTrue(queue.state.value.isPublicationCurrent)
        queue.stage(listOf(photo.copy(id = "duplicate")))
        assertTrue(queue.state.value.isPublicationCurrent)

        queue.stage(listOf(app))
        assertFalse(queue.state.value.isPublicationCurrent)
        assertEquals(listOf(photo), queue.state.value.publishedFiles)
        queue.remove(app.id)
        assertTrue(queue.state.value.isPublicationCurrent)

        queue.stage(listOf(app))
        assertTrue(queue.publish(listOf(photo.id, app.id)))
        queue.remove(photo.id)
        assertFalse(queue.state.value.isPublicationCurrent)
        assertEquals(setOf(photo.id, app.id), queue.state.value.confirmedIds)
        assertEquals(listOf(app), queue.state.value.publishedFiles)
        queue.stage(listOf(photo))
        assertFalse(queue.state.value.isPublicationCurrent)
        assertEquals(listOf(app), queue.state.value.publishedFiles)
        queue.remove(photo.id)
        assertTrue(queue.publish(listOf(app.id)))
        assertTrue(queue.state.value.isPublicationCurrent)

        queue.unpublish()
        assertEquals(FileQueueState(files = listOf(app)), queue.state.value)
        assertTrue(queue.publish(listOf(app.id)))
        queue.remove(app.id)
        assertEquals(FileQueueState(), queue.state.value)
        queue.stage(listOf(photo))
        assertTrue(queue.publish(listOf(photo.id)))
        queue.clear()
        assertEquals(FileQueueState(), queue.state.value)
    }

    @Test
    fun targetedFileAndAppEditsNeverCrossQueuesOrChangePortalPublication() {
        val queues = FileQueueRepository()
        val local = queues.localQueue
        val online = queues.forTarget(QueueTarget.ONLINE)
        val photo = StagedFile("content://phone/photo", "photo.jpg", 1, "image/jpeg")
        val app = StagedFile(ApkSource(File("base.apk"), emptyList(), "test.app"), "Test.apk", 1, "application/octet-stream")
        val onlineCopy = photo.copy(id = "online-photo")

        queues.forTarget(QueueTarget.LOCAL).stage(listOf(photo))
        assertTrue(local.publish(listOf(photo.id)))
        online.stage(listOf(onlineCopy, app))
        assertEquals(listOf(photo), local.state.value.publishedFiles)
        assertTrue(local.state.value.isPublicationCurrent)
        assertEquals(listOf(onlineCopy, app), online.currentFiles)

        local.unpublish() // Stop Local, but keep the independent Online draft.
        local.remove(photo.id)
        local.stage(listOf(app))
        assertTrue(local.publish(listOf(app.id)))
        assertEquals(listOf(onlineCopy, app), online.currentFiles)
        online.remove(app.id)
        online.clear()
        assertEquals(listOf(app), local.state.value.publishedFiles)
        assertTrue(local.state.value.isPublicationCurrent)
        online.stage(listOf(onlineCopy))
        local.clear()
        assertEquals(FileQueueState(), local.state.value)
        assertEquals(listOf(onlineCopy), online.currentFiles)
    }

    @Test
    fun privacyChoicesStayWithTheirDraftAndUnsupportedFilesCannotBePublishedPrivately() {
        val (photo, text) = listOf(
            StagedFile("content://phone/1", "photo.jpg", 2, "image/jpeg"),
            StagedFile("content://phone/2", "notes.txt", 2, "text/plain"),
        )
        val queues = FileQueueRepository()
        val local = queues.localQueue
        val online = queues.onlineQueue
        assertTrue(local.stage(listOf(photo)))
        assertTrue(online.stage(listOf(text)))
        assertTrue(local.publish(listOf(photo.id)))
        online.toggleViewOnce()
        assertTrue(online.state.value.viewOnce)
        assertEquals(listOf(photo), local.state.value.publishedFiles)
        assertFalse(local.state.value.draftViewOnce)

        online.toggleViewOnce()
        local.toggleViewOnce()
        assertTrue(local.stage(listOf(text)))
        assertFalse(local.publish(listOf(photo.id, text.id), expectedViewOnce = true))
        assertTrue(local.state.value.publishedFiles.isEmpty())
        local.remove(text.id)
        assertTrue(local.publish(listOf(photo.id), expectedViewOnce = true))
        val protected = local.state.value.publishedFiles.single()
        local.toggleViewOnce() // The draft can become ordinary without exposing an existing protected share.
        assertEquals(protected, local.state.value.publishedFiles.single())
        assertTrue(local.state.value.hasProtectedPublication)
        assertFalse(local.state.value.isPublicationCurrent)
        assertFalse(online.state.value.viewOnce)
        assertEquals(listOf(text), online.currentFiles)
    }

    @Test
    fun onlineQueueDeduplicatesAndHasItsOwnCapacity() {
        val queues = FileQueueRepository()
        val files = (1..101).map { StagedFile("content://phone/$it", "file-$it", 1, "text/plain") }
        assertTrue(queues.localQueue.stage(files.take(100)))
        assertTrue(queues.onlineQueue.stage(files.take(1)))
        assertFalse(queues.onlineQueue.stage(files.drop(1).plus(files.first().copy(id = "duplicate"))))
        assertEquals(files.take(100), queues.onlineQueue.currentFiles)
        queues.onlineQueue.remove(files.first().id)
        assertTrue(queues.onlineQueue.stage(files.takeLast(1)))
        assertEquals(files.take(100), queues.localQueue.currentFiles)
        assertEquals(files.drop(1), queues.onlineQueue.currentFiles)
    }

    @Test
    fun clipboardKeepsIndependentTimestampedMessagesUntilCleared() {
        var time = 123L
        val clipboard = ClipboardRepository { time }
        assertTrue(clipboard.sendToBrowser("Phone"))
        time = 124L
        assertTrue(clipboard.receiveFromBrowser("Browser ✓"))
        assertFalse(clipboard.receiveFromBrowser("\n  \t"))
        assertFalse(clipboard.sendToBrowser("x".repeat(4097)))
        assertEquals(ClipboardMessage("Phone", 123L), clipboard.messages.value.phoneToBrowserText)
        assertEquals(ClipboardMessage("Browser ✓", 124L), clipboard.messages.value.browserToPhoneText)
        clipboard.clear()
        assertNull(clipboard.messages.value.phoneToBrowserText)
        assertNull(clipboard.messages.value.browserToPhoneText)
    }
}
