package com.sharely.share.ui.main

import android.os.SystemClock
import android.text.format.DateUtils
import android.text.format.Formatter
import android.widget.TextView
import androidx.core.view.isVisible
import com.sharely.share.R
import com.sharely.share.data.ShareSession
import com.sharely.share.databinding.TabSendBinding
import com.sharely.share.databinding.TabShareBinding
import com.sharely.share.server.ActiveTransfer
import com.sharely.share.server.TransferDirection
import java.text.NumberFormat
import kotlinx.coroutines.delay

/** Samples atomic byte counters only while Home or Send is visible. */
internal class DashboardTelemetry(
    private val home: TabShareBinding,
    private val send: TabSendBinding,
    private val onNearbySamples: (List<TransferSample>) -> Unit,
) {
    private val context get() = home.root.context
    private val percent = NumberFormat.getPercentInstance(context.resources.configuration.locales[0])

    suspend fun watch(session: ShareSession.Active?) {
        if (session == null) {
            render(online = false, sessions = emptyList(), samples = emptyList())
            return
        }
        val sampler = TransferRateSampler()
        while (true) {
            val samples = sampler.sample(session.transfers.active.value, SystemClock.elapsedRealtime())
            render(online = true, sessions = session.browsers.recent(), samples = samples)
            delay(500L)
        }
    }

    private fun render(online: Boolean, sessions: List<String>, samples: List<TransferSample>) {
        val others = sessions.size - 1
        val browsers = when (sessions.size) {
            0 -> context.getString(R.string.browsers_none)
            1 -> context.getString(R.string.browser_active_label, sessions.single())
            else -> context.resources.getQuantityString(R.plurals.browser_other_tabs, others, sessions.last(), others)
        }
        val rate = samples.sumOf(TransferSample::bytesPerSecond)
        val speed = rate.takeIf { it > 0 }?.let { context.getString(R.string.transfer_rate, size(it)) }
        val browserSpeed = samples.filterNot { it.transfer.nearby }.sumOf(TransferSample::bytesPerSecond)
        val browserLabel = if (browserSpeed == 0L) browsers else context.getString(R.string.browser_summary_format, browsers,
            context.getString(R.string.transfer_rate, size(browserSpeed)))
        home.browsersButton.setIfChanged(browserLabel)
        onNearbySamples(samples.filter { it.transfer.nearby })

        val active = samples.isNotEmpty()
        val sample = samples.singleOrNull()
        val transfer = sample?.transfer
        val upload = transfer?.direction == TransferDirection.UPLOAD
        val bytes = samples.sumOf(TransferSample::bytes)
        // Multipart Content-Length includes its envelope, not just file bytes. Do not show it as a file total.
        val total = transfer?.totalBytes?.takeIf { it > 0L && (!upload || transfer.nearby) }
        val fraction = total?.let { (bytes.toDouble() / it).coerceIn(0.0, 1.0) }
        send.transferRing.show(if (active) fraction?.toFloat() else 0f)
        send.transferPercent.setIfChanged(fraction?.let(percent::format) ?: context.getString(R.string.not_available_dash))
        send.transferSpeed.isVisible = speed != null
        if (speed != null) send.transferSpeed.setIfChanged(speed)
        send.transferState.setIfChanged(context.getString(when {
            !online -> R.string.transfer_standby
            !active -> R.string.transfer_idle
            upload -> R.string.transfer_uploading
            else -> R.string.transfer_streaming
        }))
        send.transferState.setTextColor(context.getColor(if (active) R.color.color_amber_text else R.color.color_text_secondary))

        send.transferTitle.setIfChanged(when {
            !active -> context.getString(R.string.transfer_none)
            transfer == null -> context.getString(R.string.transfer_multiple, samples.size)
            upload -> context.getString(R.string.transfer_incoming_files)
            else -> transfer.displayName ?: context.getString(R.string.transfer_staged_file)
        })
        send.transferMeta.setIfChanged(when {
            !active -> context.getString(R.string.send_file_intro)
            total == null -> context.getString(R.string.transfer_bytes, size(bytes))
            else -> {
                val count = context.getString(R.string.transfer_known_total, size(bytes), size(total))
                if (rate > 0 && bytes < total) {
                    val remaining = (total - bytes - 1) / rate + 1
                    context.getString(R.string.transfer_eta, count, DateUtils.formatElapsedTime(remaining))
                } else count
            }
        })
    }

    private fun size(bytes: Long) = Formatter.formatShortFileSize(context, bytes)

    private fun TextView.setIfChanged(value: String) {
        if (text != value) text = value
    }
}

internal data class TransferSample(val transfer: ActiveTransfer, val bytes: Long, val bytesPerSecond: Long)

internal class TransferRateSampler {
    private var previous: List<TransferSample> = emptyList()
    private var sampledAt = 0L

    fun sample(active: List<ActiveTransfer>, nowMillis: Long): List<TransferSample> {
        val interval = nowMillis - sampledAt
        val last = previous.associateBy(TransferSample::transfer)
        return active.map { transfer ->
            val bytes = transfer.bytesTransferred
            val rate = last[transfer]?.takeIf { interval > 0 }?.let {
                ((bytes - it.bytes).coerceAtLeast(0L) * 1000.0 / interval).toLong()
            } ?: 0L
            TransferSample(transfer, bytes, rate)
        }.also { previous = it; sampledAt = nowMillis }
    }
}
