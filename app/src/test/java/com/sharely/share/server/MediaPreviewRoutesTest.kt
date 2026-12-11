package com.sharely.share.server

import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.StagedFile
import java.io.ByteArrayInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MediaPreviewRoutesTest {
    @Test
    fun streamsExact206SlicesAndKeepsPreviewAuthAndPublicationSeparateFromDrafts() = runBlocking {
        val body = ByteArray(TRANSFER_BUFFER_SIZE * 6 + 17) { (it % 251).toByte() }
        // Simulate a provider which does not report length.
        val video = StagedFile("content://local/movie", "café.mp4", null, "video/mp4")
        val queue = LocalFileQueue().apply { stage(listOf(video)) }
        val storage = MemoryTransferStorage().apply { contents[video.id] = body }
        val policy = AtomicReference(PinPolicy("0246", 1))
        val pairing = PairingGate(policySource = policy::get)
        val server = server(queue, pairing, storage)
        try {
            val url = "http://127.0.0.1:${server.start()}"
            val route = "$PREVIEW_PATH/${video.id}"
            val token = (pairing.pair("0246") as PairingResult.Paired).token
            val authorized = "$route?token=$token"
            assertEquals(401, request(url, route, "bytes=0-1").statusCode())
            assertEquals(404, request(url, authorized, "bytes=0-1").statusCode())
            assertTrue(storage.opens.isEmpty())
            assertTrue(queue.publish(listOf(video.id)))

            val first = TRANSFER_BUFFER_SIZE + 11
            val last = TRANSFER_BUFFER_SIZE * 4 + 3
            val partial = request(url, authorized, "bytes=$first-$last")
            assertEquals(206, partial.statusCode())
            assertEquals("video/mp4", partial.header("Content-Type"))
            assertEquals("bytes", partial.header("Accept-Ranges"))
            assertEquals("bytes $first-$last/${body.size}", partial.header("Content-Range"))
            assertEquals((last - first + 1).toString(), partial.header("Content-Length"))
            assertTrue(partial.header("Content-Disposition")!!.let { it.startsWith("inline;") && "caf%C3%A9.mp4" in it })
            assertTrue(partial.header("Content-Security-Policy")!!.endsWith("; sandbox"))
            assertEquals("no-store", partial.header("Cache-Control"))
            assertArrayEquals(body.copyOfRange(first, last + 1), partial.body())

            val suffix = request(url, authorized, "bytes=-7")
            assertEquals(206, suffix.statusCode())
            assertArrayEquals(body.takeLast(7).toByteArray(), suffix.body())
            val invalid = request(url, authorized, "bytes=${body.size}-")
            assertEquals(416, invalid.statusCode())
            assertEquals("bytes */${body.size}", invalid.header("Content-Range"))
            val full = request(url, authorized, "bytes=0-1", ifRange = "\"stale-validator\"")
            assertEquals(200, full.statusCode())
            assertArrayEquals(body, full.body())

            queue.remove(video.id)
            assertEquals(404, request(url, authorized, "bytes=0-1").statusCode())
            policy.set(PinPolicy("9999", 2))
            assertEquals(401, request(url, authorized, "bytes=0-1").statusCode())
        } finally {
            server.stop()
        }
    }

    @Test
    fun imageThumbnailsUsePrivateCachingAndRequireAValidPinAndLiveId() = runBlocking {
        val image = StagedFile("content://camera/photo", "photo.png", 2, "image/png")
        val pdf = StagedFile("content://docs/pdf", "file.pdf", 8, "application/pdf")
        val queue = LocalFileQueue().apply {
            stage(listOf(image, pdf))
            publish(listOf(image.id, pdf.id))
        }
        val data = byteArrayOf(1, 2) // Fake encoded thumbnail. Bitmap sizing is covered separately on the JVM.
        val storage = object : TransferStorage by MemoryTransferStorage() {
            override fun makeThumbnail(file: StagedFile): ByteArray {
                assertEquals(image, file)
                return data
            }
        }
        val pairing = PairingGate(policySource = { PinPolicy("0246", 1) })
        val server = server(queue, pairing, storage)
        try {
            val url = "http://127.0.0.1:${server.start()}"
            val token = (pairing.pair("0246") as PairingResult.Paired).token
            val path = "$THUMBNAIL_PATH/${image.id}"
            assertEquals(401, request(url, path).statusCode())
            assertEquals(415, request(url, "$THUMBNAIL_PATH/${pdf.id}?token=$token").statusCode())
            val jpeg = request(url, "$path?token=$token")
            assertEquals(200, jpeg.statusCode())
            assertEquals("image/jpeg", jpeg.header("Content-Type"))
            assertEquals(listOf("private, max-age=300"), jpeg.headers().allValues("Cache-Control"))
            assertArrayEquals(data, jpeg.body())
            queue.unpublish()
            val removed = request(url, "$path?token=$token")
            assertEquals(404, removed.statusCode())
            assertEquals("no-store", removed.header("Cache-Control"))
        } finally {
            server.stop()
        }
    }

    @Test
    fun idleStopCannotInterruptAnInFlightRangePreview() = runBlocking {
        val now = AtomicLong()
        val activity = LocalIdleTracker(now::get)
        val video = StagedFile("content://local/video", "video.mp4", 3L, "video/mp4")
        val queue = LocalFileQueue().apply { stage(listOf(video)); publish(listOf(video.id)) }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val storage = object : TransferStorage by MemoryTransferStorage() {
            override fun openDownload(file: StagedFile) = object : ByteArrayInputStream(byteArrayOf(1, 2, 3)) {
                override fun read(bytes: ByteArray, off: Int, len: Int): Int {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    return super.read(bytes, off, len)
                }
            }
        }
        val server = server(queue, PairingGate(policySource = { PinPolicy(null, 0) }), storage, activity)
        try {
            val url = "http://127.0.0.1:${server.start()}"
            val response = async(Dispatchers.IO) { request(url, "$PREVIEW_PATH/${video.id}", "bytes=1-2") }
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                now.set(60 * 60_000L)
                assertFalse(activity.stopIfIdle(15))
            } finally {
                release.countDown()
            }
            val reply = response.await()
            assertEquals(206, reply.statusCode())
            assertArrayEquals(byteArrayOf(2, 3), reply.body())
        } finally {
            server.stop()
        }
    }

    private fun server(
        queue: LocalFileQueue, pairing: PairingGate, storage: TransferStorage, idleActivity: LocalIdleTracker = LocalIdleTracker(),
    ) = KtorFileServer(
        "127.0.0.1", 0, DashboardAssets.load { ByteArray(0) }, queue, ClipboardRepository(), pairing, storage, TransferProgress(),
        idleActivity = idleActivity,
    )

    private fun request(url: String, path: String, range: String? = null, ifRange: String? = null): HttpResponse<ByteArray> {
        val request = HttpRequest.newBuilder(URI.create("$url$path")).timeout(Duration.ofSeconds(5)).apply {
            if (range != null) header("Range", range)
            if (ifRange != null) header("If-Range", ifRange)
        }.build()
        return client.send(request, HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun HttpResponse<*>.header(name: String) = headers().firstValue(name).orElse(null)

    private companion object {
        val client: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    }
}
