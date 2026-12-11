package com.sharely.share.server

import com.sharely.share.data.IncomingFileSaver
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSaveOptions
import com.sharely.share.data.SettingsManager
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.LocalFileQueue
import com.sharely.share.data.repository.PartialTransferStore
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.nearby.NearbyPairing
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.application.serverConfig
import io.ktor.server.cio.CIO
import io.ktor.server.engine.applicationEnvironment
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.ApplicationSendPipeline
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.utils.io.readRemaining
import java.net.BindException
import java.util.logging.Logger
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Serves the bundled dashboard and shares only files confirmed by the phone. */
internal class KtorFileServer(
    private val host: String,
    requestedPort: Int,
    assets: DashboardAssets,
    queue: LocalFileQueue,
    clipboard: ClipboardRepository,
    val pairing: PairingGate,
    storage: TransferStorage,
    transfers: TransferProgress,
    historyDao: TransferDao? = null,
    browsers: BrowserPresence = BrowserPresence(),
    deviceName: String? = null,
    incoming: PendingIncomingRepository.Session? = null,
    autoSaveIncoming: () -> Boolean = { true },
    onIncoming: (IncomingReceipt) -> Unit = {},
    nearby: NearbyPairing? = null,
    nearbyAllowsRemote: (String) -> Boolean = { false },
    incomingSaver: IncomingFileSaver = IncomingFileSaver(storage),
    incomingSaveOptions: () -> IncomingSaveOptions = { IncomingSaveOptions() },
    privateMedia: PrivateMediaStore.Session? = null,
    partialTransfers: PartialTransferStore? = null,
    idleActivity: LocalIdleTracker = LocalIdleTracker(),
) {
    private val viewOnce = ViewOnceGate(queue, pairing)
    private val resume = partialTransfers?.let { LanResumeUploads(it) }
    private val engineJob = SupervisorJob()
    private val engineErrors = CoroutineExceptionHandler { _, error ->
        if (!error.isBindFailure()) logger.warning("LAN engine stopped: ${error.javaClass.simpleName}")
    }
    private val engine = embeddedServer(CIO, serverConfig(applicationEnvironment()) {
        parentCoroutineContext = engineJob + engineErrors
        developmentMode = false
        watchPaths = emptyList()
        module {
            install(ContentNegotiation) { json() }
            sendPipeline.intercept(ApplicationSendPipeline.Before) {
                val response = context.response
                if (!response.headers.contains(HttpHeaders.CacheControl)) response.header(HttpHeaders.CacheControl, "no-store")
                if (!response.headers.contains("Content-Security-Policy")) response.header("Content-Security-Policy", CONTENT_POLICY)
            }
            intercept(ApplicationCallPipeline.Setup) {
                val authority = "$host:${call.request.local.localPort}"
                call.response.header("X-Content-Type-Options", "nosniff")
                call.response.header("Referrer-Policy", "no-referrer")
                if (!call.isForAddress(authority)) {
                    call.respond(HttpStatusCode.Forbidden)
                    finish()
                }
            }
            routing {
                for (asset in assets.entries) {
                    get(asset.route) {
                        if (asset.route == "/" && !call.noteLocalActivity(idleActivity)) return@get
                        call.respondBytes(asset.bytes, asset.type)
                    }
                }
                get("/api/status") {
                    if (!call.noteLocalActivity(idleActivity)) return@get
                    call.respond(buildJsonObject {
                        put("pinRequired", pairing.requiresPin())
                        if (deviceName != null) put("deviceName", deviceName)
                    })
                }
                for (path in listOf("/api/auth", "/api/pin")) {
                    post(path) {
                        val pin = call.readStringField("pin", maxBytes = 256) ?: return@post
                        when (val result = pairing.pair(pin)) {
                            is PairingResult.Paired -> {
                                if (!call.noteLocalActivity(idleActivity)) return@post
                                result.token?.let { call.setAttachmentCookies(it) }
                                call.respond(buildJsonObject { put("token", result.token) })
                            }
                            PairingResult.Invalid -> call.respondUnauthorized()
                            PairingResult.Throttled -> {
                                call.response.header(HttpHeaders.RetryAfter, PairingGate.RETRY_SECONDS.toString())
                                call.respond(HttpStatusCode.TooManyRequests)
                            }
                        }
                    }
                }
                get("/api/files") {
                    val pinRevision = browsers.currentRevision()
                    if (!call.authorize(pairing)) return@get
                    if (!call.noteLocalActivity(idleActivity)) return@get
                    call.noteBrowser(browsers, pinRevision)
                    val downloads = transfers.active.value.count { it.direction == TransferDirection.DOWNLOAD && !it.nearby }
                    call.response.header(DOWNLOAD_COUNT_HEADER, downloads.toString())
                    val publication = queue.state.value
                    call.respond(buildJsonArray {
                        publication.publishedFiles.forEach { file ->
                            addJsonObject {
                                put("id", file.id)
                                put("name", file.name)
                                put("size", file.size)
                                put("mimeType", file.mimeType)
                                if (publication.hasProtectedPublication) {
                                    put("viewOnce", true)
                                    put("viewState", viewOnce.state(file.id))
                                }
                                safeRelativeDirectory(file.relativePath)?.let { put("relativePath", it) }
                            }
                        }
                    })
                }
                fileTransfers(
                    queue, storage, pairing, transfers, historyDao, browsers, incoming, autoSaveIncoming, onIncoming,
                    nearby, nearbyAllowsRemote, incomingSaver, incomingSaveOptions, privateMedia, resume, idleActivity,
                )
                mediaPreviews(queue, storage, pairing, viewOnce, privateMedia, idleActivity)
                viewOnceRoutes(queue, pairing, viewOnce, idleActivity)
                get(VOICE_NOTES_PATH) {
                    if (!call.authorize(pairing)) return@get
                    if (!call.noteLocalActivity(idleActivity)) return@get
                    call.respond(buildJsonArray {
                        privateMedia?.browserVoices()?.forEach { note -> addJsonObject { put("id", note.id) } }
                    })
                }
                get("/api/clipboard") {
                    if (!call.authorize(pairing)) return@get
                    if (!call.noteLocalActivity(idleActivity)) return@get
                    val message = clipboard.messages.value.phoneToBrowserText
                    call.respond(buildJsonObject {
                        put("text", message?.text.orEmpty())
                        put("timestamp", message?.timestamp)
                    })
                }
                post("/api/clipboard") {
                    if (!call.authorize(pairing)) return@post
                    val text = call.readStringField("text", maxBytes = 32_768) ?: return@post
                    if (!call.authorize(pairing)) return@post // The PIN can change while the body is arriving.
                    if (!call.noteLocalActivity(idleActivity)) return@post
                    if (!clipboard.receiveFromBrowser(text)) {
                        call.respond(HttpStatusCode.BadRequest)
                        return@post
                    }
                    call.respond(HttpStatusCode.NoContent)
                }
            }
        }
    }) {
        connector {
            host = this@KtorFileServer.host
            port = requestedPort
        }
        connectionIdleTimeoutSeconds = 15
        reuseAddress = true
    }

    /** Returns the bound port, including when the OS chose one for a loopback test. */
    suspend fun start(): Int = engine.startSuspend().engine.resolvedConnectors().single().port

    suspend fun stop() = withContext(NonCancellable) {
        pairing.close()
        try {
            // Revoke browser uploads before the HTTP shutdown grace period.
            withContext(Dispatchers.IO) { resume?.close() }
        } finally {
            try {
                engine.stopSuspend(gracePeriodMillis = 150, timeoutMillis = 1_000)
            } finally {
                engineJob.cancel()
                // Let route finally blocks close streams and release their leases, without waiting indefinitely on a provider.
                withTimeoutOrNull(1_000) { engineJob.join() }
            }
        }
    }

    data class Binding(val server: KtorFileServer, val port: Int)

    companion object {
        private val logger: Logger = Logger.getLogger(KtorFileServer::class.java.name)
        private const val CONTENT_POLICY = "default-src 'none'; script-src 'self'; style-src 'self'; " +
            "font-src 'self'; img-src 'self' blob:; media-src 'self'; frame-src 'self'; connect-src 'self'; worker-src 'self'; " +
            "base-uri 'none'; frame-ancestors 'none'; form-action 'self'"

        /** Tries the selected port first, then automatically falls back to 8081..8090 if busy. */
        fun candidatePorts(preferredPort: Int): List<Int> = buildList {
            add(preferredPort)
            for (fallback in SettingsManager.FALLBACK_PORT_START..SettingsManager.FALLBACK_PORT_END) {
                if (fallback != preferredPort) add(fallback)
            }
        }

        suspend fun startFirstAvailable(ports: List<Int>, create: (Int) -> KtorFileServer): Binding? {
            for (port in ports) {
                val candidate = create(port)
                val boundPort = try {
                    candidate.start()
                } catch (error: Throwable) {
                    try {
                        candidate.stop()
                    } catch (cleanup: Throwable) {
                        error.addSuppressed(cleanup)
                        throw error
                    }
                    if (error.isBindFailure()) continue
                    throw error
                }
                return Binding(candidate, boundPort)
            }
            return null
        }
    }
}

internal class DashboardAssets private constructor(val entries: List<DashboardAsset>) {
    companion object {
        fun load(read: (String) -> ByteArray) = DashboardAssets(buildList {
            add(DashboardAsset("/", ContentType.Text.Html.withParameter("charset", "utf-8"), read("index.html")))
            add(DashboardAsset("/style.css", ContentType.Text.CSS, read("style.css")))
            add(DashboardAsset("/app.js", ContentType.Application.JavaScript, read("app.js")))
            add(DashboardAsset("/upload-hash.js", ContentType.Application.JavaScript, read("upload-hash.js")))
            add(DashboardAsset("/logo_sly.png", ContentType.Image.PNG, read("logo_sly.png")))
            for (font in listOf("syne-bold", "jakarta-regular", "jakarta-semibold", "jetbrains-mono-medium")) {
                val path = "fonts/$font.woff2"
                add(DashboardAsset("/$path", ContentType("font", "woff2"), read(path)))
            }
        })
    }
}

internal data class DashboardAsset(val route: String, val type: ContentType, val bytes: ByteArray)

private fun Throwable.isBindFailure(): Boolean = generateSequence(this, Throwable::cause)
    .take(10).any { it is BindException }

private fun ApplicationCall.isForAddress(authority: String): Boolean {
    if (request.headers.getAll(HttpHeaders.Host)?.singleOrNull() != authority) return false
    val origin = request.headers.getAll(HttpHeaders.Origin) ?: return true
    return origin.singleOrNull() == "http://$authority"
}

internal const val AUTH_TOKEN_HEADER = "X-Auth-Token"
private const val DOWNLOAD_COOKIE = "smartshare_attachment"

internal suspend fun ApplicationCall.noteLocalActivity(activity: LocalIdleTracker): Boolean {
    if (activity.recordActivity()) return true
    respond(HttpStatusCode.ServiceUnavailable) // The session has committed to stopping.
    return false
}

internal suspend inline fun <T> ApplicationCall.withLocalTransfer(activity: LocalIdleTracker, block: () -> T): T? {
    val transfer = activity.beginTransfer()
    if (transfer == null) {
        respond(HttpStatusCode.ServiceUnavailable)
        return null
    }
    return transfer.use { block() }
}

internal fun ApplicationCall.noteBrowser(browsers: BrowserPresence, revision: Long) = browsers.note(
    request.headers.getAll(BrowserPresence.TAB_HEADER)?.singleOrNull(), request.headers[HttpHeaders.UserAgent], revision,
)

private fun ApplicationCall.setAttachmentCookies(token: String) {
    for (path in listOf(DOWNLOAD_PATH, ZIP_PATH)) {
        response.cookies.append(
            DOWNLOAD_COOKIE, token, path = path, httpOnly = true, extensions = mapOf("SameSite" to "Strict"),
        )
    }
}

internal fun ApplicationCall.pairingToken(attachment: Boolean): String? {
    request.headers.getAll(AUTH_TOKEN_HEADER)?.let { return it.singleOrNull()?.trim() }
    request.headers.getAll(HttpHeaders.Authorization)?.let { values ->
        return values.singleOrNull()?.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(7)?.trim()
    }
    if (!attachment) return null
    // Native attachment links stream to disk without a scripted request or custom headers.
    request.queryParameters.getAll("token")?.let { return it.singleOrNull() }
    val source = request.headers["Sec-Fetch-Site"]
    return if (source == null || source == "same-origin" || source == "none") request.cookies[DOWNLOAD_COOKIE] else null
}

internal suspend fun ApplicationCall.authorize(pairing: PairingGate, attachment: Boolean = false): Boolean {
    if (pairing.allows(pairingToken(attachment))) return true
    respondUnauthorized()
    return false
}

internal suspend fun ApplicationCall.respondUnauthorized() {
    response.header(HttpHeaders.WWWAuthenticate, "SmartShare realm=\"ShareLy\"")
    respond(HttpStatusCode.Unauthorized)
}

private suspend fun ApplicationCall.readStringField(name: String, maxBytes: Long): String? {
    val json = readJsonObject(maxBytes) ?: return null
    val field = (json[name] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
    if (field == null) respond(HttpStatusCode.BadRequest)
    return field
}

internal suspend fun ApplicationCall.readJsonObject(maxBytes: Long): JsonObject? {
    if (!request.contentType().match(ContentType.Application.Json)) {
        respond(HttpStatusCode.UnsupportedMediaType)
        return null
    }
    val length = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
    if (length != null && length > maxBytes) {
        respond(HttpStatusCode.PayloadTooLarge)
        return null
    }
    val bytes = withTimeoutOrNull(3_000L) {
        receiveChannel().readRemaining(maxBytes + 1).use { it.readByteArray() }
    }
    if (bytes == null) {
        respond(HttpStatusCode.RequestTimeout)
        return null
    }
    if (bytes.size > maxBytes) {
        respond(HttpStatusCode.PayloadTooLarge)
        return null
    }
    val json = try {
        Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }
    if (json == null) respond(HttpStatusCode.BadRequest)
    return json
}
