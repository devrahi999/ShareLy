package com.sharely.share.p2p

import android.content.Context
import com.sharely.share.BuildConfig
import java.io.Closeable
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription

internal class WebRtcFactory(private val context: Context) {
    // Factory threads are shared; each approved receiver owns a separate connection and channel.
    private val factory by lazy {
        PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context).createInitializationOptions())
        PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    fun open(role: P2pRole) = WebRtcPeer(factory, configuration(), role)

    private fun configuration(): PeerConnection.RTCConfiguration {
        val servers = buildList {
            add(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
            add(PeerConnection.IceServer.builder("stun:stun.cloudflare.com:3478").createIceServer())
            val domain = BuildConfig.TURN_DOMAIN.trim()
            if (domain.isNotEmpty() && BuildConfig.TURN_USERNAME.isNotBlank() && BuildConfig.TURN_CREDENTIAL.isNotBlank()) {
                if (!TURN_HOST.matches(domain)) throw P2pException("TURN_DOMAIN should contain only the relay hostname.")
                add(PeerConnection.IceServer.builder(listOf(
                    "turn:$domain:80", "turn:$domain:443", "turn:$domain:80?transport=tcp", "turn:$domain:443?transport=tcp",
                )).setUsername(BuildConfig.TURN_USERNAME).setPassword(BuildConfig.TURN_CREDENTIAL).createIceServer())
            }
        }
        return PeerConnection.RTCConfiguration(servers).apply { sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN }
    }

    private companion object { val TURN_HOST = Regex("[A-Za-z0-9.-]{1,253}") }
}

/** Owns a native peer and channel for one session. Native callbacks only enqueue bounded work. */
internal class WebRtcPeer(
    factory: PeerConnectionFactory,
    config: PeerConnection.RTCConfiguration,
    private val role: P2pRole,
) : Closeable {
    private val closing = AtomicBoolean(false)
    private val channelRef = AtomicReference<WebRtcDataChannel?>()
    private val attached = CompletableDeferred<WebRtcDataChannel>()
    val failure = CompletableDeferred<P2pException>()
    val localCandidates = Channel<IceCandidate>(FirebaseSignalingRepository.MAX_CANDIDATES)

    private val connection = factory.createPeerConnection(config, object : PeerConnection.Observer {
        override fun onIceCandidate(candidate: IceCandidate) { localCandidates.trySend(candidate) }
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState) {
            if (state == PeerConnection.IceConnectionState.FAILED) reportConnectionLost("Could not maintain the connection to the other device.")
        }
        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState) {
            if (newState == PeerConnection.PeerConnectionState.FAILED) reportConnectionLost("Could not connect to the other device.")
        }
        override fun onDataChannel(channel: DataChannel) {
            if (role == P2pRole.RECEIVER) attachChannel(channel) else rejectChannel(channel)
        }
        override fun onSignalingChange(newState: PeerConnection.SignalingState) = Unit
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState) = Unit
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>) = Unit
        override fun onAddStream(stream: MediaStream) = Unit
        override fun onRemoveStream(stream: MediaStream) = Unit
        override fun onRenegotiationNeeded() = Unit // One data channel, no media tracks or renegotiation.
    }) ?: throw P2pException("Could not start WebRTC on this device", P2pFailure.DEVICE_UNAVAILABLE)

    fun createSenderChannel() {
        check(role == P2pRole.SENDER)
        val options = DataChannel.Init().apply {
            ordered = true
            maxRetransmits = -1
            maxRetransmitTimeMs = -1
        }
        attachChannel(connection.createDataChannel(P2pProtocol.CHANNEL_LABEL, options)
            ?: throw P2pException("Could not create a data channel."))
    }

    private fun attachChannel(raw: DataChannel) {
        if (closing.get() || raw.label() != P2pProtocol.CHANNEL_LABEL || channelRef.get() != null) {
            rejectChannel(raw)
            return
        }
        val channel = WebRtcDataChannel(raw, ::reportFailure)
        if (!channelRef.compareAndSet(null, channel)) {
            rejectChannel(raw)
            return
        }
        // Attach before returning the native onDataChannel callback; the first frame can arrive immediately.
        channel.listen()
        attached.complete(channel)
    }

    suspend fun awaitChannel(): WebRtcDataChannel = attached.await().also { it.awaitOpen() }

    suspend fun createOffer() = createDescription(offer = true)
    suspend fun createAnswer() = createDescription(offer = false)

    private suspend fun createDescription(offer: Boolean): SessionDescription = suspendCancellableCoroutine { continuation ->
        val observer = object : SdpCallbacks() {
            override fun onCreateSuccess(description: SessionDescription) { continuation.resume(description) }
            override fun onCreateFailure(error: String) {
                continuation.resumeWithException(P2pException("Could not prepare the WebRTC connection."))
            }
        }
        if (offer) connection.createOffer(observer, MediaConstraints()) else connection.createAnswer(observer, MediaConstraints())
    }

    suspend fun setLocal(description: SessionDescription) = applyDescription(description, local = true)

    suspend fun setRemote(type: SessionDescription.Type, sdp: String) {
        if (sdp.length !in 1..FirebaseSignalingRepository.MAX_SDP_LENGTH || !sdp.startsWith("v=0")) badDescription()
        val media = sdp.lineSequence().filter { it.startsWith("m=") }.singleOrNull()
        if (media == null || !media.startsWith("m=application ") || !media.contains("DTLS/SCTP")) badDescription()
        applyDescription(SessionDescription(type, sdp), local = false)
    }

    private suspend fun applyDescription(description: SessionDescription, local: Boolean): Unit = suspendCancellableCoroutine { continuation ->
        val observer = object : SdpCallbacks() {
            override fun onSetSuccess() { continuation.resume(Unit) }
            override fun onSetFailure(error: String) { continuation.resumeWithException(P2pException("Could not negotiate the data channel.")) }
        }
        if (local) connection.setLocalDescription(observer, description) else connection.setRemoteDescription(observer, description)
    }

    fun addCandidate(candidate: IceCandidate) {
        // Stale/unusable network candidates are normal. Other candidates may still connect.
        connection.addIceCandidate(candidate)
    }

    private fun reportFailure(message: String) {
        if (!closing.get()) failure.complete(P2pException(message))
    }

    private fun reportConnectionLost(message: String) {
        if (!closing.get()) failure.complete(OnlineConnectionLost(message))
    }

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        localCandidates.cancel()
        try {
            connection.close()
        } finally {
            try {
                channelRef.getAndSet(null)?.release()
            } finally {
                connection.dispose()
            }
        }
    }

    private fun rejectChannel(channel: DataChannel) {
        try { channel.close() } finally { channel.dispose() }
    }

    private fun badDescription(): Nothing = throw P2pException("The other device sent an invalid data-channel description.")
}

internal class WebRtcDataChannel(private val channel: DataChannel, private val reportFailure: (String) -> Unit) : P2pDataTransport {
    // One acknowledged 4 MiB window plus control frames. Never retain a JNI-owned ByteBuffer.
    private val incoming = Channel<P2pProtocol.Frame>((P2pProtocol.MAX_BUFFERED_BYTES / P2pProtocol.CHUNK_BYTES).toInt() + 4)
    private val opened = CompletableDeferred<Unit>()
    private val closed = CompletableDeferred<Unit>()

    fun listen() {
        channel.registerObserver(object : DataChannel.Observer {
            override fun onStateChange() = readState()
            override fun onBufferedAmountChange(previousAmount: Long) = Unit
            override fun onMessage(buffer: DataChannel.Buffer) {
                val source = buffer.data
                val limit = if (buffer.binary) P2pProtocol.CHUNK_BYTES else P2pProtocol.MAX_CONTROL_BYTES
                if (source.remaining() !in 1..limit) {
                    reportFailure("The other device sent an oversized or empty frame.")
                    return
                }
                val bytes = ByteArray(source.remaining()).also { source.get(it) }
                val result = incoming.trySend(P2pProtocol.Frame(bytes, buffer.binary))
                if (!result.isSuccess && !result.isClosed) reportFailure("The other device exceeded the receive window.")
            }
        })
        readState()
    }

    private fun readState() {
        when (channel.state()) {
            DataChannel.State.OPEN -> opened.complete(Unit)
            DataChannel.State.CLOSED -> {
                incoming.close() // Keep any queued acknowledgements readable after the peer closes.
                opened.completeExceptionally(OnlineConnectionLost("The data channel closed before connecting."))
                closed.complete(Unit)
            }
            else -> Unit
        }
    }

    suspend fun awaitOpen() = opened.await()

    suspend fun awaitRemoteClose() {
        // Let the final acknowledgement reach the sender before disposing our native peer.
        withTimeoutOrNull(6_000) { closed.await() }
    }

    override fun checkOpen() {
        if (closed.isCompleted) disconnected()
    }

    override suspend fun send(frame: P2pProtocol.Frame) {
        val sent = withTimeoutOrNull(P2pProtocol.STALL_MILLIS) {
            while (channel.bufferedAmount() > P2pProtocol.MAX_BUFFERED_BYTES - frame.bytes.size) {
                if (channel.state() != DataChannel.State.OPEN) disconnected()
                delay(20)
            }
            if (channel.state() != DataChannel.State.OPEN) disconnected()
            channel.send(DataChannel.Buffer(ByteBuffer.wrap(frame.bytes), frame.binary))
        }
        if (sent != true) throw OnlineConnectionLost("The data channel could not send a transfer frame.")
    }

    override suspend fun receive(timeoutMillis: Long): P2pProtocol.Frame {
        val frame = withTimeoutOrNull(timeoutMillis) { incoming.receiveCatching() }
            ?: throw OnlineConnectionLost("The other device stopped responding.")
        return frame.getOrNull() ?: disconnected()
    }

    fun release() {
        incoming.cancel()
        try { channel.unregisterObserver() } finally { channel.dispose() }
    }

    private fun disconnected(): Nothing = throw OnlineConnectionLost("The other device disconnected before the transfer finished.")
}

private abstract class SdpCallbacks : SdpObserver {
    override fun onCreateSuccess(description: SessionDescription) = Unit
    override fun onSetSuccess() = Unit
    override fun onCreateFailure(error: String) = Unit
    override fun onSetFailure(error: String) = Unit
}
