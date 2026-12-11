package com.sharely.share.ui.main

import android.view.LayoutInflater
import android.view.View
import androidx.core.text.BidiFormatter
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.children
import androidx.core.view.isVisible
import com.sharely.share.R
import com.sharely.share.data.ShareSession
import com.sharely.share.databinding.ItemNearbyProgressBinding
import com.sharely.share.databinding.ItemRadarOverflowBinding
import com.sharely.share.databinding.ItemRadarPeerBinding
import com.sharely.share.databinding.SectionNearbyTransferBinding
import com.sharely.share.databinding.TabShareBinding
import com.sharely.share.nearby.NearbyPeer
import com.sharely.share.nearby.NearbyPhase
import com.sharely.share.nearby.NearbySendState
import com.sharely.share.server.TransferDirection
import com.sharely.share.ui.view.OrbitSlots
import com.sharely.share.ui.view.onBouncyClick
import java.text.NumberFormat

internal class NearbyPanel(
    private val home: TabShareBinding,
    sendTransfer: SectionNearbyTransferBinding,
    private val sendTo: (NearbyPeer) -> Unit,
    private val showAll: () -> Unit,
    cancel: () -> Unit,
) {
    private val context get() = home.root.context
    private val transfers = listOf(home.nearbyTransfer, sendTransfer)
    private val percent = NumberFormat.getPercentInstance(context.resources.configuration.locales[0])
    private val bidi = BidiFormatter.getInstance()
    private var senderBusy = false
    private var active = false

    init {
        transfers.forEach { it.nearbyCancelSend.onBouncyClick(cancel) }
    }

    fun renderPeers(peers: List<NearbyPeer>) {
        val inflater = LayoutInflater.from(context)
        home.nearbyOrbit.removeAllViews()
        for (item in nearbyOrbitItems(peers)) {
            when (item) {
                is NearbyOrbitItem.Device -> ItemRadarPeerBinding.inflate(inflater, home.nearbyOrbit, true).apply {
                    peerName.text = item.peer.deviceName
                    root.onNearbyClick(item.peer.deviceName) { sendTo(item.peer) }
                }
                is NearbyOrbitItem.More -> ItemRadarOverflowBinding.inflate(inflater, home.nearbyOrbit, true).apply {
                    moreCount.text = context.getString(R.string.nearby_more_count, item.hidden)
                    root.asNearbyButton(context.getString(R.string.nearby_more_description, item.hidden), showAll)
                }
            }
        }
        renderDiscovery()
    }

    fun renderSession(session: ShareSession) {
        active = session is ShareSession.Active
        home.nearbySearchHint.setText(if (session is ShareSession.Active && session.lan.prefix !in 1..31)
            R.string.nearby_no_lan else R.string.nearby_searching)
        renderDiscovery()
    }

    private fun renderDiscovery() {
        val found = home.nearbyOrbit.childCount > 0
        home.nearbyOrbit.isVisible = active && found
        home.nearbySearchHint.isVisible = active && !found
        renderButtons()
    }

    fun renderSender(state: NearbySendState?) {
        val phase = state?.phase
        senderBusy = phase?.running == true
        renderButtons()
        val message = when (phase) {
            NearbyPhase.PREPARING -> R.string.nearby_preparing
            NearbyPhase.WAITING -> R.string.nearby_awaiting
            NearbyPhase.RECONNECTING -> R.string.nearby_reconnecting
            NearbyPhase.SENDING, null -> null
            NearbyPhase.DELIVERED -> R.string.nearby_delivered
            NearbyPhase.REVIEW -> R.string.nearby_for_review
            NearbyPhase.DECLINED -> R.string.nearby_declined
            NearbyPhase.EXPIRED -> R.string.nearby_expired
            NearbyPhase.BUSY -> R.string.nearby_busy
            NearbyPhase.UNAVAILABLE -> R.string.nearby_unavailable
            NearbyPhase.FAILED -> R.string.nearby_failed
            NearbyPhase.STORAGE -> R.string.nearby_storage
            NearbyPhase.TOO_LARGE -> R.string.nearby_too_large
            NearbyPhase.CANCELED -> R.string.nearby_canceled
            NearbyPhase.PRIVATE_UNSUPPORTED -> R.string.private_nearby_unavailable
        }
        val color = when (phase) {
            NearbyPhase.DELIVERED, NearbyPhase.REVIEW -> R.color.color_telemetry
            NearbyPhase.PREPARING, NearbyPhase.WAITING, NearbyPhase.BUSY -> R.color.color_amber_text
            NearbyPhase.CANCELED, NearbyPhase.SENDING, null -> R.color.color_text_primary
            else -> R.color.color_danger
        }
        val text = if (message != null && state != null) context.getString(message, bidi.unicodeWrap(state.peer.deviceName)) else null
        transfers.forEach { ui ->
            ui.nearbyCancelSend.isVisible = senderBusy
            ui.nearbyTransferState.isVisible = text != null
            ui.nearbyTransferState.text = text
            ui.nearbyTransferState.setTextColor(context.getColor(color))
            ui.showIfInUse()
        }
    }

    fun renderProgress(samples: List<TransferSample>) {
        val messages = samples.map { sample ->
            val total = sample.transfer.totalBytes ?: 0L
            val fraction = if (total > 0) sample.bytes.toDouble() / total else 1.0
            val device = bidi.unicodeWrap(sample.transfer.displayName ?: context.getString(R.string.this_device))
            val direction = if (sample.transfer.direction == TransferDirection.UPLOAD) R.string.nearby_receiving else R.string.nearby_sending
            context.getString(direction, device) to context.getString(R.string.nearby_meter,
                percent.format(fraction.coerceIn(0.0, 1.0)), sample.bytesPerSecond / 1_000_000.0)
        }
        transfers.forEach { ui ->
            val rows = ui.nearbyTransferProgress
            while (rows.childCount > messages.size) rows.removeViewAt(rows.childCount - 1)
            messages.forEachIndexed { index, (title, rate) ->
                val row = if (index == rows.childCount) ItemNearbyProgressBinding.inflate(LayoutInflater.from(context), rows, true)
                    else ItemNearbyProgressBinding.bind(rows.getChildAt(index))
                if (row.nearbyProgressPeer.text != title) row.nearbyProgressPeer.text = title
                if (row.nearbyProgressRate.text != rate) row.nearbyProgressRate.text = rate
            }
            rows.isVisible = messages.isNotEmpty()
            ui.showIfInUse()
        }
    }

    private fun renderButtons() = home.nearbyOrbit.children.forEach {
        // The overflow can still be browsed while a transfer is running.
        it.isEnabled = active && (!senderBusy || it.findViewById<View>(R.id.moreCount) != null)
        it.alpha = if (it.isEnabled) 1f else 0.55f
    }

    private fun SectionNearbyTransferBinding.showIfInUse() {
        root.isVisible = nearbyTransferState.isVisible || nearbyCancelSend.isVisible || nearbyTransferProgress.isVisible
    }
}

internal fun View.onNearbyClick(deviceName: String, action: () -> Unit) =
    asNearbyButton(context.getString(R.string.nearby_peer_description, BidiFormatter.getInstance().unicodeWrap(deviceName)), action)

private fun View.asNearbyButton(label: String, action: () -> Unit) {
    contentDescription = label
    ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = "android.widget.Button"
        }
    })
    onBouncyClick(action)
}

internal sealed interface NearbyOrbitItem {
    data class Device(val peer: NearbyPeer) : NearbyOrbitItem
    data class More(val hidden: Int) : NearbyOrbitItem
}

internal fun nearbyOrbitItems(peers: List<NearbyPeer>): List<NearbyOrbitItem> {
    val max = OrbitSlots.CAPACITY
    if (peers.size <= max) return peers.map { NearbyOrbitItem.Device(it) }
    return peers.take(max - 1).map { NearbyOrbitItem.Device(it) } + NearbyOrbitItem.More(peers.size - max + 1)
}
