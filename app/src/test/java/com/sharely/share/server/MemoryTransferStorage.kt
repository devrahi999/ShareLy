package com.sharely.share.server

import com.sharely.share.data.repository.StagedFile
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal class MemoryTransferStorage(private val publishName: (String) -> String = { it }) : TransferStorage {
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

    override fun prepareUpload(name: String, mimeType: String) = MemoryUpload(name, mimeType).also(uploads::add)

    inner class MemoryUpload(val name: String, val mimeType: String) : PendingUpload {
        val data = object : ByteArrayOutputStream() {
            override fun write(bytes: ByteArray, offset: Int, length: Int) {
                check(length <= TRANSFER_BUFFER_SIZE)
                super.write(bytes, offset, length)
            }
        }
        @Volatile var published = false
        @Volatile var discarded = false

        override fun openOutputStream() = data

        override fun publish(): SavedUpload {
            if (name == failPublishing) throw IOException("Test storage unavailable")
            published = true
            val finalName = publishName(name)
            return SavedUpload(fileName = finalName, uriString = "memory://uploads/$finalName")
        }

        override fun discard() {
            discarded = true
            published = false
        }
    }
}
