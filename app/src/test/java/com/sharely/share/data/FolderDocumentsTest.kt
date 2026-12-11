package com.sharely.share.data

import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.StagedFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FolderDocumentsTest {
    @Test
    fun nestedFilesKeepTheRootAndTheirOriginalDraftDestination() = runBlocking {
        val root = FolderDocument("root", "Study notes")
        val science = FolderDocument("physics", "物理")
        val lab = FolderDocument("lab", "Lab 2")
        val first = document("one", "summary.txt", null)
        val second = document("two", "summary.txt", 0)
        val third = document("three", "summary.txt", 22)
        val tree = mapOf(root to listOf(science, first), science to listOf(lab, second), lab to listOf(third))

        val nested = collectFolderFiles(root) { parent, _ -> tree.getValue(parent) }
        assertEquals(listOf("Study notes", "Study notes/物理", "Study notes/物理/Lab 2"), nested.map { it.relativePath })
        assertEquals(listOf(null, 0L, 22L), nested.map { it.size })
        assertEquals(List(3) { "summary.txt" }, nested.map { it.name })

        val queues = FileQueueRepository()
        assertTrue(queues.localQueue.stage(listOf(checkNotNull(first.file))))
        val originalIds = queues.localQueue.currentFiles.map(StagedFile::id)
        assertTrue(queues.localQueue.publish(originalIds))
        // A document can be shared once on its own and again as part of a folder.
        assertTrue(queues.localQueue.stage(nested, wholeFolder = true))
        assertEquals(4, queues.localQueue.currentFiles.map(StagedFile::id).toSet().size)
        assertEquals(originalIds, queues.localQueue.state.value.publishedFiles.map(StagedFile::id))
        queues.localQueue.remove(originalIds.single())
        assertTrue(queues.localQueue.state.value.publishedFiles.isEmpty())
        assertEquals(nested.map(StagedFile::relativePath), queues.localQueue.currentFiles.map(StagedFile::relativePath))
        assertTrue(queues.onlineQueue.currentFiles.isEmpty())
        assertTrue(queues.onlineQueue.stage(nested, wholeFolder = true))
        assertTrue(queues.onlineQueue.stage(nested.map { it.copy(id = "again-${it.id}") }, wholeFolder = true))
        assertEquals(nested, queues.onlineQueue.currentFiles)
    }

    @Test
    fun wholeFolderNeverLeavesAPartialDraftWhenTheQueueIsNearlyFull() {
        val queues = FileQueueRepository()
        val old = List(FileQueueRepository.MAX_FILES - 1) { index -> checkNotNull(document("old-$index", "old.txt", 1).file) }
        val folder = List(2) { index -> checkNotNull(document("new-$index", "new.txt", 1).file).copy(relativePath = "New/Folder") }
        for (queue in listOf(queues.localQueue, queues.onlineQueue)) {
            assertTrue(queue.stage(old))
            assertFalse(queue.stage(folder, wholeFolder = true))
            assertEquals(old, queue.currentFiles)
        }
    }

    @Test
    fun emptyOversizedCyclicAndUnshareableTreesDoNotReturnAPartialSelection() = runBlocking {
        val root = FolderDocument("root", "Notes")
        suspend fun reason(children: (FolderDocument) -> List<FolderDocument>) =
            (runCatching { collectFolderFiles(root) { parent, _ -> children(parent) } }.exceptionOrNull() as? FolderReadException)?.reason

        assertEquals(FolderReadFailure.EMPTY, reason { emptyList() })
        assertEquals(FolderReadFailure.UNREADABLE, reason { listOf(root) })
        assertEquals(FolderReadFailure.TOO_MANY_FILES, reason {
            List(FileQueueRepository.MAX_FILES + 1) { document("file-$it", "file.txt", 1) }
        })
        var level = 0
        assertEquals(FolderReadFailure.PATH_TOO_LONG, reason { listOf(FolderDocument("level-${level++}", "ぁ".repeat(100))) })
    }

    private fun document(id: String, name: String, size: Long?) = FolderDocument(
        id, name, StagedFile("content://example/tree/root/document/$id", name, size, "text/plain"),
    )
}
