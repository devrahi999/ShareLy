package com.sharely.share.ui.main

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import com.sharely.share.R
import com.sharely.share.data.ShareMode
import com.sharely.share.data.canShareViewOnce
import com.sharely.share.data.repository.OnlineDraft
import com.sharely.share.data.repository.OnlineFileQueue
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.databinding.ItemStagedFileBinding
import com.sharely.share.databinding.TabOnlineBinding
import com.sharely.share.p2p.CodeExpiry
import com.sharely.share.p2p.P2pOtp
import com.sharely.share.p2p.P2pPhase
import com.sharely.share.p2p.P2pRole
import com.sharely.share.p2p.P2pSendOptions
import com.sharely.share.p2p.P2pSessionState
import com.sharely.share.p2p.RoomStatus
import com.sharely.share.p2p.WebRtcP2PManager
import com.sharely.share.ui.view.onBouncyClick

/** Activity-local view state. The room, foreground lifetime, and verified files belong to the process. */
internal class OnlinePanel(
    private val binding: TabOnlineBinding,
    private val queue: OnlineFileQueue,
    private val transfers: WebRtcP2PManager,
    restoredControls: Bundle?,
    onAddFiles: () -> Unit,
    onAddApps: () -> Unit,
    onManageQueue: () -> Unit,
    onReview: () -> Unit,
    private val onModeChanged: () -> Unit,
    private val requestNotifications: () -> Unit,
    private val hideKeyboard: (View) -> Unit,
) {
    private val context get() = binding.root.context
    private val clipboard get() = context.getSystemService(ClipboardManager::class.java)
    private var state = transfers.state.value
    private var draft = queue.state.value
    private val customRange = P2pSendOptions.MIN_CUSTOM_LIMIT..P2pSendOptions.MAX_CUSTOM_LIMIT
    private var maxReceivers = restoredControls?.getInt(STATE_LIMIT, 1) ?: state.sendOptions?.maxReceivers ?: 1
    private var customDeviceCount = (restoredControls?.getInt(STATE_CUSTOM_LIMIT, P2pSendOptions.DEFAULT_CUSTOM_LIMIT)
        ?: maxReceivers.takeIf { it in customRange } ?: P2pSendOptions.DEFAULT_CUSTOM_LIMIT).coerceIn(customRange)
    private var expiry = CodeExpiry.entries.firstOrNull { it.name == restoredControls?.getString(STATE_EXPIRY) }
        ?: state.sendOptions?.expiry ?: CodeExpiry.FIVE_MINUTES
    private var shownSelection: Pair<List<StagedFile>, Boolean>? = null
    private var shownCode: String? = null
    var mode = P2pRole.SENDER
        private set

    init {
        binding.sendMode.onBouncyClick { selectMode(P2pRole.SENDER, cancelActive = true) }
        binding.receiveMode.onBouncyClick { selectMode(P2pRole.RECEIVER, cancelActive = true) }
        binding.reviewPending.onBouncyClick(onReview)
        binding.onlineStatus.cancelSession.onBouncyClick { transfers.cancel(state.runId) }
        with(binding.sendOnlinePanel) {
            addFiles.onBouncyClick(onAddFiles)
            addApps.onBouncyClick(onAddApps)
            manageQueue.onBouncyClick(onManageQueue)
            sendPrivacy.privacyToggle.onBouncyClick { if (!transfers.state.value.phase.isRunning) queue.toggleViewOnce() }
            generateCode.onBouncyClick {
                val ids = draft.files.map(StagedFile::id)
                if (ids.isNotEmpty() && transfers.startSending(ids, sendOptions(), draft.viewOnce)) requestNotifications()
            }
            copyCode.onBouncyClick(::copyCode)
            shareCode.onBouncyClick(::shareCode)
            cancelRoom.onBouncyClick { transfers.cancel(state.runId) }
        }
        bindOptions()
        with(binding.receiveOnlinePanel) {
            codeInput.doAfterTextChanged { inputMessage.isVisible = false }
            pasteCode.onBouncyClick {
                val clip = clipboard?.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
                val code = P2pOtp.fromClipboard(clip)
                if (code == null) showInputMessage(R.string.online_clipboard_invalid) else {
                    codeInput.setText(code)
                    codeInput.setSelection(code.length)
                }
            }
            connectReceive.onBouncyClick(::connect)
            codeInput.setOnEditorActionListener { _, action, _ ->
                if (action != EditorInfo.IME_ACTION_DONE) false else {
                    connect()
                    true
                }
            }
        }
        render(state)
    }

    fun selectMode(next: P2pRole, cancelActive: Boolean = false) {
        if (mode == next) return
        if (mode == P2pRole.RECEIVER) blurInput()
        if (cancelActive) {
            val current = transfers.state.value
            if (current.phase.isRunning && current.role != next) transfers.cancel(current.runId)
        }
        mode = next
        onModeChanged()
        binding.receiveOnlinePanel.inputMessage.isVisible = false
        render(transfers.state.value)
    }

    fun blurInput() = hideKeyboard(binding.receiveOnlinePanel.codeInput)

    fun voiceOptions(): P2pSendOptions? = sendOptions().takeIf {
        mode == P2pRole.SENDER && !transfers.state.value.phase.isRunning
    }

    private fun sendOptions() = P2pSendOptions(maxReceivers, expiry)

    fun saveControls() = Bundle().apply {
        putInt(STATE_LIMIT, maxReceivers)
        putInt(STATE_CUSTOM_LIMIT, customDeviceCount)
        putString(STATE_EXPIRY, expiry.name)
    }

    private fun bindOptions() = with(binding.sendOnlinePanel.optionsPanel) {
        val choices = listOf(
            fiveMinutes to CodeExpiry.FIVE_MINUTES, fifteenMinutes to CodeExpiry.FIFTEEN_MINUTES,
            thirtyMinutes to CodeExpiry.THIRTY_MINUTES, oneHour to CodeExpiry.ONE_HOUR, noLimit to CodeExpiry.NO_LIMIT,
        )
        fun renderOptions() {
            val custom = maxReceivers in customRange
            oneDevice.isSelected = maxReceivers == 1
            customLimit.isSelected = custom
            unlimited.isSelected = maxReceivers == P2pSendOptions.UNLIMITED
            limitStepper.isVisible = custom
            limitValue.text = deviceLimit(customDeviceCount)
            decreaseLimit.isEnabled = customDeviceCount > customRange.first
            increaseLimit.isEnabled = customDeviceCount < customRange.last
            choices.forEach { (pill, option) -> pill.isSelected = expiry == option }
        }
        fun step(delta: Int) {
            customDeviceCount = (customDeviceCount + delta).coerceIn(customRange)
            maxReceivers = customDeviceCount
            renderOptions()
        }
        oneDevice.onBouncyClick { maxReceivers = 1; renderOptions() }
        customLimit.onBouncyClick { maxReceivers = customDeviceCount; renderOptions() }
        unlimited.onBouncyClick { maxReceivers = P2pSendOptions.UNLIMITED; renderOptions() }
        decreaseLimit.onBouncyClick { step(-1) }
        increaseLimit.onBouncyClick { step(1) }
        choices.forEach { (pill, option) -> pill.onBouncyClick { expiry = option; renderOptions() } }
        renderOptions()
    }

    private fun deviceLimit(limit: Int) = if (limit == P2pSendOptions.UNLIMITED) context.getString(R.string.online_limit_unlimited)
        else context.resources.getQuantityString(R.plurals.online_device_limit, limit, limit)

    fun renderQueue(next: OnlineDraft) {
        draft = next
        render(transfers.state.value)
    }

    private fun renderSelection(files: List<StagedFile>, editable: Boolean) = with(binding.sendOnlinePanel) {
        val selection = files to editable
        if (shownSelection == selection) return@with
        shownSelection = selection
        onlineQueueSummary.text = context.queueSummary(files, useMegabytes = true)
        queueControls.isVisible = editable
        onlineQueueEmpty.isVisible = editable && files.isEmpty()
        onlineQueuePreview.isVisible = files.isNotEmpty()
        manageQueue.isVisible = editable && files.isNotEmpty()
        onlineQueuePreview.removeAllViews()
        val inflater = LayoutInflater.from(context)
        val rows = if (editable) files.take(2) else files
        rows.forEach { file ->
            ItemStagedFileBinding.inflate(inflater, onlineQueuePreview, true).apply {
                root.setBackgroundResource(R.drawable.bg_tonal_row)
                render(file)
                removeButton.isVisible = editable
                if (editable) removeButton.onBouncyClick { queue.remove(file.id) }
            }
        }
    }

    fun renderPending(count: Int) = with(binding.reviewPending) {
        isVisible = count > 0
        if (count > 0) setTextIfChanged(context.getString(R.string.incoming_pending_badge, count))
    }

    fun render(next: P2pSessionState) = with(binding) {
        state = next
        val sending = mode == P2pRole.SENDER
        val running = state.phase.isRunning
        val switching = running && state.role != mode
        val closing = switching || state.isClosing
        val code = state.visibleSendCode.takeIf { sending && !closing }
        if (shownCode != code) {
            shownCode = code
            if (code != null) root.post { if (shownCode == code) root.scrollTo(0, 0) }
        }
        sendMode.isSelected = sending
        receiveMode.isSelected = !sending
        receiveOnlinePanel.root.isVisible = !sending && !running
        with(sendOnlinePanel) {
            root.isVisible = sending && !switching
            generateCard.isVisible = !running
            val supported = !draft.viewOnce || draft.files.all { it.canShareViewOnce() }
            generateCode.isEnabled = !running && draft.files.isNotEmpty() && supported
            codeCard.isVisible = code != null
            val voice = running && state.outgoingMode == ShareMode.VOICE_NOTE
            queueCard.isVisible = !voice
            voiceShareLabel.isVisible = voice
            if (root.isVisible) {
                val locked = state.lockedFiles
                if (!voice) renderSelection(locked ?: draft.files, editable = locked == null)
                val viewOnce = if (locked == null) draft.viewOnce else state.outgoingMode == ShareMode.VIEW_ONCE
                sendPrivacy.root.isVisible = locked == null || viewOnce
                sendPrivacy.renderPrivacy(viewOnce, editable = locked == null, hint = when {
                    locked == null && !supported -> R.string.view_once_unsupported
                    viewOnce -> R.string.view_once_online_hint
                    else -> null
                })
            }
            if (code != null) {
                val grouped = code.chunked(3).joinToString(" ")
                if (activeCode.text != grouped) {
                    activeCode.text = grouped
                    activeCode.contentDescription = context.getString(R.string.online_code_description, grouped)
                }
                codeActions.isVisible = state.shareableSendCode != null
                receiverLimitPill.setTextIfChanged(deviceLimit(state.sendOptions?.maxReceivers ?: 1))
                val seconds = state.remainingSeconds
                val closed = state.roomStatus == RoomStatus.CLOSED
                countdown.setTextColor(context.getColor(if (seconds == null && !closed) R.color.color_telemetry else R.color.color_amber_text))
                countdown.setTextIfChanged(when {
                    seconds == 0 -> context.getString(R.string.online_code_expired)
                    closed -> context.getString(R.string.online_code_closed)
                    seconds == null -> context.getString(R.string.online_active_until_stopped)
                    else -> {
                        val time = if (state.sendOptions?.expiry == CodeExpiry.ONE_HOUR) {
                            context.getString(R.string.online_countdown_hours, seconds / 3_600, seconds / 60 % 60, seconds % 60)
                        } else context.getString(R.string.online_countdown, seconds / 60, seconds % 60)
                        context.getString(R.string.online_expires, time)
                    }
                })
                joinStatus.isVisible = state.roomStatus == RoomStatus.FULL || (closed && state.phase != P2pPhase.WAITING_FOR_RECEIVER)
                joinStatus.setTextIfChanged(context.getString(if (closed) R.string.online_finishing_transfers else R.string.online_error_device_limit))
                liveDevices.setTextIfChanged(context.getString(R.string.online_live_devices, state.connectedDevices, state.transferringDevices))
            }
        }
        with(onlineStatus) {
            root.isVisible = running || (state.phase != P2pPhase.IDLE && state.role == mode)
            cancelSession.isVisible = running && !closing && code == null
            cancelSession.setText(if (sending) R.string.online_stop_session else R.string.online_cancel_transfer)
            if (root.isVisible) renderStatus(closing)
        }
    }

    private fun renderStatus(closing: Boolean) = with(binding.onlineStatus) {
        val sender = state.role == P2pRole.SENDER
        val progress = state.progress?.takeUnless { closing }
        val label = if (closing) R.string.online_closing_session else when (state.phase) {
            P2pPhase.IDLE -> return@with
            P2pPhase.PREPARING -> when {
                !sender -> R.string.online_connecting_room
                state.peerDeviceName == null -> R.string.online_generating
                else -> R.string.online_preparing_files
            }
            P2pPhase.WAITING_FOR_RECEIVER -> when (state.roomStatus) {
                RoomStatus.FULL -> if (state.completedDevices > 0) R.string.online_transfer_complete else R.string.online_code_full
                RoomStatus.CLOSED -> if (state.remainingSeconds == 0) R.string.online_code_expired else R.string.online_code_closed
                else -> R.string.online_waiting_receiver
            }
            P2pPhase.WAITING_FOR_APPROVAL -> R.string.online_waiting_approval
            P2pPhase.REVIEW_REQUEST -> R.string.online_review_request
            P2pPhase.CONNECTING -> R.string.online_connecting_peer
            P2pPhase.RECONNECTING -> R.string.online_reconnecting
            P2pPhase.TRANSFERRING -> when {
                progress == null -> R.string.online_waiting_files
                sender -> R.string.online_sending_files
                else -> R.string.online_receiving_files
            }
            P2pPhase.COMPLETE -> R.string.online_transfer_complete
            P2pPhase.REJECTED -> R.string.online_transfer_rejected
            P2pPhase.CANCELLED -> R.string.online_transfer_cancelled
            P2pPhase.FAILED -> R.string.online_transfer_failed
        }
        sessionStatus.setTextIfChanged(context.getString(label))
        val completed = state.completedDevices
        completedDevices.isVisible = sender && completed > 0
        if (completedDevices.isVisible) {
            completedDevices.setTextIfChanged(context.resources.getQuantityString(R.plurals.online_completed_devices, completed, completed))
        }
        val error = state.failure?.takeUnless { closing }?.let { context.getString(it.messageRes) }
        sessionError.isVisible = error != null
        sessionError.setTextIfChanged(error.orEmpty())
        connectingWave.isVisible = closing || state.phase == P2pPhase.PREPARING || state.phase == P2pPhase.CONNECTING ||
            state.phase == P2pPhase.RECONNECTING ||
            (state.phase == P2pPhase.TRANSFERRING && progress == null)
        telemetry.isVisible = progress != null
        verifiedBadge.isVisible = (state.phase == P2pPhase.COMPLETE || (completed > 0 && state.transferringDevices == 0)) && progress?.percent == 100
        if (progress != null) {
            progressPeer.isVisible = sender && state.peerDeviceName != null
            progressPeer.setTextIfChanged(state.peerDeviceName.orEmpty())
            progressRing.show(progress.percent / 100f)
            progressPercent.setTextIfChanged(context.getString(R.string.online_progress_percent, progress.percent))
            fileIndex.setTextIfChanged(context.getString(R.string.online_file_progress, progress.fileIndex, progress.fileCount))
            currentFile.setTextIfChanged(progress.fileName.orEmpty())
            progressBytes.setTextIfChanged(context.getString(
                R.string.transfer_known_total,
                Formatter.formatShortFileSize(context, progress.transferredBytes),
                Formatter.formatShortFileSize(context, progress.totalBytes),
            ))
            progressSpeed.isVisible = state.phase == P2pPhase.TRANSFERRING
            progressSpeed.setTextIfChanged(context.getString(R.string.online_speed, progress.megabytesPerSecond))
        }
    }

    private fun connect() {
        if (transfers.state.value.phase.isRunning) return
        val code = binding.receiveOnlinePanel.codeInput.text?.toString().orEmpty()
        if (!P2pOtp.isValid(code)) {
            return showInputMessage(if (code.length == 6) R.string.online_error_invalid_code else R.string.online_invalid_input)
        }
        binding.receiveOnlinePanel.inputMessage.isVisible = false
        blurInput()
        if (transfers.connectAndReceive(code)) requestNotifications()
    }

    private fun showInputMessage(@StringRes message: Int) = with(binding.receiveOnlinePanel.inputMessage) {
        setText(message)
        isVisible = true
    }

    private fun copyCode() {
        val code = transfers.state.value.shareableSendCode ?: return
        val clip = ClipData.newPlainText(context.getString(R.string.online_code_label), code)
        if (Build.VERSION.SDK_INT >= 33) {
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        clipboard?.setPrimaryClip(clip) ?: return
        if (Build.VERSION.SDK_INT < 33) message(R.string.online_code_copied)
    }

    private fun shareCode() {
        val code = transfers.state.value.shareableSendCode ?: return
        val send = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, context.getString(R.string.online_invite, code))
        try {
            context.startActivity(Intent.createChooser(send, context.getString(R.string.online_share_code)))
        } catch (_: ActivityNotFoundException) {
            message(R.string.about_share_unavailable)
        }
    }

    private fun message(@StringRes text: Int) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    private fun TextView.setTextIfChanged(value: String) {
        if (text != value) text = value
    }

    private companion object {
        const val STATE_LIMIT = "receiver_limit"
        const val STATE_CUSTOM_LIMIT = "custom_receiver_limit"
        const val STATE_EXPIRY = "code_expiry"
    }
}
