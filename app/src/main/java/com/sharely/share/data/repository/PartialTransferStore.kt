package com.sharely.share.data.repository

import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val PARTIAL_MAX_BYTES = 8L * 1024 * 1024 * 1024
internal val PARTIAL_LIFETIME_MS = TimeUnit.HOURS.toMillis(24)

internal enum class PartialChannel(val directory: String) { BROWSER("browser"), NEARBY("nearby"), ONLINE("online") }

internal data class ResumeFile(val name: String, val mimeType: String, val size: Long, val sha256: String, val relativePath: String? = null) {
    init { require(size in 0..PARTIAL_MAX_BYTES && isSha256(sha256)) }
}

internal fun isSha256(value: String) = value.length == 64 && value.all { it in "0123456789abcdef" }

internal fun MessageDigest.finishSha256(): String = buildString(64) {
    val hex = "0123456789abcdef"
    for (byte in digest()) {
        val value = byte.toInt() and 255
        append(hex[value ushr 4]).append(hex[value and 15])
    }
}

internal fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").apply { update(bytes) }.finishSha256()

/** Read a bounded prefix, including for streams that don't support seeking. */
internal suspend fun InputStream.readTransferPrefix(length: Long, buffer: ByteArray, onRead: (Int) -> Unit) {
    val context = currentCoroutineContext()
    var remaining = length
    while (remaining > 0) {
        context.ensureActive()
        val n = read(buffer, 0, minOf(remaining, buffer.size.toLong()).toInt())
        if (n < 0) throw java.io.EOFException("Temporary file was shortened")
        if (n == 0) continue
        onRead(n)
        remaining -= n
    }
}

/** Length-prefix fields so names/paths cannot collide or become filesystem components. */
internal fun resumeIdentity(vararg fields: String): String = sha256(fields.joinToString("") { "${it.length}:$it" }.encodeToByteArray())

/** One writer per file, with a bounded amount of private data per transport. No public path or URI. */
internal class PartialTransferStore(
    cacheDir: File,
    private val now: () -> Long = System::currentTimeMillis,
    private val maxBytes: Long = PARTIAL_MAX_BYTES,
    private val maxFiles: Int = 100,
) {
    private val root = cacheDir.resolve("partial_transfers")
    private val active = HashMap<File, Lease>()

    @Synchronized
    fun open(channel: PartialChannel, scope: String, index: Int, file: ResumeFile, alignment: Int = 1): Lease =
        open(channel, scope, index, file, alignment, retainCheckpoint = true)

    @Synchronized
    fun openTemporary(channel: PartialChannel, file: ResumeFile): Lease =
        open(channel, UUID.randomUUID().toString(), 0, file, 1, retainCheckpoint = false)

    private fun open(
        channel: PartialChannel, scope: String, index: Int, file: ResumeFile, alignment: Int, retainCheckpoint: Boolean,
    ): Lease {
        require(alignment > 0)
        val part = path(channel, scope, index, file)
        if (part in active) throw IOException("File is being resumed already")
        prune(channel)
        var offset = checkpoint(part, file)
        if (offset < file.size) offset -= offset % alignment
        val siblings = parts(channel).filter { it != part && it !in active }
        val writers = active.values.filter { it.part.parentFile == part.parentFile }
        // Reserve the remaining space of every active writer as well as the bytes already on disk.
        if (siblings.size + writers.size >= maxFiles ||
            file.size > maxBytes - siblings.sumOf(File::length) - writers.sumOf { it.file.size }
        ) throw IOException("Not enough temporary storage for this transfer")
        val directory = checkNotNull(part.parentFile)
        if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) throw IOException("Cannot open temporary storage")
        if (part.length() != offset || !part.isFile) RandomAccessFile(part, "rw").use { it.setLength(offset) }
        return Lease(part, file, offset, retainCheckpoint).also { active[part] = it }
    }

    @Synchronized
    fun offset(channel: PartialChannel, scope: String, index: Int, file: ResumeFile): Long =
        checkpoint(path(channel, scope, index, file), file)

    @Synchronized
    fun discard(channel: PartialChannel, scope: String, index: Int, file: ResumeFile) {
        val part = path(channel, scope, index, file)
        active[part]?.let { it.discarded = true } ?: remove(part)
    }

    /** Browser and Online checkpoints belong to a live session. Nearby can be reapproved after restart. */
    @Synchronized
    fun pruneOrphans() {
        for (channel in listOf(PartialChannel.BROWSER, PartialChannel.ONLINE)) {
            parts(channel).filterNot(active::containsKey).forEach(::remove)
        }
        pruneExpired()
    }

    @Synchronized
    fun pruneExpired() = PartialChannel.entries.forEach(::prune)

    inner class Lease internal constructor(
        internal val part: File, internal val file: ResumeFile, val offset: Long, private val retainCheckpoint: Boolean,
    ) : Closeable {
        internal var discarded = false
        private var lastCheckpoint = offset

        /** Only the owning operation opens/reads/appends. The store releases this lease after the stream closes. */
        fun openInputStream() = part.inputStream()

        fun append(): OutputStream {
            if (part.length() != offset) throw IOException("Partial file changed")
            return FileOutputStream(part, true)
        }

        fun discard() = synchronized(this@PartialTransferStore) { discarded = true }

        /** Streams write straight to a file. Checkpoint periodically as well as on a clean interruption. */
        fun checkpoint(length: Long) {
            if (!retainCheckpoint || length - lastCheckpoint < CHECKPOINT_BYTES) return
            synchronized(this@PartialTransferStore) {
                if (!discarded && active[part] === this && writeCheckpoint(part, file, length)) lastCheckpoint = length
            }
        }

        override fun close() = synchronized(this@PartialTransferStore) {
            if (active[part] !== this) return@synchronized
            active.remove(part)
            val length = part.length()
            if (!retainCheckpoint || discarded || length !in 1..file.size) remove(part)
            else if (length != offset && !writeCheckpoint(part, file, length) && metadata(part) == null) remove(part)
        }
    }

    private fun writeCheckpoint(part: File, file: ResumeFile, length: Long): Boolean {
        // An earlier complete sidecar survives a process crash; any uncheckpointed suffix is truncated.
        val staging = sidecar(part, ".new")
        return try {
            staging.writeText("$length\n${file.sha256}\n${now()}\n")
            staging.renameTo(sidecar(part))
        } catch (_: IOException) {
            false
        } finally {
            deletePrivateMedia(staging)
        }
    }

    private fun path(channel: PartialChannel, scope: String, index: Int, file: ResumeFile) = root.resolve(channel.directory).resolve(
        resumeIdentity(scope, index.toString(), file.name, file.mimeType, file.size.toString(), file.sha256, file.relativePath.orEmpty()) + ".part",
    )

    private fun parts(channel: PartialChannel) = root.resolve(channel.directory).listFiles().orEmpty().filter { it.extension == "part" }

    private fun prune(channel: PartialChannel) {
        val files = root.resolve(channel.directory).listFiles().orEmpty()
        for (file in files) {
            val part = file.parentFile?.resolve(file.name.substringBefore('.') + ".part") ?: continue
            if (part in active) continue
            when (file.extension) {
                "part" -> if (metadata(file) == null) remove(file)
                "meta" -> if (!part.isFile) deletePrivateMedia(file)
                "new" -> deletePrivateMedia(file)
            }
        }
    }

    private fun checkpoint(part: File, file: ResumeFile): Long {
        val info = metadata(part) ?: return 0
        if (info.hash != file.sha256 || info.offset !in 1..file.size) return 0
        return minOf(info.offset, part.length())
    }

    private fun metadata(part: File): Metadata? {
        val sidecar = sidecar(part)
        if (!part.isFile || sidecar.length() !in 1..128) return null
        return try {
            val lines = sidecar.readLines()
            if (lines.size != 3) return null
            val offset = lines[0].toLongOrNull()?.takeIf { it in 1..maxBytes } ?: return null
            val hash = lines[1].takeIf(::isSha256) ?: return null
            val updated = lines[2].toLongOrNull() ?: return null
            if (updated > now() || now() - updated >= PARTIAL_LIFETIME_MS) null else Metadata(offset, hash)
        } catch (_: IOException) { null }
    }

    private fun sidecar(part: File, suffix: String = ".meta") = checkNotNull(part.parentFile).resolve(part.nameWithoutExtension + suffix)

    private fun remove(part: File) {
        deletePrivateMedia(part)
        deletePrivateMedia(sidecar(part))
        deletePrivateMedia(sidecar(part, ".new"))
    }

    private data class Metadata(val offset: Long, val hash: String)

    private companion object { const val CHECKPOINT_BYTES = 4 * 1024 * 1024L }
}
