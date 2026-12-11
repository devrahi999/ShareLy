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
import androidx.appcompat.widget.TooltipCompat
import androidx.core.text.BidiFormatter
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
import com.sharely.share.data.DuplicateAction
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.canSaveUploads
import com.sharely.share.databinding.ItemDuplicateFileBinding
import com.sharely.share.data.repository.PendingIncomingFile
import com.sharely.share.databinding.ItemIncomingFileBinding
import com.sharely.share.databinding.SheetIncomingQueueBinding
import com.sharely.share.ui.view.onBouncyCheck
import com.sharely.share.ui.view.onBouncyClick
import com.sharely.share.ui.view.renderSolidCheck
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

class IncomingQueueBottomSheet : BottomSheetDialogFragment() {
    private val app get() = requireActivity().application as ShareLyApp
    private val source get() = IncomingSource.entries.firstOrNull { it.name == arguments?.getString(SOURCE) }
    private val inboxes by lazy {
        (source?.let(::listOf) ?: IncomingSource.entries).associateWith { app.pendingFilesForReview(it) }
    }
    private var binding: SheetIncomingQueueBinding? = null
    private var adapter: IncomingFilesAdapter? = null
    private val selected = linkedSetOf<String>()
    private var permissionSelection: Set<String>? = null
    private var permissionAction: DuplicateAction? = null
    private val duplicateIds = linkedSetOf<String>()
    private var busy = false
    private var saving = false

    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        val ids = permissionSelection.orEmpty()
        val action = permissionAction
        permissionSelection = null
        permissionAction = null
        if (binding != null && ids.isNotEmpty()) {
            if (allowed) save(ids, action) else notify(getString(R.string.incoming_save_permission))
        }
    }

    override fun getTheme() = R.style.ThemeOverlay_ShareLy_FileQueue

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selected.addAll(savedInstanceState?.getStringArrayList(SELECTION).orEmpty())
        permissionSelection = savedInstanceState?.getStringArrayList(PERMISSION_SELECTION)?.toSet()
        permissionAction = DuplicateAction.entries.firstOrNull { it.name == savedInstanceState?.getString(PERMISSION_ACTION) }
        duplicateIds.addAll((savedInstanceState ?: arguments)?.getStringArrayList(DUPLICATE_IDS).orEmpty())
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArrayList(SELECTION, ArrayList(selected))
        permissionSelection?.let { outState.putStringArrayList(PERMISSION_SELECTION, ArrayList(it)) }
        permissionAction?.let { outState.putString(PERMISSION_ACTION, it.name) }
        outState.putStringArrayList(DUPLICATE_IDS, ArrayList(duplicateIds))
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
        val online = source == IncomingSource.ONLINE
        if (online) ui.queueHint.setText(R.string.online_incoming_queue_hint)
        ui.root.requestFocus()
        adapter = IncomingFilesAdapter(viewLifecycleOwner.lifecycleScope, ::toggle, ::openPreview)
        ui.incomingList.adapter = adapter
        ui.incomingList.itemAnimator = null
        ui.closeButton.onBouncyClick { dismiss() }
        ui.selectAll.onBouncyCheck {
            val ids = pendingFiles().mapTo(linkedSetOf(), PendingIncomingFile::id)
            if (selected == ids) selected.clear() else selected.addAll(ids)
            render()
        }
        ui.declineButton.onBouncyClick(::decline)
        ui.saveButton.onBouncyClick(::requestSave)
        ui.reviewDuplicates.onBouncyClick {
            duplicateIds.addAll(pendingFiles().filter { it.conflict != null }.map(PendingIncomingFile::id))
            render()
        }
        with(ui.duplicatePanel) {
            keepBothButton.onBouncyClick { requestSave(duplicateIds.toSet(), DuplicateAction.KEEP_BOTH) }
            skipDuplicatesButton.onBouncyClick { requestSave(duplicateIds.toSet(), DuplicateAction.SKIP) }
            replaceButton.onBouncyClick { requestSave(duplicateIds.toSet(), DuplicateAction.REPLACE) }
            notNowButton.onBouncyClick {
                duplicateIds.clear()
                render()
            }
        }
        render()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                for (inbox in inboxes.values) launch { inbox.collect { render() } }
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
        adapter = null
        binding = null
        super.onDestroyView()
    }

    private fun pendingFiles() = inboxes.values.flatMap { it.value }

    private fun toggle(id: String) {
        if (busy || inboxes.values.none { inbox -> inbox.value.any { it.id == id } }) return
        if (!selected.add(id)) selected.remove(id)
        render()
    }

    private fun openPreview(id: String) {
        val host = activity ?: return
        if (busy || !isResumed || host.isFinishing || host.isDestroyed) return
        val (source, file) = inboxes.entries.firstNotNullOfOrNull { (source, inbox) ->
            inbox.value.firstOrNull { it.id == id }?.let { source to it }
        } ?: return
        if (incomingPreviewType(file.mimeType, file.fileName) == null) return
        val manager = host.supportFragmentManager
        if (!manager.isDestroyed && !manager.isStateSaved && manager.findFragmentByTag(PendingFilePreviewDialog.TAG) == null) {
            PendingFilePreviewDialog.newInstance(source, id).showNow(manager, PendingFilePreviewDialog.TAG)
        }
    }

    private fun render() {
        val ui = binding ?: return
        val files = pendingFiles()
        val availableIds = files.mapTo(HashSet(), PendingIncomingFile::id)
        selected.retainAll(availableIds)
        if (!busy) duplicateIds.retainAll(availableIds)
        val choosing = duplicateIds.isNotEmpty()
        val title = getString(when {
            choosing -> R.string.duplicate_shield
            source == IncomingSource.ONLINE -> R.string.online_incoming_queue_title
            else -> R.string.incoming_queue_title
        })
        ui.inboxTitle.text = title
        ViewCompat.setAccessibilityPaneTitle(ui.root, title)
        ui.reviewDuplicates.isVisible = !choosing && files.any { it.conflict != null }
        ui.reviewDuplicates.isEnabled = !busy
        with(ui.duplicatePanel) {
            root.isVisible = choosing
            if (choosing) {
                val count = duplicateIds.size
                duplicateMessage.text = resources.getQuantityString(R.plurals.duplicate_shield_message, count, count)
                duplicateHint.setText(if (saving) R.string.incoming_saving else R.string.duplicate_shield_choices)
                duplicateFiles.removeAllViews()
                val shown = files.asSequence().filter { it.id in duplicateIds }.take(DUPLICATE_PREVIEW_LIMIT).toList()
                for (file in shown) {
                    ItemDuplicateFileBinding.inflate(layoutInflater, duplicateFiles, true).apply {
                        fileName.text = file.fileName
                        val path = file.conflict?.target?.relativePath
                        val rootFolder = getString(R.string.save_path_value)
                        fileFolder.text = if (path == null) rootFolder else "$rootFolder/$path"
                    }
                }
                val more = (count - shown.size).coerceAtLeast(0)
                moreDuplicates.isVisible = more > 0
                moreDuplicates.text = resources.getQuantityString(R.plurals.duplicate_more, more, more)
                keepBothButton.isEnabled = !busy
                skipDuplicatesButton.isEnabled = !busy
                replaceButton.isEnabled = !busy
                notNowButton.isEnabled = !busy
            }
        }
        val allSelected = files.isNotEmpty() && files.size == selected.size
        val singleSender = singleIncomingSender(files)
        ui.senderLabel.text = singleSender?.let { getString(R.string.incoming_banner_from, it) }
            ?: getString(R.string.incoming_multiple_senders)
        ui.selectAll.isSelected = allSelected
        ui.selectAll.setText(if (allSelected) R.string.incoming_deselect_all else R.string.incoming_select_all)
        ui.selectAll.isEnabled = !busy
        ui.selectBar.isVisible = !choosing && files.isNotEmpty()
        ui.queueHint.isVisible = !choosing && files.isNotEmpty()
        ui.actions.isVisible = !choosing && (files.isNotEmpty() || busy)
        ui.fileListPanel.isVisible = !choosing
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
        adapter?.submitList(files.map { IncomingRow(it, it.id in selected, singleSender == null, !busy) })
    }

    private fun requestSave() {
        if (busy) return
        val available = pendingFiles().mapTo(linkedSetOf(), PendingIncomingFile::id)
        val ids = if (selected.isEmpty()) available else selected.intersect(available)
        requestSave(ids, null)
    }

    private fun requestSave(ids: Set<String>, action: DuplicateAction?) {
        if (busy || ids.isEmpty()) return
        if (action == DuplicateAction.SKIP || requireContext().canSaveUploads()) save(ids, action) else {
            permissionSelection = ids
            permissionAction = action
            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun save(ids: Set<String>, action: DuplicateAction?) {
        val owner = app
        val selections = groupByInbox(ids)
        val options = owner.settingsManager.settings.value.incomingSaveOptions
        runReview(isSaving = true) {
            var saved = 0
            var failed = 0
            var skipped = 0
            val conflicts = linkedSetOf<String>()
            for ((source, selection) in selections) {
                val result = when (source) {
                    IncomingSource.LAN -> owner.pendingIncoming.save(selection, owner.incomingSaver, owner.database.transferDao(), options, action)
                    IncomingSource.ONLINE -> owner.onlineTransfers.savePending(selection, options, action)
                }
                saved += result.saved
                failed += result.failed
                skipped += result.skipped
                conflicts.addAll(result.duplicates)
            }
            duplicateIds.clear()
            duplicateIds.addAll(conflicts)
            val saveNotice = when {
                saved > 0 && failed > 0 -> getString(R.string.incoming_save_partial, count(saved), count(failed))
                failed > 0 -> getString(R.string.incoming_save_failed, count(failed))
                saved > 0 -> getString(R.string.incoming_saved_notice, count(saved))
                else -> null
            }
            val skipNotice = if (skipped > 0) resources.getQuantityString(R.plurals.duplicates_skipped, skipped, skipped) else null
            val retryNotice = getString(R.string.duplicate_changed).takeIf { action == DuplicateAction.REPLACE && conflicts.isNotEmpty() }
            listOfNotNull(saveNotice, skipNotice, retryNotice).takeIf { it.isNotEmpty() }?.let { notify(it.joinToString(" ")) }
        }
    }

    private fun decline() {
        val ids = selected.toSet()
        if (ids.isEmpty()) return
        val owner = app
        val selections = groupByInbox(ids)
        runReview(isSaving = false) {
            val declined = selections.entries.sumOf { (source, selection) ->
                when (source) {
                    IncomingSource.LAN -> owner.pendingIncoming.decline(selection)
                    IncomingSource.ONLINE -> owner.onlineTransfers.declinePending(selection)
                }
            }
            if (declined > 0) notify(getString(R.string.incoming_declined_notice, count(declined)))
        }
    }

    private fun groupByInbox(ids: Set<String>) = inboxes.mapValues { (_, inbox) ->
        inbox.value.asSequence().map(PendingIncomingFile::id).filter { it in ids }.toSet()
    }.filterValues { it.isNotEmpty() }

    private fun runReview(isSaving: Boolean, action: suspend () -> Unit) {
        if (busy) return
        setBusy(busy = true, isSaving = isSaving)
        viewLifecycleOwner.lifecycleScope.launch {
            try {
                action()
            } finally {
                setBusy(busy = false, isSaving = false)
            }
            if (inboxes.values.all { it.value.isEmpty() } && !parentFragmentManager.isStateSaved) dismiss()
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
        private const val PERMISSION_ACTION = "incoming_permission_action"
        private const val DUPLICATE_IDS = "incoming_duplicate_ids"
        private const val DUPLICATE_PREVIEW_LIMIT = 3
        private const val SOURCE = "incoming_source"

        fun newInstance(source: IncomingSource?, conflicts: Set<String>) = IncomingQueueBottomSheet().apply {
            arguments = Bundle().apply {
                source?.let { putString(SOURCE, it.name) }
                putStringArrayList(DUPLICATE_IDS, ArrayList(conflicts))
            }
        }
    }
}

private data class IncomingRow(val file: PendingIncomingFile, val checked: Boolean, val showSender: Boolean, val enabled: Boolean)

private class IncomingFilesAdapter(
    private val scope: CoroutineScope,
    private val toggle: (String) -> Unit,
    private val preview: (String) -> Unit,
) : ListAdapter<IncomingRow, IncomingFilesAdapter.Holder>(Diff) {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemIncomingFileBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    override fun onViewRecycled(holder: Holder) {
        holder.clearThumbnail()
        super.onViewRecycled(holder)
    }

    inner class Holder(private val binding: ItemIncomingFileBinding) : RecyclerView.ViewHolder(binding.root) {
        private val bidi = BidiFormatter.getInstance()
        private var thumbnailId: String? = null
        private var thumbnailJob: Job? = null

        init {
            binding.fileThumbnail.clipToOutline = true
            binding.fileCheckTarget.onBouncyCheck { currentFile()?.let { toggle(it.id) } }
            binding.fileDetails.onBouncyClick {
                currentFile()?.let {
                    if (incomingPreviewType(it.mimeType, it.fileName) == null) toggle(it.id) else preview(it.id)
                }
            }
            binding.previewButton.onBouncyClick(::previewCurrentFile)
        }

        private fun currentFile(): PendingIncomingFile? {
            val position = bindingAdapterPosition
            return if (position == RecyclerView.NO_POSITION) null else getItem(position).file
        }

        private fun previewCurrentFile() {
            currentFile()?.let { preview(it.id) }
        }

        private fun renderThumbnail(file: PendingIncomingFile, type: PendingPreviewType?) {
            if (thumbnailId == file.id) return
            clearThumbnail()
            thumbnailId = file.id
            if (type != PendingPreviewType.IMAGE) return
            val density = binding.root.resources.displayMetrics.density
            thumbnailJob = scope.launch {
                val bitmap = loadPendingPreview { decodePendingImage(file.tempFile, (88 * density).toInt()) } ?: return@launch
                if (thumbnailId == file.id) {
                    binding.fileThumbnail.setImageBitmap(bitmap)
                    binding.fileThumbnail.isVisible = true
                    binding.fileBadge.isVisible = false
                }
            }
        }

        fun clearThumbnail() = with(binding) {
            thumbnailJob?.cancel()
            thumbnailJob = null
            thumbnailId = null
            fileThumbnail.setImageDrawable(null)
            fileThumbnail.isVisible = false
            fileBadge.isVisible = true
        }

        fun bind(row: IncomingRow) = with(binding) {
            val file = row.file
            val context = root.context
            val size = Formatter.formatShortFileSize(context, file.fileSize)
            val type = incomingPreviewType(file.mimeType, file.fileName)
            fileBadge.renderFileBadge(file.fileName, file.mimeType, amber = file.fileName.endsWith(".apks", true))
            fileName.text = file.fileName
            val folder = file.conflict?.target?.relativePath ?: file.relativePath
            fileFolder.text = folder
            fileFolder.isVisible = folder != null
            duplicateLabel.isVisible = file.conflict != null
            fileMeta.text = if (row.showSender) context.getString(R.string.queue_summary, size, file.senderDevice) else size
            fileCheck.renderSolidCheck(row.checked)
            fileCheckTarget.isSelected = row.checked
            fileCheckTarget.isEnabled = row.enabled
            val name = bidi.unicodeWrap(file.fileName)
            val description = context.getString(R.string.incoming_row_description, name, size, bidi.unicodeWrap(file.senderDevice))
            fileCheckTarget.contentDescription = if (folder == null) description
                else context.getString(R.string.queue_summary, description, bidi.unicodeWrap(folder))
            val canPreview = type != null
            val previewLabel = context.getString(R.string.incoming_preview_file, name)
            fileDetails.isFocusable = canPreview
            fileDetails.isEnabled = row.enabled
            fileDetails.importantForAccessibility = if (canPreview) View.IMPORTANT_FOR_ACCESSIBILITY_YES else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            fileDetails.contentDescription = if (canPreview) previewLabel else null
            previewButton.isVisible = canPreview
            previewButton.isEnabled = row.enabled
            previewButton.contentDescription = previewLabel
            TooltipCompat.setTooltipText(previewButton, previewLabel)
            renderThumbnail(file, type)
        }
    }

    private object Diff : DiffUtil.ItemCallback<IncomingRow>() {
        override fun areItemsTheSame(oldItem: IncomingRow, newItem: IncomingRow) = oldItem.file.id == newItem.file.id
        override fun areContentsTheSame(oldItem: IncomingRow, newItem: IncomingRow) = oldItem == newItem
    }
}

internal fun ShareLyApp.pendingFilesForReview(source: IncomingSource) = when (source) {
    IncomingSource.LAN -> pendingIncoming.files
    IncomingSource.ONLINE -> onlineTransfers.pendingFiles
}

internal fun singleIncomingSender(files: List<PendingIncomingFile>): String? =
    files.firstOrNull()?.senderDevice?.takeIf { sender -> files.all { it.senderDevice == sender } }
