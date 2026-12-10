package com.sharely.share.ui.main

import android.Manifest
import android.app.Dialog
import android.os.Bundle
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.view.updateLayoutParams
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.AndroidTransferStorage
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.canSaveUploads
import com.sharely.share.data.repository.PendingIncomingFile
import com.sharely.share.databinding.ItemIncomingFileBinding
import com.sharely.share.databinding.SheetIncomingQueueBinding
import com.sharely.share.ui.view.onBouncyCheck
import com.sharely.share.ui.view.onBouncyClick
import com.sharely.share.ui.view.renderSolidCheck
import kotlinx.coroutines.launch

class IncomingQueueBottomSheet : BottomSheetDialogFragment() {
    private val app get() = requireActivity().application as ShareLyApp
    private val online get() = arguments?.getBoolean(ONLINE) == true
    private val pendingFiles get() = if (online) app.onlineTransfers.pendingFiles else app.pendingIncoming.files
    private var binding: SheetIncomingQueueBinding? = null
    private val adapter = IncomingFilesAdapter(::toggle)
    private val selected = linkedSetOf<String>()
    private var permissionSelection: Set<String>? = null
    private var busy = false
    private var saving = false

    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val ids = permissionSelection.orEmpty()
        permissionSelection = null
        if (binding != null && ids.isNotEmpty()) {
            if (allowed) save(ids) else notify(getString(R.string.incoming_save_permission))
        }
    }

    override fun getTheme() = R.style.ThemeOverlay_ShareLy_FileQueue

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selected.addAll(savedInstanceState?.getStringArrayList(SELECTION).orEmpty())
        permissionSelection = savedInstanceState?.getStringArrayList(PERMISSION_SELECTION)?.toSet()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(SELECTION, ArrayList(selected))
        permissionSelection?.let { outState.putStringArrayList(PERMISSION_SELECTION, ArrayList(it)) }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        (super.onCreateDialog(savedInstanceState) as BottomSheetDialog).apply {
            behavior.skipCollapsed = true
            behavior.maxHeight = (resources.displayMetrics.heightPixels * 0.84f).toInt()
            behavior.maxWidth = resources.getDimensionPixelSize(R.dimen.dashboard_max_width)
        }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        SheetIncomingQueueBinding.inflate(inflater, container, false).root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ui = SheetIncomingQueueBinding.bind(view)
        binding = ui
        val title = getString(if (online) R.string.online_incoming_queue_title else R.string.incoming_queue_title)
        ui.inboxTitle.text = title
        if (online) ui.queueHint.setText(R.string.online_incoming_queue_hint)
        ViewCompat.setAccessibilityPaneTitle(ui.root, title)
        ui.root.requestFocus()
        ui.incomingList.adapter = adapter
        ui.incomingList.itemAnimator = null
        ui.closeButton.onBouncyClick { dismiss() }
        ui.selectAll.onBouncyCheck {
            val ids = pendingFiles.value.mapTo(linkedSetOf(), PendingIncomingFile::id)
            if (selected == ids) selected.clear() else selected.addAll(ids)
            render()
        }
        ui.declineButton.onBouncyClick(::decline)
        ui.saveButton.onBouncyClick(::requestSave)
        render()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                pendingFiles.collect { render() }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.apply {
            findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.updateLayoutParams {
                height = ViewGroup.LayoutParams.MATCH_PARENT
            }
            behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
    }

    override fun onDestroyView() {
        binding?.incomingList?.adapter = null
        binding = null
        super.onDestroyView()
    }

    private fun toggle(id: String) {
        if (busy || pendingFiles.value.none { it.id == id }) return
        if (!selected.add(id)) selected.remove(id)
        render()
    }

    private fun render() {
        val ui = binding ?: return
        val files = pendingFiles.value
        selected.retainAll(files.mapTo(HashSet(), PendingIncomingFile::id))
        val allSelected = files.isNotEmpty() && files.size == selected.size
        val singleSender = files.firstOrNull()?.senderDevice?.takeIf { sender -> files.all { it.senderDevice == sender } }
        ui.senderLabel.text = singleSender?.let { getString(R.string.incoming_queue_from, it) }
            ?: getString(if (online) R.string.online_incoming_multiple_senders else R.string.incoming_queue_multiple_senders)
        ui.selectAll.isSelected = allSelected
        ui.selectAll.setText(if (allSelected) R.string.incoming_deselect_all else R.string.incoming_select_all)
        ui.selectAll.isEnabled = !busy
        ui.selectBar.isVisible = files.isNotEmpty()
        ui.queueHint.isVisible = files.isNotEmpty()
        ui.actions.isVisible = files.isNotEmpty() || busy
        ui.emptyLabel.isVisible = files.isEmpty() && !busy
        ui.incomingList.isVisible = files.isNotEmpty()
        ui.closeButton.isEnabled = !busy
        ui.declineButton.isEnabled = !busy && selected.isNotEmpty()
        ui.saveButton.isEnabled = !busy && files.isNotEmpty()
        ui.saveButton.text = when {
            saving -> getString(R.string.incoming_saving)
            allSelected || selected.isEmpty() -> getString(R.string.incoming_save_all)
            else -> getString(R.string.incoming_save_selected, selected.size)
        }
        adapter.submitList(files.map { IncomingRow(it, it.id in selected, singleSender == null, !busy) })
    }

    private fun requestSave() {
        if (busy) return
        val available = pendingFiles.value.mapTo(linkedSetOf(), PendingIncomingFile::id)
        val ids = if (selected.isEmpty()) available else selected.intersect(available)
        if (ids.isEmpty()) return
        if (requireContext().canSaveUploads()) save(ids) else {
            permissionSelection = ids
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun save(ids: Set<String>) {
        val owner = app
        val isOnline = online
        runReview(isSaving = true) {
            val result = if (isOnline) owner.onlineTransfers.savePending(ids) else {
                owner.pendingIncoming.save(ids, AndroidTransferStorage(owner), owner.database.transferDao())
            }
            when {
                result.saved > 0 && result.failed > 0 -> notify(getString(R.string.incoming_save_partial, count(result.saved), count(result.failed)))
                result.failed > 0 -> notify(getString(R.string.incoming_save_failed, count(result.failed)))
                result.saved > 0 -> notify(getString(R.string.incoming_saved_notice, count(result.saved)))
            }
        }
    }

    private fun decline() {
        val ids = selected.toSet()
        if (ids.isEmpty()) return
        val owner = app
        val isOnline = online
        runReview(isSaving = false) {
            val declined = if (isOnline) owner.onlineTransfers.declinePending(ids) else owner.pendingIncoming.decline(ids)
            if (declined > 0) notify(getString(R.string.incoming_declined_notice, count(declined)))
        }
    }

    private fun runReview(isSaving: Boolean, action: suspend () -> Unit) {
        if (busy) return
        setBusy(busy = true, isSaving = isSaving)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                action()
            } finally {
                setBusy(busy = false, isSaving = false)
            }
            if (pendingFiles.value.isEmpty() && !parentFragmentManager.isStateSaved) dismiss()
        }
    }

    private fun setBusy(busy: Boolean, isSaving: Boolean) {
        this.busy = busy
        saving = isSaving
        isCancelable = !busy
        (dialog as? BottomSheetDialog)?.behavior?.isDraggable = !busy
        render()
    }

    private fun count(value: Int) = resources.getQuantityString(R.plurals.queue_files, value, value)
    private fun notify(text: String) = Toast.makeText(requireContext(), text, Toast.LENGTH_SHORT).show()

    internal companion object {
        const val TAG = "incoming_queue"
        private const val SELECTION = "incoming_selection"
        private const val PERMISSION_SELECTION = "incoming_permission_selection"
        private const val ONLINE = "online_inbox"

        fun newInstance(source: IncomingSource) = IncomingQueueBottomSheet().apply {
            arguments = Bundle().apply { putBoolean(ONLINE, source == IncomingSource.ONLINE) }
        }
    }
}

private data class IncomingRow(val file: PendingIncomingFile, val checked: Boolean, val showSender: Boolean, val enabled: Boolean)

private class IncomingFilesAdapter(private val toggle: (String) -> Unit) :
    ListAdapter<IncomingRow, IncomingFilesAdapter.Holder>(Diff) {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemIncomingFileBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(private val binding: ItemIncomingFileBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.root.onBouncyCheck {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) toggle(getItem(position).file.id)
            }
        }

        fun bind(row: IncomingRow) = with(binding) {
            val file = row.file
            val context = root.context
            val size = Formatter.formatShortFileSize(context, file.fileSize)
            fileBadge.renderFileBadge(file.fileName, file.mimeType, amber = file.fileName.endsWith(".apks", true))
            fileName.text = file.fileName
            fileMeta.text = if (row.showSender) context.getString(R.string.queue_summary, size, file.senderDevice) else size
            fileCheck.renderSolidCheck(row.checked)
            root.isSelected = row.checked
            root.isEnabled = row.enabled
            root.contentDescription = context.getString(R.string.incoming_row_description, file.fileName, size, file.senderDevice)
        }
    }

    private object Diff : DiffUtil.ItemCallback<IncomingRow>() {
        override fun areItemsTheSame(oldItem: IncomingRow, newItem: IncomingRow) = oldItem.file.id == newItem.file.id
        override fun areContentsTheSame(oldItem: IncomingRow, newItem: IncomingRow) = oldItem == newItem
    }
}
