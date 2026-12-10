package com.sharely.share.ui.main

import android.text.format.Formatter
import android.view.animation.AnimationUtils
import androidx.core.view.isVisible
import com.sharely.share.R
import com.sharely.share.ShareLyApp.IncomingNotice
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.databinding.LiveIncomingBannerBinding
import com.sharely.share.ui.view.dp
import com.sharely.share.ui.view.motionEnabled
import com.sharely.share.ui.view.onBouncyClick

internal class IncomingBanner(
    private val binding: LiveIncomingBannerBinding,
    dismiss: (IncomingNotice) -> Unit,
    onAction: (IncomingReceipt) -> Unit,
) {
    private var showing: IncomingNotice? = null
    private val context get() = binding.root.context

    init {
        binding.dismissIncoming.onBouncyClick { showing?.let(dismiss) }
        binding.incomingAction.onBouncyClick {
            val current = showing ?: return@onBouncyClick
            dismiss(current)
            onAction(current.receipt)
        }
    }

    fun render(notice: IncomingNotice?) = with(binding) {
        if (showing === notice) return@with
        val entering = showing == null
        showing = notice
        root.animate().cancel()
        val offset = -root.dp(16f)
        if (notice == null) {
            incomingAction.isEnabled = false
            dismissIncoming.isEnabled = false
            if (!motionEnabled()) root.isVisible = false else root.animate().alpha(0f).translationY(offset)
                .setInterpolator(AnimationUtils.loadInterpolator(context, R.interpolator.surface_exit)).setDuration(140L)
                .withEndAction { if (showing == null) root.isVisible = false }.start()
            return@with
        }
        val batch = notice.receipt
        incomingSender.text = context.getString(R.string.incoming_banner_from, batch.senderDevice)
        incomingSummary.text = if (batch.fileCount == 1) batch.firstFileName else context.getString(
            R.string.incoming_banner_summary,
            root.resources.getQuantityString(R.plurals.queue_files, batch.fileCount, batch.fileCount),
            Formatter.formatShortFileSize(context, batch.totalBytes),
        )
        incomingAction.setText(if (batch.needsReview) R.string.incoming_review else R.string.history_open)
        incomingAction.isEnabled = true
        dismissIncoming.isEnabled = true
        root.isVisible = true
        if (entering && motionEnabled()) {
            root.alpha = 0f
            root.translationY = offset
            root.animate().alpha(1f).translationY(0f)
                .setInterpolator(AnimationUtils.loadInterpolator(context, R.interpolator.surface_enter)).setDuration(220L).start()
        } else {
            root.alpha = 1f
            root.translationY = 0f
        }
    }
}
