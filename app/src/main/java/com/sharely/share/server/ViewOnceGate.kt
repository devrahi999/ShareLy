package com.sharely.share.server

import com.sharely.share.data.repository.LocalFileQueue
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

internal const val VIEW_ONCE_PATH = "/api/view-once"

/** A claim belongs to one publication and one PIN authorization. Ranges reuse it, but never reopen it. */
internal class ViewOnceGate(
    private val queue: LocalFileQueue,
    private val pairing: PairingGate,
    private val nowNanos: () -> Long = System::nanoTime,
    private val idleNanos: Long = TimeUnit.SECONDS.toNanos(90L),
) {
    private data class Claim(val key: String, val token: String?, val revision: Long, var renewedAt: Long)
    // A null value marks a spent view. Once its publication is revoked, that ID can't come back.
    private val claims = HashMap<String, Claim?>()

    @Synchronized
    fun state(id: String): String = when {
        currentClaim(id) != null -> "open"
        id in claims -> "used"
        else -> "ready"
    }

    @Synchronized
    fun open(id: String, token: String?): String? {
        val revision = pairing.authorizedRevision(token) ?: return null
        val publication = queue.state.value
        claims.keys.removeAll { !publication.hasProtectedPublication || !publication.containsPublication(it) }
        if (!publication.hasProtectedPublication || !publication.containsPublication(id) || id in claims) return null
        return UUID.randomUUID().toString().also { claims[id] = Claim(it, token, revision, nowNanos()) }
    }

    @Synchronized
    fun allows(id: String, key: String?, token: String?): Boolean = matchingClaim(id, key, token) != null

    @Synchronized
    fun renew(id: String, key: String?, token: String?): Boolean {
        val claim = matchingClaim(id, key, token) ?: return false
        claim.renewedAt = nowNanos()
        return true
    }

    @Synchronized
    fun close(id: String, key: String?, token: String?): Boolean {
        if (matchingClaim(id, key, token) == null) return false
        claims[id] = null
        return true
    }

    private fun matchingClaim(id: String, key: String?, token: String?) = currentClaim(id)?.takeIf { it.key == key && it.token == token }

    private fun currentClaim(id: String): Claim? {
        val claim = claims[id] ?: return null
        val publication = queue.state.value
        if (!publication.hasProtectedPublication || !publication.containsPublication(id) ||
            nowNanos() - claim.renewedAt >= idleNanos || pairing.authorizedRevision(claim.token) != claim.revision
        ) {
            claims[id] = null
            return null
        }
        return claim
    }
}

internal fun Route.viewOnceRoutes(queue: LocalFileQueue, pairing: PairingGate, gate: ViewOnceGate, idleActivity: LocalIdleTracker) {
    post("$VIEW_ONCE_PATH/{id}/{action}") {
        if (!call.authorize(pairing)) return@post
        val body = call.readJsonObject(256) ?: return@post
        if (!call.authorize(pairing)) return@post
        val id = call.parameters["id"].orEmpty()
        val publication = queue.state.value
        if (!publication.hasProtectedPublication || !publication.containsPublication(id)) {
            call.respond(HttpStatusCode.NotFound)
            return@post
        }
        if (!call.noteLocalActivity(idleActivity)) return@post
        val token = call.pairingToken(attachment = false)
        val key = (body["view"] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
        when (call.parameters["action"]) {
            "open" -> {
                val view = gate.open(id, token)
                if (view == null) call.respond(HttpStatusCode.Conflict)
                else call.respond(buildJsonObject { put("view", view) })
            }
            "renew" -> call.respond(if (gate.renew(id, key, token)) HttpStatusCode.NoContent else HttpStatusCode.Gone)
            "close" -> call.respond(if (gate.close(id, key, token)) HttpStatusCode.NoContent else HttpStatusCode.Gone)
            else -> call.respond(HttpStatusCode.NotFound)
        }
    }
}
