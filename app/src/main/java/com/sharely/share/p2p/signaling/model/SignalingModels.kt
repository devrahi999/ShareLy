package com.sharely.share.p2p.signaling.model

import com.google.firebase.database.IgnoreExtraProperties

@IgnoreExtraProperties
internal data class SignalingPeer(
    val roomId: String? = null,
    val receiverDeviceName: String? = null,
    val status: String? = null,
    val offerSdp: String? = null,
    val answerSdp: String? = null,
    val senderCandidates: Map<String, SignalingIceCandidate>? = null,
    val receiverCandidates: Map<String, SignalingIceCandidate>? = null,
)

@IgnoreExtraProperties
internal data class SignalingIceCandidate(
    val roomId: String? = null,
    val sdpMid: String? = null,
    val sdpMLineIndex: Int = -1,
    val candidate: String? = null,
)
