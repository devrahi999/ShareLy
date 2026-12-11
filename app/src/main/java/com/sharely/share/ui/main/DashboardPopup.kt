package com.sharely.share.ui.main

import android.content.Intent
import android.graphics.Bitmap
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.SettingsManager
import com.sharely.share.data.ShareSession
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.databinding.DialogShellBinding
import com.sharely.share.databinding.ItemBrowserBinding
import com.sharely.share.databinding.PopupBrowsersBinding
import com.sharely.share.databinding.PopupClearHistoryBinding
import com.sharely.share.databinding.PopupOnlineFilesBinding
import com.sharely.share.databinding.PopupPortBinding
import com.sharely.share.databinding.PopupPortalBinding
import com.sharely.share.databinding.PopupShareQueueBinding
import com.sharely.share.ui.view.motionEnabled
import com.sharely.share.ui.view.onBouncyClick
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class DashboardPopup : AppCompatDialogFragment() {
    private val app get() = requireActivity().application as ShareLyApp
    private val kind get() = Kind.valueOf(requireNotNull(requireArguments().getString(ARG_KIND)))

    override fun getTheme() = R.style.Theme_ShareLy_Popup

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        DialogShellBinding.inflate(inflater, container, false).root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val shell = DialogShellBinding.bind(view)
        val inflater = LayoutInflater.from(view.context)
        view.clipToOutline = true
        shell.popupTitle.setText(kind.title)
        ViewCompat.setAccessibilityPaneTitle(view, getString(kind.title))
        shell.closePopupButton.onBouncyClick { dismiss() }
        when (kind) {
            Kind.PORTAL -> bindPortal(PopupPortalBinding.inflate(inflater, shell.popupBody, true))
            Kind.BROWSERS -> bindBrowsers(PopupBrowsersBinding.inflate(inflater, shell.popupBody, true))
            Kind.PORT -> bindPort(PopupPortBinding.inflate(inflater, shell.popupBody, true))
            Kind.CLEAR_HISTORY -> bindClearHistory(PopupClearHistoryBinding.inflate(inflater, shell.popupBody, true))
            Kind.SHARE_QUEUE -> bindShareQueue(PopupShareQueueBinding.inflate(inflater, shell.popupBody, true))
            Kind.ONLINE_FILES -> bindOnlineFiles(PopupOnlineFilesBinding.inflate(inflater, shell.popupBody, true))
        }
        if (savedInstanceState == null) view.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        dialog?.setCanceledOnTouchOutside(true)
        val margin = resources.getDimensionPixelSize(R.dimen.page_margin)
        val available = resources.displayMetrics.widthPixels - 2 * margin
        dialog?.window?.apply {
            if (!motionEnabled()) setWindowAnimations(0)
            setLayout(minOf(available, resources.getDimensionPixelSize(R.dimen.popup_max_width)), WindowManager.LayoutParams.WRAP_CONTENT)
            if (kind == Kind.BROWSERS) {
                setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
                attributes = attributes.apply { y = margin }
            }
        }
    }

    private fun bindPortal(binding: PopupPortalBinding) = with(binding) {
        val shareLy = app
        shareLinkButton.onBouncyClick {
            val active = shareLy.session.value as? ShareSession.Active ?: return@onBouncyClick
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, active.url)
            startActivity(Intent.createChooser(send, getString(R.string.share_link)))
        }
        val side = resources.getDimensionPixelSize(R.dimen.qr_frame_size) -
            2 * resources.getDimensionPixelSize(R.dimen.qr_frame_padding)
        val dpi = resources.displayMetrics.densityDpi
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    shareLy.session.collectLatest { session ->
                        if (session !is ShareSession.Active) {
                            dismissAllowingStateLoss()
                            return@collectLatest
                        }
                        portalAddress.text = session.address
                        qrPreview.isVisible = false
                        qrSkeleton.isVisible = true
                        val bitmap = withContext(Dispatchers.Default) {
                            Bitmap.createBitmap(ConnectionQr.qrPixels(session.url, side), side, side, Bitmap.Config.ARGB_8888)
                                .apply { density = dpi }
                        }
                        qrPreview.setImageBitmap(bitmap)
                        qrPreview.isVisible = true
                        qrSkeleton.isVisible = false
                    }
                }
                launch {
                    shareLy.settingsManager.settings.collect { settings ->
                        val pin = settings.activePin
                        portalPin.text = pin?.let { getString(R.string.pin_badge_format, it) } ?: getString(R.string.pin_off)
                        portalPin.setBackgroundResource(if (pin == null) R.drawable.bg_pill_elevated else R.drawable.bg_pill_amber)
                        portalPin.setTextColor(root.context.getColor(if (pin == null) R.color.color_text_secondary else R.color.color_on_amber))
                    }
                }
            }
        }
    }

    private fun bindBrowsers(binding: PopupBrowsersBinding) = with(binding) {
        val shareLy = app
        var displayed: Map<String, Int>? = null
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                shareLy.session.collectLatest { session ->
                    do {
                        val counts = (session as? ShareSession.Active)?.browsers?.recent().orEmpty()
                            .groupingBy { it }.eachCount()
                        if (counts != displayed) {
                            displayed = counts
                            browsersEmpty.isVisible = counts.isEmpty()
                            browserList.removeAllViews()
                            val inflater = LayoutInflater.from(root.context)
                            for ((browser, count) in counts.toSortedMap()) {
                                val row = ItemBrowserBinding.inflate(inflater, browserList, false)
                                row.browserName.text = browser
                                row.browserCount.text = resources.getQuantityString(R.plurals.browser_tabs, count, count)
                                browserList.addView(row.root)
                            }
                        }
                        if (session !is ShareSession.Active) break
                        delay(750L)
                    } while (true)
                }
            }
        }
    }

    private fun bindPort(binding: PopupPortBinding) = with(binding) {
        val settings = app.settingsManager
        val current = settings.serverPort
        portInput.setText(current.toString())

        fun save(port: Int?) {
            if (port == null || !SettingsManager.validPort(port)) {
                portMessage.setText(R.string.port_invalid)
                portMessage.setTextColor(root.context.getColor(R.color.color_danger))
                portInput.requestFocus()
                return
            }
            settings.setServerPort(port)
            Toast.makeText(root.context, R.string.port_saved, Toast.LENGTH_SHORT).show()
            dismiss()
        }

        listOf(defaultPort to SettingsManager.DEFAULT_PORT, alternatePort to 8888, highPort to 53317)
            .forEach { (button, port) ->
                button.text = port.toString()
                button.isSelected = port == current
                button.onBouncyClick { save(port) }
            }
        savePortButton.onBouncyClick { save(portInput.text?.toString()?.toIntOrNull()) }
        portInput.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_DONE) false else {
                save(portInput.text?.toString()?.toIntOrNull())
                true
            }
        }
    }

    private fun bindClearHistory(binding: PopupClearHistoryBinding) {
        binding.cancelButton.onBouncyClick { dismiss() }
        binding.confirmButton.onBouncyClick {
            binding.confirmButton.isEnabled = false
            parentFragmentManager.setFragmentResult(CLEAR_HISTORY_RESULT, Bundle.EMPTY)
            dismiss()
        }
    }

    private fun bindShareQueue(binding: PopupShareQueueBinding) = with(binding) {
        val ids = requireArguments().getStringArrayList(SHARE_QUEUE_IDS).orEmpty()
        val viewOnce = requireArguments().getBoolean(SHARE_QUEUE_VIEW_ONCE)
        val shareLy = app
        cancelButton.onBouncyClick { dismiss() }
        confirmButton.onBouncyClick {
            confirmButton.isEnabled = false
            parentFragmentManager.setFragmentResult(SHARE_QUEUE_RESULT, Bundle().apply {
                putStringArrayList(SHARE_QUEUE_IDS, ArrayList(ids))
                putBoolean(SHARE_QUEUE_VIEW_ONCE, viewOnce)
            })
            dismiss()
        }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                shareLy.fileQueues.localQueue.state.collect { state ->
                    val files = state.files
                    val unchanged = ids.isNotEmpty() && files.map(StagedFile::id) == ids && state.draftViewOnce == viewOnce
                    confirmButton.isEnabled = unchanged
                    pinHint.isVisible = unchanged
                    protectionHint.isVisible = unchanged && viewOnce
                    confirmationBody.text = if (unchanged) getString(
                        R.string.share_confirmation_body,
                        resources.getQuantityString(R.plurals.queue_files, files.size, files.size),
                        root.context.queueSize(files) ?: getString(R.string.queue_size_unknown),
                    ) else getString(R.string.share_confirmation_changed)
                }
            }
        }
    }

    private fun bindOnlineFiles(binding: PopupOnlineFilesBinding) = with(binding) {
        val choices = listOf(
            pickPhotos to QueuePicker.PHOTOS,
            pickVideos to QueuePicker.VIDEOS,
            pickDocuments to QueuePicker.DOCUMENTS,
            pickArchives to QueuePicker.ARCHIVES,
            pickFolder to QueuePicker.FOLDER,
        )
        for ((button, picker) in choices) button.onBouncyClick {
            val manager = parentFragmentManager
            dismiss()
            manager.setFragmentResult(ONLINE_FILES_RESULT, Bundle().apply { putString(ONLINE_FILES_PICKER, picker.name) })
        }
    }

    internal enum class QueuePicker { PHOTOS, VIDEOS, DOCUMENTS, ARCHIVES, FOLDER }

    internal enum class Kind(@get:StringRes val title: Int) {
        PORTAL(R.string.portal_qr_title), BROWSERS(R.string.connected_browsers),
        PORT(R.string.port_picker_title), CLEAR_HISTORY(R.string.clear_transfer_history),
        SHARE_QUEUE(R.string.share_confirmation_title),
        ONLINE_FILES(R.string.online_pick_title),
    }

    internal companion object {
        const val TAG = "dashboard_popup"
        const val CLEAR_HISTORY_RESULT = "clear_transfer_history"
        const val SHARE_QUEUE_RESULT = "confirm_share_queue"
        const val SHARE_QUEUE_IDS = "confirmed_share_ids"
        const val SHARE_QUEUE_VIEW_ONCE = "confirmed_share_view_once"
        const val ONLINE_FILES_RESULT = "online_files_result"
        const val ONLINE_FILES_PICKER = "online_files_picker"
        private const val ARG_KIND = "kind"

        fun newInstance(kind: Kind, files: List<StagedFile> = emptyList(), viewOnce: Boolean = false) = DashboardPopup().apply {
            arguments = Bundle().apply {
                putString(ARG_KIND, kind.name)
                if (kind == Kind.SHARE_QUEUE) {
                    putStringArrayList(SHARE_QUEUE_IDS, ArrayList(files.map(StagedFile::id)))
                    putBoolean(SHARE_QUEUE_VIEW_ONCE, viewOnce)
                }
            }
        }
    }
}
