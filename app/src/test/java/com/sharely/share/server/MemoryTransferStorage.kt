package com.sharely.share.server

import com.sharely.share.data.repository.StagedFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal class MemoryTransferStorage(
    private val detectDuplicates: Boolean = false,
    private val publishName: (String) -> String = { it },
) : TransferStorage {
    val contents = ConcurrentHashMap<String, ByteArray>()
    val opens = ConcurrentHashMap<String, AtomicInteger>()
    val uploads = CopyOnWriteArrayList<MemoryUpload>()
    @Volatile var receiveUploads = true
    @Volatile var failPublishing: String? = null

    override fun openDownload(file: StagedFile): ByteArrayInputStream {
        opens.computeIfAbsent(file.id) { AtomicInteger() }.incrementAndGet()
        return object : ByteArrayInputStream(contents[file.id] ?: throw FileNotFoundException()) {
            override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                check(length <= TRANSFER_BUFFER_SIZE)
                return super.read(buffer, offset, length)
            }
        }
    }

    override fun canReceiveUploads() = receiveUploads

    override fun prepareUpload(name: String, mimeType: String, relativePath: String?) =
        MemoryUpload(name, mimeType, relativePath).also(uploads::add)

    override fun findDuplicate(name: String, size: Long, relativePath: String?): ExistingDownload? = if (!detectDuplicates) null
        else uploads.firstOrNull { it.published && it.savedName == name && it.relativePath == relativePath && it.data.size().toLong() == size }

    inner class MemoryUpload(val name: String, val mimeType: String, val relativePath: String?) : PendingUpload, ExistingDownload {
        val data = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(length <= TRANSFER_BUFFER_SIZE)
                super.write(bytes, offset, length)
            }
        }
        @Volatile var published = false
        @Volatile var discarded = false
        var savedName: String? = null

        override fun openOutputStream() = data
        override fun openInputStream() = ByteArrayInputStream(data.toByteArray())

        override fun publish(replacing: ExistingDownload?): SavedUpload {
            if (name == failPublishing) throw IOException("Test storage unavailable")
            (replacing as? MemoryUpload)?.discard()
            var finalName = publishName(name)
            if (detectDuplicates) {
                val occupied = uploads.filter { it.published && it.relativePath == relativePath }.mapTo(HashSet()) { it.savedName }
                var suffix = 1
                while (finalName in occupied) finalName = numberedFileName(name, suffix++)
            }
            savedName = finalName
            published = true
            val folder = relativePath?.let { "$it/" }.orEmpty()
            return SavedUpload(fileName = finalName, uriString = "memory://uploads/$folder$finalName")
        }

        override fun discard() {
            discarded = true
            published = false
        }
    }
}
