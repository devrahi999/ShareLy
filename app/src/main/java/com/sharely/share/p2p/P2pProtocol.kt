package com.sharely.share.p2p

import com.sharely.share.data.ShareMode
import com.sharely.share.data.acceptsPrivateBatch
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.finishSha256
import com.sharely.share.data.repository.isSha256
import com.sharely.share.server.MAX_RELATIVE_PATH_BYTES
import com.sharely.share.server.safeRelativeDirectory
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal object P2pProtocol {
    const val CHANNEL_LABEL = "sharely-p2p-v1"
    const val CHUNK_BYTES = 64 * 1024
    const val MAX_BUFFERED_BYTES = 4L * 1024 * 1024
    const val MAX_TOTAL_BYTES = 8L * 1024 * 1024 * 1024
    const val MAX_CONTROL_BYTES = 4 * 1024
    const val STALL_MILLIS = 75_000L
    const val PREPARATION_MILLIS = 15 * 60 * 1000L

    sealed interface Control {
        data class Manifest(
            val senderDevice: String, val fileCount: Int, val totalBytes: Long, val mode: ShareMode = ShareMode.FILES,
            val resumeSenderId: String? = null,
        ) : Control
        data object ResumeReady : Control
        data class FileStart(
            val index: Int, val name: String, val size: Long, val mimeType: String, val sha256: String, val relativePath: String? = null,
        ) : Control
        data class FileEnd(val index: Int, val sha256: String) : Control
        data class FileResumeOffset(val index: Int, val offset: Long) : Control
        // Reverse direction only. Limit application bytes in flight even if SCTP is faster than disk.
        data class WindowAck(val index: Int, val receivedBytes: Long) : Control
        data object SessionComplete : Control
    }

    data class Frame(val bytes: ByteArray, val binary: Boolean)

    fun encode(control: Control): Frame = Frame(buildJsonObject {
        when (control) {
            is Control.Manifest -> {
                put("type", when (control.mode) {
                    ShareMode.FILES -> "MANIFEST"
                    ShareMode.VIEW_ONCE -> "VIEW_ONCE"
                    ShareMode.VOICE_NOTE -> "VOICE_NOTE"
                })
                put("senderDevice", control.senderDevice)
                put("fileCount", control.fileCount)
                put("totalBytes", control.totalBytes)
                control.resumeSenderId?.let { put("resumeSenderId", it) }
            }
            Control.ResumeReady -> put("type", "RESUME_READY")
            is Control.FileStart -> {
                put("type", "FILE_START")
                put("index", control.index)
                put("name", control.name)
                put("size", control.size)
                put("mimeType", control.mimeType)
                put("sha256", control.sha256)
                safeRelativeDirectory(control.relativePath)?.let { put("relativePath", it) }
            }
            is Control.FileEnd -> {
                put("type", "FILE_END")
                put("index", control.index)
                put("sha256", control.sha256)
            }
            is Control.FileResumeOffset -> {
                put("type", "FILE_RESUME_OFFSET")
                put("index", control.index)
                put("offset", control.offset)
            }
            is Control.WindowAck -> {
                put("type", "WINDOW_ACK")
                put("index", control.index)
                put("receivedBytes", control.receivedBytes)
            }
            Control.SessionComplete -> put("type", "SESSION_COMPLETE")
        }
    }.toString().encodeToByteArray().also { protocolCheck(it.size in 1..MAX_CONTROL_BYTES) }, binary = false)

    fun decode(frame: Frame): Control {
        protocolCheck(!frame.binary && frame.bytes.size in 1..MAX_CONTROL_BYTES)
        val fields = try {
            Json.parseToJsonElement(frame.bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } catch (_: java.nio.charset.CharacterCodingException) {
            null
        } ?: invalidProtocol()

        return when (val type = fields.string("type", 24)) {
            "MANIFEST", "VIEW_ONCE", "VOICE_NOTE" -> Control.Manifest(
                fields.string("senderDevice", 160),
                fields.int("fileCount", 1..FileQueueRepository.MAX_FILES),
                fields.size("totalBytes"),
                when (type) {
                    "VIEW_ONCE" -> ShareMode.VIEW_ONCE
                    "VOICE_NOTE" -> ShareMode.VOICE_NOTE
                    else -> ShareMode.FILES
                },
                if ("resumeSenderId" in fields) fields.string("resumeSenderId", 128).also {
                    protocolCheck(type == "MANIFEST" && isOnlineUid(it))
                } else null,
            ).also { protocolCheck(it.mode == ShareMode.FILES || it.mode.acceptsPrivateBatch(it.fileCount, it.totalBytes)) }
            "RESUME_READY" -> Control.ResumeReady
            "FILE_START" -> Control.FileStart(
                fields.int("index", 0 until FileQueueRepository.MAX_FILES),
                fields.string("name", 512),
                fields.size("size"),
                fields.string("mimeType", 120),
                fields.hash(),
                if ("relativePath" in fields) safeRelativeDirectory(fields.string("relativePath", MAX_RELATIVE_PATH_BYTES)) else null,
            )
            "FILE_END" -> Control.FileEnd(fields.int("index", 0 until FileQueueRepository.MAX_FILES), fields.hash())
            "FILE_RESUME_OFFSET" -> Control.FileResumeOffset(
                fields.int("index", 0 until FileQueueRepository.MAX_FILES), fields.size("offset"),
            )
            "WINDOW_ACK" -> Control.WindowAck(
                fields.int("index", 0 until FileQueueRepository.MAX_FILES),
                fields.size("receivedBytes").also { protocolCheck(it > 0 && it % MAX_BUFFERED_BYTES == 0L) },
            )
            "SESSION_COMPLETE" -> Control.SessionComplete
            else -> invalidProtocol()
        }
    }

    private fun JsonObject.primitive(key: String) = this[key] as? JsonPrimitive ?: invalidProtocol()

    private fun JsonObject.string(key: String, maxLength: Int) = primitive(key).let {
        it.content.takeIf { value -> it.isString && value.length in 1..maxLength && value.isNotBlank() } ?: invalidProtocol()
    }

    private fun JsonObject.int(key: String, range: IntRange) = primitive(key).let {
        it.intOrNull?.takeIf { value -> !it.isString && value in range } ?: invalidProtocol()
    }

    private fun JsonObject.size(key: String) = primitive(key).let {
        it.longOrNull?.takeIf { value -> !it.isString && value in 0..MAX_TOTAL_BYTES } ?: invalidProtocol()
    }

    private fun JsonObject.hash() = string("sha256", 64).also { protocolCheck(isSha256(it)) }
}

internal fun protocolCheck(condition: Boolean) {
    if (!condition) invalidProtocol()
}

private fun invalidProtocol(): Nothing = throw P2pException("The other device sent an invalid transfer frame.")

internal fun sameSha256(first: String, second: String) = isSha256(first) && isSha256(second) &&
    MessageDigest.isEqual(first.encodeToByteArray(), second.encodeToByteArray())

/** The declared size, header hash, trailer hash and actual payload must all agree. */
internal class P2pFileVerifier(private val expectedBytes: Long, private val expectedHash: String) {
    private val digest = MessageDigest.getInstance("SHA-256")
    private var bytes = 0L

    init { protocolCheck(expectedBytes in 0..P2pProtocol.MAX_TOTAL_BYTES && isSha256(expectedHash)) }

    fun update(data: ByteArray, size: Int = data.size) {
        protocolCheck(size in 1..P2pProtocol.CHUNK_BYTES && size <= data.size && size <= expectedBytes - bytes)
        digest.update(data, 0, size)
        bytes += size
    }

    fun verify(trailerHash: String) = bytes == expectedBytes && sameSha256(expectedHash, trailerHash) &&
        sameSha256(expectedHash, digest.finishSha256())
}
