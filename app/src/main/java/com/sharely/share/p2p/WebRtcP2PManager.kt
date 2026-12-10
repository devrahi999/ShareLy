package com.sharely.share.p2p

import android.content.Context
import android.os.Build
import com.sharely.share.data.AndroidTransferStorage
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.SettingsManager
import com.sharely.share.data.db.TransferDao
import com.sharely.share.data.repository.OnlineFileQueue
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.p2p.signaling.model.SignalingIceCandidate
import java.io.IOException
import java.util.logging.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.IceCandidate
import org.webrtc.SessionDescription

/** Process-scoped online sessions. Starting, publishing, and stopping the LAN portal are independent. */
internal class WebRtcP2PManager(
    context: Context,
    private val onlineQueue: OnlineFileQueue,
    private val settings: SettingsManager,
    loadHistory: () -> TransferDao,
    private val inbox: PendingIncomingRepository,
    private val requestForeground: (Long) -> Unit,
    private val onIncoming: (IncomingReceipt) -> Unit,
) {
    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val signaling = FirebaseSignalingRepository(this.context)
    private val webRtc = WebRtcFactory(this.context)
    private val history by lazy(loadHistory)
    private val storage by lazy { AndroidTransferStorage(this.context) }
    private val transfer by lazy { P2pTransferEngine(storage, history, this.context.cacheDir) }
    private val reviewSession by lazy {
        inbox.purgeOrphans()
        inbox.beginSession()
    }
    private val deviceName = p2pDeviceName(Build.MODEL)

    private val _state = MutableStateFlow(P2pSessionState())
    val state = _state.asStateFlow()
    val pendingFiles = inbox.files
    private var active: Session? = null
    private var generation = 0L

    /** The approved selection is frozen here; online never publishes the LAN queue or mutates its drafts. */
    @Synchronized
    fun startSending(expectedIds: List<String>, options: P2pSendOptions): Boolean {
        if (active != null) return false
        val files = onlineQueue.currentFiles.toList()
        if (files.isEmpty()) return unavailable(P2pRole.SENDER, P2pFailure.NO_FILES)
        if (files.map(StagedFile::id) != expectedIds) {
            return unavailable(P2pRole.SENDER, P2pFailure.QUEUE_CHANGED)
        }
        return start(P2pRole.SENDER, outgoingFiles = files, sendOptions = options) { send(it, files, options) }
    }

    @Synchronized
    fun connectAndReceive(code: String): Boolean {
        if (active != null) return false
        val otp = code.trim()
        if (!P2pOtp.isValid(otp)) return unavailable(P2pRole.RECEIVER, P2pFailure.INVALID_CODE)
        val autoSave = settings.settings.value.autoSaveIncoming
        return start(P2pRole.RECEIVER) { receive(it, otp, autoSave) }
    }

    fun approveReceiver(otp: String, requestId: String) = decide(otp, requestId, approve = true)
    fun rejectReceiver(otp: String, requestId: String) = decide(otp, requestId, approve = false)

    @Synchronized
    private fun decide(otp: String, requestId: String, approve: Boolean): Boolean {
        val current = _state.value
        if (current.pairingCode != otp || current.reviewableRequest?.requestId != requestId) return false
        return active?.senderEvents?.trySend(SenderEvent.Decide(requestId, approve))?.isSuccess == true
    }

    @Synchronized
    fun cancel(runId: Long? = null, reason: P2pFailure? = null) {
        val run = active?.takeIf { runId == null || it.id == runId } ?: return
        if (reason != null) run.stopReason = reason
        _state.update { it.copy(isClosing = true, incomingApprovalRequest = null) }
        run.job.cancel()
    }

    @Synchronized
    fun foregroundReady(runId: Long): Boolean =
        active?.takeIf { it.id == runId && it.job.isActive }?.foreground?.complete(true) == true

    @Synchronized
    fun foregroundUnavailable(runId: Long) {
        active?.takeIf { it.id == runId }?.foreground?.complete(false)
    }

    suspend fun savePending(ids: Set<String>) = inbox.save(ids, storage, history).also { refreshPendingFlag() }
    suspend fun declinePending(ids: Set<String>) = inbox.decline(ids).also { refreshPendingFlag() }

    private fun start(
        role: P2pRole, outgoingFiles: List<StagedFile> = emptyList(), sendOptions: P2pSendOptions? = null,
        action: suspend (Session) -> Outcome,
    ): Boolean {
        val run = Session(++generation)
        active = run
        _state.value = P2pSessionState(
            phase = P2pPhase.PREPARING, role = role, pendingReview = pendingFiles.value.isNotEmpty(),
            outgoingFiles = outgoingFiles, sendOptions = sendOptions, runId = run.id,
        )
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val outcome = try {
                // Do not sign in or open a room unless the user-initiated service is actually foreground.
                if (withTimeoutOrNull(FOREGROUND_START_TIMEOUT_MS) { run.foreground.await() } != true) {
                    throw P2pException("Online foreground service did not start", P2pFailure.BACKGROUND_UNAVAILABLE)
                }
                action(run)
            } catch (_: CancellationException) {
                Outcome(P2pPhase.CANCELLED, run.stopReason)
            } catch (error: Exception) {
                Outcome(P2pPhase.FAILED, failureOf(error, role, run.channelOpened))
            } catch (_: LinkageError) {
                Outcome(P2pPhase.FAILED, P2pFailure.DEVICE_UNAVAILABLE)
            }
            withContext(NonCancellable) {
                _state.update { it.copy(isClosing = true, incomingApprovalRequest = null) }
                try { clearSignaling(run) } finally { finish(run, outcome) }
            }
        }
        run.job = job
        job.invokeOnCompletion { error ->
            // A lazy job cancelled before its body starts must still release the manager.
            finish(run, if (error is CancellationException) Outcome(P2pPhase.CANCELLED, run.stopReason)
            else Outcome(P2pPhase.FAILED, P2pFailure.INTERRUPTED))
        }
        val requested = try {
            requestForeground(run.id)
            true
        } catch (error: RuntimeException) {
            log.warning("Could not start the online foreground service: ${error.javaClass.simpleName}")
            run.foreground.complete(false)
            false
        }
        job.start()
        return requested
    }

    private suspend fun send(run: Session, files: List<StagedFile>, options: P2pSendOptions): Outcome = coroutineScope {
        val room = signaling.createRoom(deviceName, options).also { run.hostRoom = it.key }
        val events = run.senderEvents
        var admission = RoomAdmission(options.maxReceivers)
        var seconds = P2pOtp.remainingSeconds(room.window.remainingMillis)
        var requests = emptyList<P2pPeerRequest>()
        var prompt: P2pPeerRequest? = null
        var deciding = false
        val handled = mutableSetOf<String>()
        val peers = linkedMapOf<String, SendingPeer>()
        var completed = 0
        var lastCompleted: SendingPeer? = null
        var lastPeerFailure: P2pFailure? = null
        var roomFailure = P2pFailure.CODE_EXPIRED

        // Only this loop changes sender state. Approval writes and each peer transfer run independently
        // so a slow receiver (or Firebase write) cannot pause another receiver's stream or the join timer.
        fun render() {
            prompt = if (deciding || admission.status != RoomStatus.OPEN) null else {
                prompt?.takeIf { it in requests } ?: requests.firstOrNull { it.peer.id !in handled }
            }
            val transferring = peers.values.filter { it.progress != null }
            val connected = peers.values.filter { it.connected }
            val shownPeer = transferring.firstOrNull() ?: connected.firstOrNull() ?: peers.values.firstOrNull() ?: lastCompleted
            _state.update { current ->
                if (current.isClosing) return@update current
                current.copy(
                    phase = when {
                        transferring.isNotEmpty() -> P2pPhase.TRANSFERRING
                        connected.isNotEmpty() -> P2pPhase.PREPARING
                        peers.isNotEmpty() -> P2pPhase.CONNECTING
                        prompt != null || deciding -> P2pPhase.REVIEW_REQUEST
                        else -> P2pPhase.WAITING_FOR_RECEIVER
                    },
                    pairingCode = room.key.otp, remainingSeconds = seconds, roomStatus = admission.status,
                    incomingApprovalRequest = prompt?.let { P2pApprovalRequest(it.receiverDeviceName, it.peer.id) },
                    peerDeviceName = shownPeer?.name, progress = shownPeer?.progress,
                    connectedDevices = connected.size, transferringDevices = transferring.size, completedDevices = completed,
                    failure = lastPeerFailure,
                )
            }
        }

        val requestsWatcher = launch {
            try {
                signaling.observeRequests(room.key).collect { events.send(SenderEvent.Requests(it)) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                events.send(SenderEvent.RoomLost(failureOf(error, P2pRole.SENDER, false)))
            }
        }
        val roomWatcher = launch {
            val failure = try {
                signaling.awaitRoomRemoval(room.key)
                P2pFailure.INTERRUPTED
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failureOf(error, P2pRole.SENDER, false)
            }
            events.send(SenderEvent.RoomLost(failure))
        }
        val timer = launch {
            while (true) {
                val remaining = room.window.remainingMillis ?: break
                events.send(SenderEvent.Tick(checkNotNull(P2pOtp.remainingSeconds(remaining))))
                if (remaining == 0L) break
                delay(minOf(remaining, 1_000L))
            }
        }

        fun closeJoins(failure: P2pFailure) {
            if (admission.status == RoomStatus.CLOSED) return
            if (failure == P2pFailure.CODE_EXPIRED) seconds = 0
            admission = admission.close()
            roomFailure = failure
            requestsWatcher.cancel()
            roomWatcher.cancel()
            timer.cancel()
            // Approved peers may finish handshakes, but new requests/approvals are now blocked.
            // No active data channel is tied to the countdown or a Firebase listener.
            launch { signaling.closeAdmissions(room.key) }
        }

        render()
        while (admission.status != RoomStatus.CLOSED || peers.isNotEmpty() || deciding) {
            when (val event = events.receive()) {
                is SenderEvent.Tick -> {
                    seconds = event.seconds
                    if (event.seconds == 0) closeJoins(P2pFailure.CODE_EXPIRED)
                }
                is SenderEvent.RoomLost -> closeJoins(event.failure)
                is SenderEvent.Requests -> {
                    requests = event.requests
                    handled.retainAll(requests.map { it.peer.id }.toSet())
                }
                is SenderEvent.Decide -> {
                    val request = prompt?.takeIf { it.peer.id == event.peerId } ?: continue
                    val remaining = room.window.remainingMillis
                    if (remaining == 0L) {
                        closeJoins(P2pFailure.CODE_EXPIRED)
                    } else {
                        val next = if (event.approve) admission.approve(remaining) ?: continue else null
                        deciding = true
                        handled.add(event.peerId)
                        launch {
                            val result = try {
                                val updated = if (next != null) signaling.approveReceiver(request.peer, next)
                                else signaling.rejectReceiver(request.peer)
                                SenderEvent.Reviewed(request, next.takeIf { updated })
                            } catch (cancelled: CancellationException) {
                                throw cancelled
                            } catch (error: Exception) {
                                val failure = if (room.window.remainingMillis == 0L) P2pFailure.CODE_EXPIRED
                                else failureOf(error, P2pRole.SENDER, false)
                                SenderEvent.Reviewed(request, null, failure)
                            }
                            events.send(result)
                        }
                    }
                }
                is SenderEvent.Reviewed -> {
                    deciding = false
                    event.failure?.let(::closeJoins)
                    if (event.admission != null) {
                        admission = if (admission.status == RoomStatus.CLOSED) event.admission.close() else event.admission
                        if (admission.status == RoomStatus.FULL) requestsWatcher.cancel()
                        val id = event.request.peer.id
                        peers[id] = SendingPeer(event.request.receiverDeviceName)
                        launch { sendToPeer(event.request, files, events) }
                    }
                }
                is SenderEvent.Connected -> peers[event.peerId]?.connected = true
                is SenderEvent.Progress -> peers[event.peerId]?.progress = event.progress
                is SenderEvent.Finished -> {
                    val done = peers.remove(event.peerId)
                    if (event.failure != null) lastPeerFailure = event.failure
                    else if (done != null) {
                        completed++
                        lastCompleted = done.apply { progress = progress?.copy(megabytesPerSecond = 0.0) }
                    }
                }
            }
            render()
        }
        if (completed > 0) Outcome(P2pPhase.COMPLETE, lastPeerFailure)
        else Outcome(P2pPhase.FAILED, lastPeerFailure ?: roomFailure)
    }

    private suspend fun sendToPeer(request: P2pPeerRequest, files: List<StagedFile>, events: Channel<SenderEvent>) {
        val handle = request.peer
        var connected = false
        val failure = try {
            webRtc.open(P2pRole.SENDER).use { peer ->
                val channel = negotiate(peer, handle)
                connected = true
                events.send(SenderEvent.Connected(handle.id))
                coroutineScope {
                    val mark = launch { signaling.markConnected(handle) }
                    try {
                        withPeerFailure(peer) {
                            transfer.send(channel, files, deviceName, request.receiverDeviceName) {
                                events.trySend(SenderEvent.Progress(handle.id, it))
                            }
                        }
                    } finally {
                        mark.cancel()
                    }
                }
            }
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            failureOf(error, P2pRole.SENDER, connected)
        } catch (_: LinkageError) {
            P2pFailure.DEVICE_UNAVAILABLE
        }
        events.send(SenderEvent.Finished(handle.id, failure))
        signaling.closePeer(handle)
    }

    private suspend fun receive(run: Session, otp: String, autoSave: Boolean): Outcome {
        if (autoSave && !storage.canReceiveUploads()) {
            throw P2pException("Downloads write permission is missing", P2pFailure.STORAGE_PERMISSION)
        }
        val join = signaling.requestJoin(otp, deviceName).also { run.joinedPeer = it.peer }
        _state.update { it.copy(phase = P2pPhase.WAITING_FOR_APPROVAL, peerDeviceName = join.senderDeviceName) }
        return when (signaling.awaitDecision(join)) {
            PeerStatus.APPROVED, PeerStatus.CONNECTED -> {
                _state.update { it.copy(phase = P2pPhase.CONNECTING) }
                webRtc.open(P2pRole.RECEIVER).use { peer ->
                    val channel = negotiate(peer, join.peer)
                    run.channelOpened = true
                    _state.update { it.copy(phase = P2pPhase.TRANSFERRING) }
                    val review = if (autoSave) null else reviewSession
                    withPeerFailure(peer) {
                        transfer.receive(channel, join.senderDeviceName, review, pendingFiles.value, onIncoming, ::reportProgress)
                    }
                    channel.awaitRemoteClose()
                }
                Outcome(P2pPhase.COMPLETE)
            }
            PeerStatus.REJECTED -> Outcome(P2pPhase.REJECTED, P2pFailure.SENDER_DECLINED)
            PeerStatus.REQUESTED -> Outcome(P2pPhase.FAILED, P2pFailure.INTERRUPTED)
        }
    }

    private suspend fun negotiate(peer: WebRtcPeer, handle: P2pPeerHandle): WebRtcDataChannel =
        withTimeoutOrNull(60_000) {
            withPeerFailure(peer) {
                coroutineScope {
                    val localIce = launch {
                        var index = 0
                        for (ice in peer.localCandidates) {
                            if (index >= FirebaseSignalingRepository.MAX_CANDIDATES) break
                            try {
                                signaling.publishCandidate(handle, index++, SignalingIceCandidate(
                                    sdpMid = ice.sdpMid, sdpMLineIndex = ice.sdpMLineIndex, candidate = ice.sdp,
                                ))
                            } catch (_: P2pException) {
                                // An unusable candidate need not abort the others.
                            }
                        }
                    }
                    val remote = launch { applyRemoteSignaling(peer, handle) }
                    try {
                        if (handle.role == P2pRole.SENDER) {
                            peer.createSenderChannel()
                            val offer = peer.createOffer()
                            peer.setLocal(offer)
                            signaling.publishSdp(handle, offer.description)
                        }
                        peer.awaitChannel()
                    } finally {
                        localIce.cancel()
                        remote.cancel()
                    }
                }
            }
        } ?: throw P2pException("Peer negotiation timed out")

    private suspend fun applyRemoteSignaling(peer: WebRtcPeer, handle: P2pPeerHandle) {
        val isSender = handle.role == P2pRole.SENDER
        val candidateKeys = HashSet<String>()
        var remoteSet = false
        signaling.observePeer(handle).collect { current ->
            if (current == null) throw P2pException("Peer left during negotiation", P2pFailure.INTERRUPTED)
            if (current.peerStatus?.canSignal != true) return@collect
            if (!remoteSet) {
                val sdp = (if (isSender) current.answerSdp else current.offerSdp) ?: return@collect
                peer.setRemote(if (isSender) SessionDescription.Type.ANSWER else SessionDescription.Type.OFFER, sdp)
                if (!isSender) {
                    val answer = peer.createAnswer()
                    peer.setLocal(answer)
                    signaling.publishSdp(handle, answer.description)
                }
                remoteSet = true
            }
            val candidates = (if (isSender) current.receiverCandidates else current.senderCandidates).orEmpty()
            for ((key, candidate) in candidates) {
                if (candidateKeys.size >= FirebaseSignalingRepository.MAX_CANDIDATES) break
                if (candidate.roomId == handle.room.roomId && candidate.isValid() && candidateKeys.add(key)) {
                    peer.addCandidate(IceCandidate(candidate.sdpMid, candidate.sdpMLineIndex, candidate.candidate))
                }
            }
        }
    }

    private suspend fun clearSignaling(run: Session) {
        run.hostRoom?.let { signaling.closeRoom(it) }
        run.joinedPeer?.let { signaling.closePeer(it) }
    }

    private fun failureOf(error: Exception, role: P2pRole, connected: Boolean): P2pFailure =
        ((error as? P2pException)?.failure ?: when {
            !connected -> P2pFailure.NETWORK
            error !is P2pException && (error is IOException || error is SecurityException) ->
                if (role == P2pRole.SENDER) P2pFailure.FILE_UNAVAILABLE else P2pFailure.STORAGE_UNAVAILABLE
            else -> P2pFailure.INTERRUPTED
        }).also { log.fine("Online operation ended with $it (${error.javaClass.simpleName})") }

    private fun reportProgress(progress: P2pTransferProgress) {
        _state.update { it.copy(phase = P2pPhase.TRANSFERRING, progress = progress, pendingReview = pendingFiles.value.isNotEmpty()) }
    }

    private fun refreshPendingFlag() { _state.update { it.copy(pendingReview = pendingFiles.value.isNotEmpty()) } }

    @Synchronized
    private fun finish(run: Session, outcome: Outcome) {
        if (active !== run) return
        active = null
        run.senderEvents.cancel()
        _state.update { it.copy(
            phase = outcome.phase, pairingCode = null, remainingSeconds = 0, incomingApprovalRequest = null, isClosing = false,
            failure = outcome.failure, pendingReview = pendingFiles.value.isNotEmpty(), outgoingFiles = emptyList(),
            roomStatus = null, connectedDevices = 0, transferringDevices = 0,
            progress = it.progress?.copy(megabytesPerSecond = 0.0),
        ) }
    }

    private fun unavailable(role: P2pRole, failure: P2pFailure): Boolean {
        _state.value = P2pSessionState(P2pPhase.FAILED, role, pendingReview = pendingFiles.value.isNotEmpty(), failure = failure)
        return false
    }

    private class Session(val id: Long) {
        lateinit var job: Job
        val foreground = CompletableDeferred<Boolean>()
        val senderEvents = Channel<SenderEvent>(Channel.UNLIMITED)
        @Volatile var stopReason: P2pFailure? = null
        var channelOpened = false
        var hostRoom: P2pRoomKey? = null
        var joinedPeer: P2pPeerHandle? = null
    }

    private class SendingPeer(val name: String) {
        var connected = false
        var progress: P2pTransferProgress? = null
    }

    private sealed interface SenderEvent {
        data class Tick(val seconds: Int) : SenderEvent
        data class RoomLost(val failure: P2pFailure) : SenderEvent
        data class Requests(val requests: List<P2pPeerRequest>) : SenderEvent
        data class Decide(val peerId: String, val approve: Boolean) : SenderEvent
        data class Reviewed(val request: P2pPeerRequest, val admission: RoomAdmission?, val failure: P2pFailure? = null) : SenderEvent
        data class Connected(val peerId: String) : SenderEvent
        data class Progress(val peerId: String, val progress: P2pTransferProgress) : SenderEvent
        data class Finished(val peerId: String, val failure: P2pFailure?) : SenderEvent
    }

    private data class Outcome(val phase: P2pPhase, val failure: P2pFailure? = null)

    private companion object {
        const val FOREGROUND_START_TIMEOUT_MS = 10_000L
        val log: Logger = Logger.getLogger("ShareLyOnline")
    }
}

private suspend fun <T> withPeerFailure(peer: WebRtcPeer, block: suspend () -> T): T = coroutineScope {
    val guard = launch { throw peer.failure.await() }
    try { block() } finally { guard.cancel() }
}
