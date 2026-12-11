package com.sharely.share.nearby

import com.sharely.share.server.LanAddress
import com.sharely.share.server.FILE_ID_HEADER
import com.sharely.share.server.RESUME_OFFSET_HEADER
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

internal data class NearbyReply(val status: Int, val body: JsonObject?)

/** Direct HTTP to the already validated Wi-Fi address. No DNS, redirects, proxies, or app-wide cleartext opt-in. */
internal object NearbyHttp {
    suspend fun post(
        lan: LanAddress,
        peer: NearbyPeer,
        path: String,
        contentType: String,
        length: Long,
        responseTimeout: Int,
        pairToken: String? = null,
        fileId: String? = null,
        resumeOffset: Long? = null,
        write: suspend (OutputStream, () -> Unit) -> Unit,
    ): NearbyReply = coroutineScope {
        Socket(java.net.Proxy.NO_PROXY).use { socket ->
            val activity = AtomicLong(System.nanoTime())
            val awaitingReply = AtomicBoolean()
            val closer = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                try {
                    while (awaitingReply.get() || System.nanoTime() - activity.get() < STALL_NANOS) delay(1000L)
                    runCatching { socket.close() }
                    awaitCancellation()
                } finally {
                    // Closing from a separate thread also interrupts a stalled write or a canceled approval.
                    runCatching { socket.close() }
                }
            }
            try {
                withContext(Dispatchers.IO) {
                    lan.network?.bindSocket(socket)
                    socket.bind(InetSocketAddress(lan.host, 0))
                    socket.connect(InetSocketAddress(peer.address, peer.port), CONNECT_TIMEOUT)
                    socket.soTimeout = responseTimeout
                    val output = BufferedOutputStream(socket.getOutputStream(), 32 * 1024)
                    val input = BufferedInputStream(socket.getInputStream(), 4096)
                    fun touch() { activity.set(System.nanoTime()) }
                    try {
                        val authority = "${peer.address.hostAddress}:${peer.port}"
                        val headers = buildString {
                            append("POST $path HTTP/1.1\r\nHost: $authority\r\nConnection: close\r\n")
                            append("Content-Type: $contentType\r\nContent-Length: $length\r\nAccept: application/json\r\n")
                            if (pairToken != null) append("$PAIR_TOKEN_HEADER: $pairToken\r\n")
                            if (fileId != null) append("$FILE_ID_HEADER: $fileId\r\n")
                            if (resumeOffset != null) append("$RESUME_OFFSET_HEADER: $resumeOffset\r\n")
                            append("\r\n")
                        }
                        output.write(headers.encodeToByteArray())
                        touch()
                        write(output, ::touch)
                        output.flush()
                    } catch (error: IOException) {
                        currentCoroutineContext().ensureActive()
                        // A receiver may have replied with a rejection while this side was still writing.
                        socket.soTimeout = CONNECT_TIMEOUT
                        val reply = runCatching { input.readReply() }.getOrNull()
                        if (reply != null && reply.status >= 400) return@withContext reply
                        throw error
                    }
                    awaitingReply.set(true) // The socket's read timeout now handles the save/receipt phase.
                    touch()
                    input.readReply()
                }
            } catch (error: IOException) {
                currentCoroutineContext().ensureActive()
                throw error
            } finally {
                closer.cancel()
            }
        }
    }

    /** Nearby endpoints return fixed-length JSON. Never buffer an arbitrary peer response. */
    private fun BufferedInputStream.readReply(): NearbyReply {
        val statusLine = readLine()
        val status = statusLine.split(' ', limit = 3)
        if (status.firstOrNull() !in listOf("HTTP/1.1", "HTTP/1.0")) throw IOException("Invalid Nearby response")
        val code = status.getOrNull(1)?.toIntOrNull()?.takeIf { it in 200..599 } ?: throw IOException("Invalid Nearby status")
        if (code !in 200..299) return NearbyReply(code, null)
        var length: Int? = null
        for (index in 0 until 32) {
            val header = readLine()
            if (header.isEmpty()) {
                val count = length ?: throw IOException("Missing Nearby receipt length")
                val bytes = ByteArray(count)
                var offset = 0
                while (offset < bytes.size) {
                    val read = read(bytes, offset, bytes.size - offset)
                    if (read < 0) throw IOException("Incomplete Nearby receipt")
                    offset += read
                }
                val body = Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
                return NearbyReply(code, body)
            }
            if (header.substringBefore(':').equals("Content-Length", true)) {
                if (length != null) throw IOException("Duplicate Nearby receipt length")
                length = header.substringAfter(':', "").trim().toIntOrNull()?.takeIf { it in 1..2048 }
                    ?: throw IOException("Invalid Nearby receipt length")
            }
        }
        throw IOException("Too many Nearby response headers")
    }

    private fun BufferedInputStream.readLine(): String {
        val line = StringBuilder()
        while (line.length < 2048) {
            val byte = read()
            if (byte == 13 && read() == 10) return line.toString()
            if (byte == 9 || byte in 32..126) line.append(byte.toChar()) else throw IOException("Invalid Nearby response line")
        }
        throw IOException("Nearby response line too long")
    }

    private const val CONNECT_TIMEOUT = 5000
    private val STALL_NANOS = TimeUnit.SECONDS.toNanos(60)
}
