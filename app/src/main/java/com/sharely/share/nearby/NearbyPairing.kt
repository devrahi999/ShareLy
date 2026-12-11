package com.sharely.share.nearby

import com.sharely.share.data.ShareMode
import com.sharely.share.data.acceptsPrivateBatch
import com.sharely.share.data.repository.isSha256
import com.sharely.share.server.MAX_UPLOAD_BYTES
import com.sharely.share.server.MAX_UPLOAD_FILES
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

internal const val PAIR_TOKEN_HEADER = "X-ShareLy-Pair-Token"
internal const val NEARBY_PAIR_PATH = "/api/nearby/pair-request"
internal const val NEARBY_APPROVAL_MS = 40_000L

internal data class NearbyResume(val key: String, val attempt: String, val manifestHash: String)

internal data class NearbyOffer(
    val senderDeviceName: String, val senderIp: String, val senderPort: Int,
    val fileCount: Int, val totalBytes: Long, val mode: ShareMode = ShareMode.FILES, val resume: NearbyResume? = null,
) {
    fun toJson() = buildJsonObject {
        put("senderDeviceName", senderDeviceName)
        put("senderIp", senderIp)
        put("senderPort", senderPort)
        put("fileCount", fileCount)
        put("totalBytes", totalBytes)
        if (mode != ShareMode.FILES) put("mode", mode.name)
        resume?.let {
            put("resumeKey", it.key)
            put("attempt", it.attempt)
            put("manifestHash", it.manifestHash)
        }
    }

    companion object {
        fun parse(json: JsonObject): NearbyOffer? {
            fun string(key: String) = (json[key] as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content
            fun number(key: String) = (json[key] as? JsonPrimitive)?.takeUnless(JsonPrimitive::isString)
            val device = string("senderDeviceName")?.let(::nearbyDeviceName) ?: return null
            val ip = string("senderIp") ?: return null
            val port = number("senderPort")?.intOrNull?.takeIf { it in 1024..65535 } ?: return null
            val count = number("fileCount")?.intOrNull?.takeIf { it in 1..MAX_UPLOAD_FILES } ?: return null
            val total = number("totalBytes")?.longOrNull?.takeIf { it in 0..MAX_UPLOAD_BYTES } ?: return null
            val mode = if ("mode" !in json) ShareMode.FILES else
                ShareMode.entries.firstOrNull { it.name == string("mode") } ?: return null
            if (mode != ShareMode.FILES && !mode.acceptsPrivateBatch(count, total)) return null
            val resume = if (listOf("resumeKey", "attempt", "manifestHash").any { it in json }) {
                if (mode != ShareMode.FILES) return null
                NearbyResume(
                    string("resumeKey")?.takeIf(::isSha256) ?: return null,
                    canonicalUuid(string("attempt")) ?: return null,
                    string("manifestHash")?.takeIf(::isSha256) ?: return null,
                )
            } else null
            return NearbyOffer(device, ip, port, count, total, mode, resume)
        }
    }
}

internal fun nearbyDeviceName(raw: String?): String = raw.orEmpty().take(70).filterNot { ch ->
    ch.isISOControl() || Character.getType(ch) == Character.FORMAT.toInt()
}.trim().ifBlank { "ShareLy device" }

internal fun canonicalUuid(value: String?): String? {
    if (value?.length != 36) return null
    return try { UUID.fromString(value).toString().takeIf { it == value } } catch (_: IllegalArgumentException) { null }
}

internal data class NearbyRequest(val id: String, val offer: NearbyOffer)

internal sealed interface NearbyDecision {
    data class Approved(val pairToken: String) : NearbyDecision
    data object Declined : NearbyDecision
    data object Busy : NearbyDecision
    data object Unavailable : NearbyDecision
    data object Expired : NearbyDecision
}

/** One receiver approval authorizes exactly one upload batch from the requesting LAN address. */
internal class NearbyPairing(
    private val nowNanos: () -> Long = System::nanoTime,
    private val approvalMillis: Long = NEARBY_APPROVAL_MS,
) {
    private data class Pending(val request: NearbyRequest, val createdAt: Long, val result: CompletableDeferred<NearbyDecision>)
    private data class Grant(val token: String, val offer: NearbyOffer, val approvedAt: Long)
    private data class RetryApproval(val offer: NearbyOffer, val lastActiveAt: Long)

    private val _request = MutableStateFlow<NearbyRequest?>(null)
    val request = _request.asStateFlow()
    private var available = false
    private var closed = false
    private var awaiting: Pending? = null
    private var grant: Grant? = null
    private val retryApprovals = LinkedHashMap<String, RetryApproval>()
    private val declinedAt = LinkedHashMap<String, Long>()

    @Synchronized
    fun setForeground(foreground: Boolean) {
        available = foreground && !closed
        if (!available) awaiting?.let { finish(it, NearbyDecision.Unavailable) }
    }

    @Synchronized
    fun close() {
        closed = true
        grant = null
        retryApprovals.clear()
        declinedAt.clear()
        setForeground(false)
    }

    @Synchronized
    fun isOpen() = !closed

    suspend fun ask(offer: NearbyOffer): NearbyDecision {
        val pending = synchronized(this) {
            val now = nowNanos()
            if (closed) return NearbyDecision.Unavailable
            val current = currentGrant(now)
            retryApprovals.values.removeAll { now - it.lastActiveAt >= RETRY_LIFETIME }
            // A retried socket still needs a fresh, single-use grant. Only the exact approved
            // manifest and endpoint may renew it, including while the recipient's screen is off.
            if (offer.resume != null && retryApprovals[offer.resume.attempt]?.offer == offer) {
                if (awaiting != null || (current != null && current.offer != offer)) return NearbyDecision.Busy
                return NearbyDecision.Approved(current?.token ?: issueGrant(offer, now))
            }
            if (!available) return NearbyDecision.Unavailable
            if (awaiting != null || current != null) return NearbyDecision.Busy
            if (declinedAt[offer.senderIp]?.let { now - it < DECLINE_COOLDOWN } == true) return NearbyDecision.Declined
            Pending(NearbyRequest(UUID.randomUUID().toString(), offer), now, CompletableDeferred()).also {
                awaiting = it
                _request.value = it.request
            }
        }
        try {
            return withTimeoutOrNull(approvalMillis) { pending.result.await() } ?: NearbyDecision.Expired
        } finally {
            synchronized(this) {
                if (awaiting === pending) finish(pending, NearbyDecision.Expired)
            }
        }
    }

    @Synchronized
    fun decide(id: String, accept: Boolean) {
        val pending = awaiting?.takeIf { it.request.id == id && available } ?: return
        val now = nowNanos()
        val decision = when {
            now - pending.createdAt >= TimeUnit.MILLISECONDS.toNanos(approvalMillis) -> NearbyDecision.Expired
            !accept -> NearbyDecision.Declined
            else -> NearbyDecision.Approved(issueGrant(pending.request.offer, now))
        }
        finish(pending, decision)
    }

    @Synchronized
    fun consume(token: String?, remoteIp: String): NearbyOffer? {
        val offer = inspect(token, remoteIp) ?: return null
        grant = null
        return offer
    }

    @Synchronized
    fun inspect(token: String?, remoteIp: String): NearbyOffer? = currentGrant(nowNanos())
        ?.takeIf { token == it.token && remoteIp == it.offer.senderIp }?.offer

    @Synchronized
    fun uploadEnded(offer: NearbyOffer) {
        if (!closed) rememberApproval(offer, nowNanos())
    }

    private fun issueGrant(offer: NearbyOffer, now: Long): String {
        rememberApproval(offer, now)
        return UUID.randomUUID().toString().also { grant = Grant(it, offer, now) }
    }

    private fun rememberApproval(offer: NearbyOffer, now: Long) {
        val attempt = offer.resume?.attempt ?: return
        retryApprovals.remove(attempt)
        if (retryApprovals.size >= 16) retryApprovals.remove(retryApprovals.keys.first())
        retryApprovals[attempt] = RetryApproval(offer, now)
    }

    private fun currentGrant(now: Long): Grant? {
        if (grant?.let { now - it.approvedAt >= GRANT_LIFETIME } == true) grant = null
        return grant
    }

    private fun finish(pending: Pending, decision: NearbyDecision) {
        if (decision == NearbyDecision.Declined || decision == NearbyDecision.Expired) {
            val address = pending.request.offer.senderIp
            declinedAt.remove(address)
            if (declinedAt.size >= 32) declinedAt.remove(declinedAt.keys.first())
            declinedAt[address] = nowNanos()
        }
        awaiting = null
        _request.value = null
        pending.result.complete(decision)
    }

    private companion object {
        val GRANT_LIFETIME = TimeUnit.SECONDS.toNanos(25)
        val RETRY_LIFETIME = TimeUnit.MINUTES.toNanos(3)
        val DECLINE_COOLDOWN = TimeUnit.SECONDS.toNanos(12)
    }
}
