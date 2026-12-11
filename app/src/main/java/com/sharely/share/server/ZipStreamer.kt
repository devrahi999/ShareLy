package com.sharely.share.server

import com.sharely.share.data.repository.ApkSource
import com.sharely.share.data.repository.StagedFile
import java.io.BufferedOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val TRANSFER_BUFFER_SIZE = 32 * 1024

internal object ZipStreamer {
    const val FILE_NAME = "ShareLy_Bundle.zip"

    suspend fun write(output: OutputStream, files: List<StagedFile>, storage: TransferStorage, onBytes: (Int) -> Unit): List<Long> =
        archive(output) { zip ->
            val directories = files.map { safeRelativeDirectory(it.relativePath) }
            val usedNames = HashSet<String>()
            // Reserve all directories before naming leaves, even if a flat file comes first.
            for (directory in directories) {
                var path = directory.orEmpty()
                while (path.isNotEmpty() && usedNames.add(path.lowercase(Locale.ROOT))) {
                    path = path.substringBeforeLast('/', "")
                }
            }
            val buffer = ByteArray(TRANSFER_BUFFER_SIZE)
            files.mapIndexed { index, file ->
                currentCoroutineContext().ensureActive()
                zip.putNextEntry(ZipEntry(uniqueEntryName(safeFileName(file.name), usedNames, directories[index])))
                val source = file.source as? ApkSource
                val bytes = if (source != null && source.splitApks.isNotEmpty()) {
                    // Keep each app installable as its own .apks inside Download All.
                    writeApks(zip, source, buffer, onBytes)
                } else {
                    storage.openSource(file).use { streamBytes(it, zip, buffer, onBytes = onBytes) }
                }
                zip.closeEntry()
                bytes
            }
        }

    suspend fun writeApks(output: OutputStream, source: ApkSource, buffer: ByteArray, onBytes: (Int) -> Unit): Long = archive(output) { zip ->
        val usedNames = HashSet<String>()
        var bytes = 0L
        for ((index, apk) in (listOf(source.baseApk) + source.splitApks).withIndex()) {
            currentCoroutineContext().ensureActive()
            val name = if (index == 0) "base.apk" else safeFileName(apk.name).takeIf { it.endsWith(".apk", true) } ?: "split_$index.apk"
            apk.inputStream().use { input ->
                // Rebuilding the same split bundle on retry must give it the same hash.
                zip.putNextEntry(ZipEntry(uniqueEntryName(name, usedNames)).apply { time = 946_684_800_000L })
                bytes += streamBytes(input, zip, buffer, onBytes = onBytes)
                zip.closeEntry()
            }
        }
        bytes
    }

    private fun uniqueEntryName(name: String, usedNames: MutableSet<String>, directory: String? = null): String {
        val prefix = directory?.let { "$it/" }.orEmpty()
        var entry = "$prefix$name"
        var number = 2
        while (!usedNames.add(entry.lowercase(Locale.ROOT))) entry = prefix + numberedFileName(name, number++)
        return entry
    }

    private suspend fun <T> archive(output: OutputStream, write: suspend (ZipOutputStream) -> T): T {
        val buffered = BufferedOutputStream(output, TRANSFER_BUFFER_SIZE)
        val archive = StreamingZip(buffered).apply { setLevel(Deflater.NO_COMPRESSION) }
        try {
            val result = write(archive)
            archive.finish()
            buffered.flush()
            return result
        } finally {
            archive.release()
        }
    }

    // Do not finish a partial archive on failure or close the HTTP stream owned by Ktor.
    private class StreamingZip(output: OutputStream) : ZipOutputStream(output, Charsets.UTF_8) {
        fun release() = def.end()
    }
}

internal suspend fun streamBytes(
    input: InputStream,
    output: OutputStream?,
    buffer: ByteArray,
    expectedSize: Long? = null,
    onBytes: (Int) -> Unit = {},
): Long {
    val context = currentCoroutineContext()
    var copied = 0L
    while (true) {
        context.ensureActive()
        val count = input.read(buffer)
        if (count < 0) break
        if (count == 0) continue
        if (expectedSize != null) {
            val remaining = expectedSize - copied
            // Don't send the last chunk if the document now exceeds the advertised length.
            if (count > remaining || (count.toLong() == remaining && input.read() != -1)) {
                throw IOException("Staged document length changed")
            }
        }
        output?.write(buffer, 0, count)
        onBytes(count)
        copied += count
        if (copied == expectedSize) return copied
    }
    if (expectedSize != null && copied != expectedSize) throw EOFException("Staged document was shortened")
    return copied
}
