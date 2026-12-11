package com.sharely.share.server

import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.StagedFile
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpHeaders
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class KtorFileServerTest {
    @Test
    fun servesBundledDashboardAndKeepsClipboardDirectionsSeparate() = runBlocking {
        val queue = LocalFileQueue().apply {
            stage(listOf(StagedFile("content://local/1", "holiday.jpg", 2048, "image/jpeg")))
            assertTrue(publish(state.value.files.map(StagedFile::id)))
        }
        val clipboard = ClipboardRepository { 123L }.apply {
            sendToBrowser("From the phone ✓")
        }
        val policy = AtomicReference(PinPolicy("0123", 1))
        val assetsDir = listOf(File("src/main/assets/web"), File("app/src/main/assets/web")).first(File::isDirectory)
        val assets = DashboardAssets.load { assetsDir.resolve(it).readBytes() }
        val storage = MemoryTransferStorage()
        fun serverAt(port: Int) = KtorFileServer(
            LOOPBACK, port, assets, queue, clipboard, PairingGate(policySource = policy::get), storage, TransferProgress(),
            deviceName = "Test Phone",
        )
        val server = serverAt(0)
        val port: Int
        try {
            port = server.start()
            val url = "http://$LOOPBACK:$port"
            val page = request(url, "/")
            assertEquals(200, page.code)
            assertTrue(page.body.contains("<title>ShareLy"))
            assertTrue(page.body.contains("rel=\"icon\" type=\"image/png\" href=\"logo_sly.png\""))
            assertTrue(page.body.contains("role=\"dialog\" aria-modal=\"true\""))
            assertTrue(page.body.contains("id=\"workspace\" class=\"portal-grid\" hidden"))
            assertEquals("no-store", page.headers.firstValue("Cache-Control").orElse(null))
            assertTrue(page.headers.firstValue("Content-Security-Policy").orElse("").contains("font-src 'self'"))
            val stylesheet = request(url, "/style.css")
            assertEquals(200, stylesheet.code)
            assertTrue(stylesheet.headers.firstValue("Content-Type").orElse("").startsWith("text/css"))
            val logo = client.send(
                HttpRequest.newBuilder(URI.create("$url/logo_sly.png")).timeout(Duration.ofSeconds(4)).build(),
                HttpResponse.BodyHandlers.ofByteArray(),
            )
            assertEquals(200, logo.statusCode())
            assertEquals("image/png", logo.headers().firstValue("Content-Type").orElse(null))
            assertArrayEquals(assetsDir.resolve("logo_sly.png").readBytes(), logo.body())
            val font = request(url, "/fonts/syne-bold.woff2")
            assertEquals(200, font.code)
            assertEquals("font/woff2", font.headers.firstValue("Content-Type").orElse(null))
            assertTrue(font.body.startsWith("wOF2"))
            assertTrue(request(url, "/app.js").body.contains("/api/clipboard"))
            assertEquals(404, request(url, "/not-present.html").code)
            val status = request(url, "/api/status")
            assertEquals("true", status.field("pinRequired"))
            assertEquals("Test Phone", status.field("deviceName"))
            assertEquals(401, request(url, "/api/files").code)
            assertEquals(401, request(url, "/api/clipboard").code)
            assertEquals(401, request(url, "/api/download-zip").code)
            assertEquals(401, request(url, "/api/upload", body = "{}", origin = url).code)
            assertEquals(401, request(url, "/api/auth", body = """{"pin":"1234"}""", origin = url).code)
            assertEquals(401, request(url, "/api/pin", body = """{"pin":"1234"}""", origin = url).code)

            val auth = request(url, "/api/auth", body = """{"pin":"0123"}""", origin = url)
            assertEquals(200, auth.code)
            val token = auth.field("token")
            assertEquals(401, request(url, "/api/files?token=$token").code)
            assertEquals(401, request(url, "/api/clipboard?token=$token").code)
            assertEquals(401, request(url, "/api/clipboard?token=$token", body = """{"text":"denied"}""", origin = url).code)
            val files = request(url, "/api/files", token)
            val file = Json.parseToJsonElement(files.body).jsonArray.single().jsonObject
            assertEquals("holiday.jpg", file.getValue("name").jsonPrimitive.content)
            assertEquals("2048", file.getValue("size").jsonPrimitive.content)
            assertFalse(files.body.contains("content://"))
            assertEquals("From the phone ✓", request(url, "/api/clipboard", token).field("text"))
            assertEquals("123", request(url, "/api/clipboard", token).field("timestamp"))
            assertEquals(204, request(url, "/api/clipboard", token, """{"text":"From the browser"}""", url).code)
            assertEquals("From the browser", clipboard.messages.value.browserToPhoneText?.text)
            assertEquals(123L, clipboard.messages.value.browserToPhoneText?.timestamp)
            assertEquals("From the phone ✓", clipboard.messages.value.phoneToBrowserText?.text)

            assertEquals(400, request(url, "/api/clipboard", token, """{"text":"   "}""", url).code)
            assertEquals(400, request(url, "/api/clipboard", token, """{"text":123}""", url).code)
            assertEquals(413, request(url, "/api/clipboard", token, """{"text":"${"a".repeat(33_000)}"}""", url).code)
            assertEquals(403, request(url, "/api/clipboard", token, origin = "http://localhost:$port").code)
            assertEquals(415, request(url, "/api/upload", token, "{}", url).code)

            policy.set(PinPolicy("4567", 2))
            assertEquals(401, request(url, "/api/clipboard", token).code)
            val nextToken = request(url, "/api/pin", body = """{"pin":"4567"}""", origin = url).field("token")
            assertNotEquals(token, nextToken)
            assertEquals(200, request(url, "/api/files", nextToken).code)
            policy.set(PinPolicy(null, 3))
            assertEquals("false", request(url, "/api/status").field("pinRequired"))
            assertEquals(200, request(url, "/api/clipboard").code)
        } finally {
            server.stop()
        }

        clipboard.clear()
        val restarted = serverAt(port)
        try {
            assertEquals(port, restarted.start())
            assertEquals("", request("http://$LOOPBACK:$port", "/api/clipboard").field("text"))
        } finally {
            restarted.stop()
        }
    }

    @Test
    fun openingAndPollingThePortalRefreshesLocalIdleTimeWithoutChangingPinEnforcement() = runBlocking {
        val now = AtomicLong()
        val activity = LocalIdleTracker(now::get)
        val pairing = PairingGate(policySource = { PinPolicy("0123", 1) })
        val server = KtorFileServer(
            LOOPBACK, 0, DashboardAssets.load { ByteArray(0) }, LocalFileQueue(), ClipboardRepository(),
            pairing, MemoryTransferStorage(), TransferProgress(), idleActivity = activity,
        )
        try {
            val url = "http://$LOOPBACK:${server.start()}"
            val token = (pairing.pair("0123") as PairingResult.Paired).token
            val minute = 60_000L
            now.addAndGet(14 * minute)
            assertEquals(200, request(url, "/").code)
            now.addAndGet(14 * minute)
            assertFalse(activity.stopIfIdle(15))
            assertEquals(200, request(url, "/api/status").code)
            now.addAndGet(14 * minute)
            assertFalse(activity.stopIfIdle(15))
            assertEquals(200, request(url, "/api/files", token).code)
            now.addAndGet(14 * minute)
            assertFalse(activity.stopIfIdle(15))
            assertEquals(401, request(url, "/api/files").code)
            now.addAndGet(minute)
            assertTrue(activity.stopIfIdle(15))
            assertEquals(503, request(url, "/api/files", token).code)
            assertEquals(401, request(url, "/api/files").code)
        } finally {
            server.stop()
        }
    }

    @Test
    fun portCandidatesTryTheSavedPortThenEachFallbackOnce() {
        val fallback = (8081..8090).toList()
        assertEquals(listOf(8080) + fallback, KtorFileServer.candidatePorts(8080))
        assertEquals(listOf(8085) + fallback.filterNot { it == 8085 }, KtorFileServer.candidatePorts(8085))
        assertEquals(listOf(65535) + fallback, KtorFileServer.candidatePorts(65535))
    }

    @Test
    fun bindsAndReportsFallbackWhenPreferredPortIsOccupied() = runBlocking {
        val assets = DashboardAssets.load { ByteArray(0) }
        fun serverAt(port: Int) = KtorFileServer(
            LOOPBACK, port, assets, LocalFileQueue(), ClipboardRepository(),
            PairingGate(policySource = { PinPolicy(null, 0) }), MemoryTransferStorage(), TransferProgress(),
        )
        val occupied = serverAt(0)
        try {
            val preferred = occupied.start()
            val attempts = mutableListOf<Int>()
            // Use a free port chosen by the OS so this test cannot collide with other programs using 8081–8090.
            val binding = checkNotNull(KtorFileServer.startFirstAvailable(listOf(preferred, 0)) { port ->
                attempts.add(port)
                serverAt(port)
            })
            try {
                assertEquals(listOf(preferred, 0), attempts)
                assertTrue(binding.port > 0 && binding.port != preferred)
                assertEquals(200, request("http://$LOOPBACK:${binding.port}", "/api/status").code)
            } finally {
                binding.server.stop()
            }
        } finally {
            occupied.stop()
        }
    }

    private fun request(url: String, path: String, token: String? = null, body: String? = null, origin: String? = null): Reply {
        val request = HttpRequest.newBuilder(URI.create("$url$path")).timeout(Duration.ofSeconds(4)).apply {
            if (token != null) header(AUTH_TOKEN_HEADER, token)
            if (origin != null) header("Origin", origin)
            if (body != null) {
                header("Content-Type", "application/json")
                POST(HttpRequest.BodyPublishers.ofString(body))
            }
        }
        val response = client.send(request.build(), HttpResponse.BodyHandlers.ofString())
        return Reply(response.statusCode(), response.body(), response.headers())
    }

    private data class Reply(val code: Int, val body: String, val headers: HttpHeaders) {
        fun field(name: String) = Json.parseToJsonElement(body).jsonObject.getValue(name).jsonPrimitive.content
    }

    private companion object {
        const val LOOPBACK = "127.0.0.1"
        val client: HttpClient = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(4)).build()
    }
}
