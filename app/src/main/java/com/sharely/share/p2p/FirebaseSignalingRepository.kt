package com.sharely.share.p2p

import android.content.Context
import android.os.SystemClock
import com.google.android.gms.tasks.Task
import com.google.android.gms.tasks.TaskCompletionSource
import com.google.firebase.FirebaseApp
import com.google.firebase.FirebaseNetworkException
import com.google.firebase.auth.AuthResult
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.DatabaseReference
import com.google.firebase.database.FirebaseDatabase
import com.google.firebase.database.MutableData
import com.google.firebase.database.Query
import com.google.firebase.database.Transaction
import com.google.firebase.database.ValueEventListener
import com.sharely.share.nearby.canonicalUuid
import com.sharely.share.p2p.signaling.model.SignalingIceCandidate
import com.sharely.share.p2p.signaling.model.SignalingPeer
import java.util.UUID
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal data class P2pRoomKey(val otp: String, val roomId: String)
internal data class P2pHostRoom(val key: P2pRoomKey, val window: JoinWindow)
internal data class P2pPeerHandle(val room: P2pRoomKey, val id: String, val role: P2pRole, val recovery: P2pRecovery? = null)
internal data class P2pRecovery(val senderId: String, val receiverId: String, val ticket: String, val attempt: Int)
internal data class P2pJoin(val peer: P2pPeerHandle, val senderDeviceName: String, val window: JoinWindow)
internal data class P2pPeerRequest(val peer: P2pPeerHandle, val receiverDeviceName: String, val canResume: Boolean)

internal fun P2pPeerHandle.forReconnect(senderId: String, attempt: Int): P2pPeerHandle {
    val receiverId = id.substringBefore(':')
    val ticket = id.substringAfter(':', "")
    protocolCheck(isOnlineUid(senderId) && isOnlineUid(receiverId) && senderId != receiverId &&
        canonicalUuid(ticket) != null && attempt in 1..ONLINE_RECONNECT_ATTEMPTS)
    return copy(recovery = P2pRecovery(senderId, receiverId, ticket, attempt))
}

internal val JoinWindow.remainingMillis get() = remainingMillis(SystemClock.elapsedRealtime())

/** Firebase only carries short-lived signaling. Files, digests, and file names never go here. */
internal class FirebaseSignalingRepository(private val context: Context) {
    private val firebase by lazy {
        FirebaseApp.initializeApp(context) ?: throw P2pException("Missing Firebase configuration", P2pFailure.NETWORK)
    }
    private val database by lazy { FirebaseDatabase.getInstance(firebase) }
    private val auth by lazy { FirebaseAuth.getInstance(firebase) }
    private var pendingSignIn: Task<AuthResult>? = null

    fun signedInUid(): String? = auth.currentUser?.uid?.takeIf(::isOnlineUid)

    suspend fun createRoom(deviceName: String, options: P2pSendOptions): P2pHostRoom {
        val (uid, clock) = connect()
        repeat(12) {
            val otp = P2pOtp.generate()
            val reference = room(otp)
            if (reference.child("roomId").read().exists()) return@repeat
            val key = P2pRoomKey(otp, UUID.randomUUID().toString())
            var ready = false
            try {
                // Arm cleanup before publishing, including for rooms that have no expiry.
                awaitWrite { databaseWrite { reference.onDisconnect().removeValue(it) } }
                val createdAt = clock.now
                val expiresAt = options.expiry.expiresAt(createdAt)
                // The initial lookup is only a fast path; do not overwrite a concurrent reservation.
                val reserved = awaitWrite {
                    reference.transact { data ->
                        if (data.value != null) return@transact Transaction.abort()
                        data.value = mapOf(
                            "roomId" to key.roomId,
                            "senderId" to uid,
                            "senderDeviceName" to deviceName,
                            "createdAt" to createdAt,
                            "expiresAt" to expiresAt,
                            "maxReceivers" to options.maxReceivers,
                            "approvedCount" to 0,
                            "roomStatus" to RoomStatus.OPEN.name,
                        )
                        Transaction.success(data)
                    }
                }
                if (reserved == null && reference.child("roomId").read().stringValue() != key.roomId) return@repeat
                // Re-arm on the connection that acknowledged the reservation if Firebase reconnected.
                awaitWrite { databaseWrite { reference.onDisconnect().removeValue(it) } }
                ready = true
                return P2pHostRoom(key, clock.window(expiresAt))
            } catch (error: SignalAccessDenied) {
                // A first writer may have claimed the code just after our lookup.
                val currentId = reference.child("roomId").read().stringValue()
                if (currentId == null || currentId == key.roomId) throw error
                signalBestEffort { reference.onDisconnect().cancel().await() }
            } finally {
                if (!ready) withContext(NonCancellable) { closeRoom(key) }
            }
        }
        throw P2pException("Could not reserve a unique code", P2pFailure.NETWORK)
    }

    suspend fun requestJoin(otp: String, deviceName: String): P2pJoin {
        checkOtp(otp)
        val (uid, clock) = connect()
        val reference = room(otp)
        val current = lookup(otp, clock) ?: invalidCode()
        joinFailure(current.status, current.window.remainingMillis)?.let(::cannotJoin)
        // A unique request ID also prevents late SDP, ICE or cleanup writes from affecting a rejoin.
        val handle = P2pPeerHandle(current.key, "$uid:${UUID.randomUUID()}", P2pRole.RECEIVER)
        val peer = peer(handle)
        val claim = mapOf(
            "roomId" to current.key.roomId,
            "receiverDeviceName" to deviceName,
            "status" to PeerStatus.REQUESTED.name,
        )
        var claimed = false
        try {
            awaitWrite { databaseWrite { peer.onDisconnect().removeValue(it) } }
            try {
                awaitWrite { databaseWrite { peer.setValue(claim + ("resumeProtocol" to 1), it) } }
            } catch (denied: SignalAccessDenied) {
                // A lost acknowledgement can replay a claim; the same request is safe to resume.
                if (readPeer(handle) == null) {
                    val latest = lookup(otp, clock)?.takeIf { it.key == current.key } ?: invalidCode()
                    joinFailure(latest.status, latest.window.remainingMillis)?.let(::cannotJoin)
                    val ownRoom = try { reference.child("senderId").read().stringValue() == uid }
                    catch (_: SignalAccessDenied) { false }
                    if (ownRoom) cannotJoin(P2pFailure.SAME_DEVICE)
                    // Older rules know the same multi-receiver protocol, but not the resume flag.
                    try { awaitWrite { databaseWrite { peer.setValue(claim, it) } } } catch (_: SignalAccessDenied) { throw denied }
                }
            }
            awaitWrite { databaseWrite { peer.onDisconnect().removeValue(it) } }
            val senderName = p2pDeviceName(reference.child("senderDeviceName").read().stringValue())
            claimed = true
            return P2pJoin(handle, senderName, current.window)
        } finally {
            if (!claimed) withContext(NonCancellable) { closePeer(handle) }
        }
    }

    fun observeRequests(key: P2pRoomKey): Flow<List<P2pPeerRequest>> = room(key.otp).child("peers")
        .orderByChild("status").equalTo(PeerStatus.REQUESTED.name).snapshots().retryOnlineListenerOnce()
        .map { snapshot ->
            snapshot.children.mapNotNull { child ->
                val id = child.key ?: return@mapNotNull null
                if (child.child("roomId").stringValue() != key.roomId) return@mapNotNull null
                P2pPeerRequest(
                    P2pPeerHandle(key, id, P2pRole.SENDER), p2pDeviceName(child.child("receiverDeviceName").stringValue()),
                    child.child("resumeProtocol").getValue(Int::class.java) == 1,
                )
            }
        }.distinctUntilChanged()

    suspend fun awaitRoomRemoval(key: P2pRoomKey) {
        room(key.otp).child("roomId").snapshots().retryOnlineListenerOnce().first { it.stringValue() != key.roomId }
    }

    fun observePeer(handle: P2pPeerHandle): Flow<SignalingPeer?> = peer(handle).snapshots()
        .retryOnlineListenerOnce()
        .map { it.toPeer(handle) }.distinctUntilChanged()

    /** Reconnect only the devices on the original approved channel, even after its join code is gone. */
    suspend fun openRecovery(handle: P2pPeerHandle) {
        val key = checkNotNull(handle.recovery)
        val (uid, clock) = connect()
        protocolCheck(handle.role == P2pRole.SENDER && uid == key.senderId)
        val reference = peer(handle)
        val record = mapOf("roomId" to handle.room.roomId, "status" to PeerStatus.APPROVED.name, "expiresAt" to clock.now + 150_000L)
        awaitWrite { databaseWrite { reference.onDisconnect().removeValue(it) } }
        try {
            awaitWrite { databaseWrite { reference.setValue(record, it) } }
        } catch (denied: SignalAccessDenied) {
            if (readPeer(handle) == null) throw denied
        }
        awaitWrite { databaseWrite { reference.onDisconnect().removeValue(it) } }
    }

    suspend fun awaitRecovery(handle: P2pPeerHandle) {
        val key = checkNotNull(handle.recovery)
        protocolCheck(handle.role == P2pRole.RECEIVER && signedInUid() == key.receiverId)
        observePeer(handle).first { it?.peerStatus?.canSignal == true }
    }

    suspend fun awaitDecision(join: P2pJoin): PeerStatus {
        val handle = join.peer
        val statuses = room(handle.room.otp).child("roomStatus").snapshots().retryOnlineListenerOnce()
            .map { it.stringValue().roomStatus() }.distinctUntilChanged()
        val changes = combine(observePeer(handle), statuses, ::Pair)
        val wait: suspend () -> Pair<SignalingPeer?, RoomStatus?> = {
            changes.first { (peer, status) -> peer?.peerStatus != PeerStatus.REQUESTED || status != RoomStatus.OPEN }
        }
        val remaining = join.window.remainingMillis
        val update = if (remaining == null) wait() else withTimeoutOrNull(remaining) { wait() }
        update?.first?.peerStatus?.takeUnless { it == PeerStatus.REQUESTED }?.let { return it }

        if (update?.second in setOf(RoomStatus.FULL, RoomStatus.CLOSED) && update?.first?.peerStatus == PeerStatus.REQUESTED) {
            // The last approval can race the room closing or filling. The two listeners may deliver in either order.
            val decision = withTimeoutOrNull(APPROVAL_SYNC_GRACE_MS) {
                observePeer(handle).first { it?.peerStatus != PeerStatus.REQUESTED }?.peerStatus
            }
            if (decision != null) return decision
        }
        if (update == null || update.first?.peerStatus == PeerStatus.REQUESTED) {
            val decision = try { readPeer(handle)?.peerStatus } catch (error: P2pException) {
                if (join.window.remainingMillis != 0L && update?.second != RoomStatus.FULL) throw error
                null
            }
            if (decision != null && decision != PeerStatus.REQUESTED) return decision
        }
        if (join.window.remainingMillis == 0L || update == null) invalidCode()
        if (update.second == RoomStatus.FULL) cannotJoin(P2pFailure.DEVICE_LIMIT)
        throw P2pException("The request or room is no longer available", P2pFailure.INTERRUPTED)
    }

    suspend fun approveReceiver(handle: P2pPeerHandle, admission: RoomAdmission): Boolean = decide(
        handle, PeerStatus.APPROVED,
        mapOf("approvedCount" to admission.approvedCount, "roomStatus" to admission.status.name, "lastApprovedPeerId" to handle.id),
    )

    suspend fun rejectReceiver(handle: P2pPeerHandle): Boolean = decide(handle, PeerStatus.REJECTED, emptyMap())

    private suspend fun decide(handle: P2pPeerHandle, decision: PeerStatus, changes: Map<String, Any>): Boolean {
        require(handle.role == P2pRole.SENDER)
        val reference = room(handle.room.otp)
        try {
            val update = changes + ("peers/${handle.id}/status" to decision.name)
            awaitWrite { databaseWrite { reference.updateChildren(update, it) } }
        } catch (error: SignalAccessDenied) {
            val latest = readPeer(handle)?.peerStatus
            if (latest == decision || (decision == PeerStatus.APPROVED && latest == PeerStatus.CONNECTED)) return true
            // A receiver can leave after the server consumes its slot but before an approval replay is rejected.
            if (latest == null) {
                return decision == PeerStatus.APPROVED && reference.read().let {
                    it.child("roomId").stringValue() == handle.room.roomId &&
                        it.child("lastApprovedPeerId").stringValue() == handle.id
                }
            }
            val status = reference.child("roomStatus").read().stringValue().roomStatus()
            if (status != RoomStatus.OPEN) return false
            throw error
        }
        return true
    }

    suspend fun publishSdp(handle: P2pPeerHandle, description: String) {
        if (description.length !in 1..MAX_SDP_LENGTH) throw P2pException("Could not create a valid connection description.")
        val field = if (handle.role == P2pRole.SENDER) "offerSdp" else "answerSdp"
        val reference = peer(handle)
        try {
            awaitWrite { databaseWrite { reference.child(field).setValue(description, it) } }
        } catch (error: SignalAccessDenied) {
            val latest = reference.read()
            if (latest.child("roomId").stringValue() != handle.room.roomId || latest.child(field).stringValue() != description) throw error
        }
    }

    suspend fun publishCandidate(handle: P2pPeerHandle, index: Int, candidate: SignalingIceCandidate) {
        if (index !in 0 until MAX_CANDIDATES || !candidate.isValid()) return
        val field = if (handle.role == P2pRole.SENDER) "senderCandidates" else "receiverCandidates"
        val boundCandidate = candidate.copy(roomId = handle.room.roomId)
        awaitWrite { databaseWrite { peer(handle).child(field).child("c$index").setValue(boundCandidate, it) } }
    }

    suspend fun markConnected(handle: P2pPeerHandle) {
        require(handle.role == P2pRole.SENDER)
        signalBestEffort { peer(handle).child("status").setValue(PeerStatus.CONNECTED.name).await() }
    }

    suspend fun closeAdmissions(key: P2pRoomKey) {
        signalBestEffort {
            // The same-generation guard is checked by rules, including if this write is queued offline.
            room(key.otp).updateChildren(mapOf("roomId" to key.roomId, "roomStatus" to RoomStatus.CLOSED.name)).await()
        }
    }

    suspend fun closeRoom(key: P2pRoomKey) = discard(room(key.otp), key.roomId, cancelDisconnect = true)

    suspend fun closePeer(handle: P2pPeerHandle) = discard(peer(handle), handle.room.roomId,
        cancelDisconnect = handle.role == P2pRole.RECEIVER || handle.recovery != null)

    private suspend fun discard(reference: DatabaseReference, roomId: String, cancelDisconnect: Boolean) {
        val removedOrGone = signalBestEffort {
            reference.transact { data ->
                val id = data.child("roomId").getValue(String::class.java)
                if (id != null && id != roomId) return@transact Transaction.abort()
                // Send even an empty cached state, so Firebase retries against the server's state.
                data.value = null
                Transaction.success(data)
            }.await()
        }
        if (removedOrGone && cancelDisconnect) signalBestEffort { reference.onDisconnect().cancel().await() }
    }

    private suspend fun lookup(otp: String, clock: SignalClock): RoomLookup? = coroutineScope {
        val reference = room(otp)
        val id = async { reference.child("roomId").read().stringValue() }
        val expiry = async { reference.child("expiresAt").read().getValue(Long::class.java) }
        val status = async { reference.child("roomStatus").read().stringValue().roomStatus() }
        val key = P2pRoomKey(otp, id.await() ?: return@coroutineScope null)
        RoomLookup(key, status.await(), clock.window(expiry.await() ?: return@coroutineScope null))
    }

    private suspend fun connect(): Pair<String, SignalClock> {
        val uid = retryOnlineOnce {
            signalAttempt {
                val user = auth.currentUser ?: signInTask().await().user
                    ?: throw P2pException("Anonymous sign-in did not return a user", P2pFailure.NETWORK)
                // A cached user alone isn't sufficient: wait for a usable token before opening RTDB.
                if (user.getIdToken(false).await().token.isNullOrEmpty()) {
                    throw P2pException("Anonymous sign-in did not return a token", P2pFailure.NETWORK)
                }
                user.uid
            }
        }
        val offset = retryOnlineOnce {
            signalAttempt {
                database.getReference(".info/connected").snapshots().first { it.getValue(Boolean::class.java) == true }
                database.getReference(".info/serverTimeOffset").snapshots().first().getValue(Long::class.java) ?: 0L
            }
        }
        return uid to SignalClock(System.currentTimeMillis() + offset, SystemClock.elapsedRealtime())
    }

    @Synchronized
    private fun signInTask(): Task<AuthResult> = pendingSignIn?.takeUnless { it.isComplete }
        ?: auth.signInAnonymously().also { pendingSignIn = it }

    private data class RoomLookup(val key: P2pRoomKey, val status: RoomStatus?, val window: JoinWindow)

    private data class SignalClock(val sampledServerTime: Long, val sampledElapsedTime: Long) {
        val now get() = sampledServerTime + (SystemClock.elapsedRealtime() - sampledElapsedTime)
        fun window(expiresAt: Long) = JoinWindow.fromServerExpiry(expiresAt, sampledServerTime, sampledElapsedTime)
    }

    private suspend fun readPeer(handle: P2pPeerHandle) = peer(handle).read().toPeer(handle)

    private fun peer(handle: P2pPeerHandle) = handle.recovery?.let {
        database.getReference("p2p_reconnect").child(it.senderId).child(it.receiverId).child(it.ticket).child("r${it.attempt}")
    } ?: room(handle.room.otp).child("peers").child(handle.id)
    private fun room(otp: String) = database.getReference("p2p_rooms").child(otp.also(::checkOtp))

    private fun checkOtp(otp: String) {
        if (!P2pOtp.isValid(otp)) invalidCode()
    }

    companion object {
        const val MAX_CANDIDATES = 100
        const val MAX_SDP_LENGTH = 16_384
        private const val APPROVAL_SYNC_GRACE_MS = 800L
    }
}

internal fun SignalingIceCandidate.isValid() = !sdpMid.isNullOrBlank() && sdpMid.length <= 64 && sdpMLineIndex == 0 &&
    candidate != null && candidate.length <= 2_048 && candidate.startsWith("candidate:")

private const val SIGNAL_TIMEOUT_MS = 10_000L
private val signalLog = Logger.getLogger("ShareLySignaling")
private class SignalAccessDenied : P2pException("Room access was denied", P2pFailure.NETWORK)

private fun invalidCode(): Nothing = cannotJoin(P2pFailure.INVALID_CODE)
private fun cannotJoin(failure: P2pFailure): Nothing = throw P2pException("Room cannot accept this receiver", failure)
private fun String?.roomStatus() = RoomStatus.entries.firstOrNull { it.name == this }
private fun DataSnapshot.stringValue() = getValue(String::class.java)
internal val SignalingPeer.peerStatus get() = PeerStatus.entries.firstOrNull { it.name == status }

private fun DataSnapshot.toPeer(handle: P2pPeerHandle) = try {
    getValue(SignalingPeer::class.java)?.takeIf { it.roomId == handle.room.roomId }
} catch (error: RuntimeException) {
    throw P2pException("Invalid peer data", P2pFailure.NETWORK, error)
}

private fun Query.snapshots(): Flow<DataSnapshot> = callbackFlow {
    val listener = addValueEventListener(object : ValueEventListener {
        override fun onDataChange(snapshot: DataSnapshot) { trySend(snapshot) }
        override fun onCancelled(error: DatabaseError) { close(error.asSignalException()) }
    })
    awaitClose { removeEventListener(listener) }
}.buffer(Channel.CONFLATED)

private fun DatabaseError.asSignalException(): P2pException = when (code) {
    DatabaseError.PERMISSION_DENIED -> SignalAccessDenied()
    DatabaseError.DISCONNECTED, DatabaseError.NETWORK_ERROR, DatabaseError.UNAVAILABLE, DatabaseError.EXPIRED_TOKEN ->
        TransientOnlineException("Temporary database failure ($code)")
    else -> P2pException("Database operation failed ($code)", P2pFailure.NETWORK)
}

private fun DatabaseReference.transact(update: (MutableData) -> Transaction.Result): Task<DataSnapshot?> {
    val result = TaskCompletionSource<DataSnapshot?>()
    runTransaction(object : Transaction.Handler {
        override fun doTransaction(currentData: MutableData): Transaction.Result = update(currentData)

        override fun onComplete(error: DatabaseError?, committed: Boolean, snapshot: DataSnapshot?) {
            if (error != null) result.setException(error.asSignalException())
            else result.setResult(snapshot.takeIf { committed })
        }
    }, false)
    return result.task
}

private fun databaseWrite(start: (DatabaseReference.CompletionListener) -> Unit): Task<Unit> {
    val result = TaskCompletionSource<Unit>()
    start { error, _ ->
        if (error == null) result.setResult(Unit) else result.setException(error.asSignalException())
    }
    return result.task
}

private suspend fun DatabaseReference.read(): DataSnapshot = retryOnlineOnce {
    signalAttempt {
        val task = get()
        try {
            task.await()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // get() exposes the server's reason but, unlike write/listen callbacks, has no error code.
            val message = error.message.orEmpty()
            if (message.contains("permission denied", ignoreCase = true) || message.contains("permission_denied", ignoreCase = true)) {
                throw SignalAccessDenied()
            }
            throw TransientOnlineException("Could not read the room", error)
        }
    }
}

internal suspend fun <T> awaitWrite(timeoutMs: Long = SIGNAL_TIMEOUT_MS, start: () -> Task<T>): T {
    var pending: Task<T>? = null
    return retryOnlineOnce {
        signalAttempt(timeoutMs) {
            // If only our wait timed out, keep the SDK write: it may be queued or already committed.
            val task = pending ?: start().also { pending = it }
            try {
                task.await()
            } catch (error: TransientOnlineException) {
                pending = null // A definitive failure may be resubmitted.
                throw error
            }
        }
    }
}

private suspend fun <T> signalAttempt(timeoutMs: Long = SIGNAL_TIMEOUT_MS, block: suspend () -> T): T = try {
    // Wrap the result so a successful transaction abort (null) isn't mistaken for a timeout.
    val result = withTimeoutOrNull(timeoutMs) { Pair(Unit, block()) } ?: throw TransientOnlineException("Connection attempt timed out")
    result.second
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (error: P2pException) {
    throw error
} catch (error: FirebaseNetworkException) {
    throw TransientOnlineException("Connection attempt failed", error)
} catch (error: Exception) {
    throw P2pException("Connection attempt failed", P2pFailure.NETWORK, error)
}

private suspend fun signalBestEffort(block: suspend () -> Unit): Boolean = try {
    withTimeoutOrNull(3_000) { block(); true } ?: false
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    signalLog.fine("A signaling cleanup operation did not complete.")
    false
}
