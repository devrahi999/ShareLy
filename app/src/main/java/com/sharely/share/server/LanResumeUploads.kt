package com.sharely.share.server

import com.sharely.share.data.repository.PARTIAL_LIFETIME_MS
import com.sharely.share.data.repository.PartialChannel
import com.sharely.share.data.repository.PartialTransferStore
import com.sharely.share.data.repository.finishSha256
import com.sharely.share.data.repository.readTransferPrefix
import com.sharely.share.data.repository.resumeIdentity
import com.sharely.share.nearby.NearbyOffer
import io.ktor.http.HttpStatusCode
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** Short-lived upload plans and receipts; only the private file checkpoints are kept on disk. */
internal class LanResumeUploads(private val partials: PartialTransferStore, private val now: () -> Long = System::currentTimeMillis) {
    private val serverId = UUID.randomUUID().toString()
    private val plans = LinkedHashMap<Key, Plan>()
    private val canceled = LinkedHashMap<Key, Long>()
    private var closed = false

    data class Key(val channel: PartialChannel, val request: String, val scope: String)

    fun browserKey(id: String, revision: Long, token: String?) = resumeIdentity(serverId, revision.toString(), token.orEmpty(), id).let {
        Key(PartialChannel.BROWSER, it, it)
    }

    fun nearbyKey(offer: NearbyOffer) = offer.resume?.let {
        val scope = resumeIdentity(it.key, it.manifestHash)
        Key(PartialChannel.NEARBY, resumeIdentity(scope, it.attempt), scope)
    }

    @Synchronized
    fun find(key: Key): Plan? = if (closed) null else plans[key]?.takeIf { now() - it.lastUsed < PARTIAL_LIFETIME_MS }

    @Synchronized
    fun register(key: Key, manifest: ResumeManifest): Plan? {
        if (closed) return null
        canceled.values.removeAll { now() - it >= PARTIAL_LIFETIME_MS }
        if (key in canceled) return null
        find(key)?.let { return it.takeIf { it.manifest == manifest }?.also { it.lastUsed = now() } }
        plans.remove(key)?.revoke()
        if (plans.size >= 32) plans.remove(plans.keys.first())?.revoke()
        return Plan(key, manifest).also { plans[key] = it }
    }

    @Synchronized
    fun discardBrowser(key: Key) {
        if (closed) return
        // A Cancel can arrive before the initial manifest finishes reading.
        canceled.remove(key)
        if (canceled.size >= 64) canceled.remove(canceled.keys.first())
        canceled[key] = now()
        plans.remove(key)?.revoke()
    }

    @Synchronized
    fun close() {
        closed = true
        plans.values.forEach(Plan::revoke) // Nearby parts can be retried after fresh approval.
        plans.clear()
        canceled.clear()
    }

    inner class Plan(private val key: Key, val manifest: ResumeManifest) {
        @Volatile var receipt: UploadResult.Received? = null
            private set
        @Volatile var revoked = false
            private set
        @Volatile var lastUsed = now()
        @Volatile var offeredOffsets: List<Long>? = null
            private set

        fun offerOffsets() = manifest.files.mapIndexed { index, file ->
            partials.offset(key.channel, key.scope, index, file)
        }.also { offeredOffsets = it }

        fun open(index: Int) = synchronized(this@LanResumeUploads) {
            // A Cancel/Stop must either discard an existing lease or prevent the next one from opening.
            if (revoked) throw UploadRejected(HttpStatusCode.Unauthorized)
            partials.open(key.channel, key.scope, index, manifest.files[index])
        }

        fun commit(result: UploadResult.Received) {
            receipt = result
            lastUsed = now()
        }

        fun revoke() {
            revoked = true
            if (key.channel == PartialChannel.BROWSER) {
                manifest.files.forEachIndexed { index, file -> partials.discard(key.channel, key.scope, index, file) }
            }
        }
    }
}

/** The approved manifest frames the raw suffixes. A batch is not publishable until all files verify. */
internal suspend fun receiveUploadSuffixes(
    input: ByteReadChannel,
    leases: List<PartialTransferStore.Lease>,
    buffer: ByteArray,
    authorized: () -> Boolean,
    progress: ActiveTransfer,
) {
    val context = currentCoroutineContext()
    fun checkAccess() {
        context.ensureActive()
        if (!authorized()) throw UploadRejected(HttpStatusCode.Unauthorized)
    }

    for (lease in leases) {
        checkAccess()
        val hash = MessageDigest.getInstance("SHA-256")
        if (lease.offset > 0L) lease.openInputStream().use { prefix ->
            prefix.readTransferPrefix(lease.offset, buffer) { count -> checkAccess(); hash.update(buffer, 0, count) }
        }
        var written = lease.offset
        lease.append().use { output ->
            while (written < lease.file.size) {
                checkAccess()
                val limit = minOf(lease.file.size - written, buffer.size.toLong()).toInt()
                val count = input.readSuffix(buffer, limit)
                if (count < 0) throw UploadRejected(HttpStatusCode.RequestTimeout)
                checkAccess()
                output.write(buffer, 0, count)
                hash.update(buffer, 0, count)
                written += count
                lease.checkpoint(written)
                progress.addBytes(count)
            }
        }
        if (hash.finishSha256() != lease.file.sha256) throw UploadRejected(HttpStatusCode.UnprocessableEntity)
    }
    if (input.readSuffix(buffer, 1) >= 0) throw UploadRejected(HttpStatusCode.BadRequest)
    checkAccess()
}

private suspend fun ByteReadChannel.readSuffix(buffer: ByteArray, limit: Int): Int = try {
    withTimeoutOrNull(45_000L) {
        readAvailable(buffer, 0, limit).also { closedCause?.let { cause -> throw cause } }
    } ?: throw UploadRejected(HttpStatusCode.RequestTimeout)
} catch (rejected: UploadRejected) {
    throw rejected
} catch (_: IOException) {
    throw UploadRejected(HttpStatusCode.RequestTimeout)
}
