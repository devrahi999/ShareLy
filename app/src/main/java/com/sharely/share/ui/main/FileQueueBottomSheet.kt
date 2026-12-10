package com.sharely.share.ui.main

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.repository.QueueTarget
import com.sharely.share.databinding.SheetFileQueueBinding
import com.sharely.share.ui.view.onBouncyClick
import kotlinx.coroutines.launch

class FileQueueBottomSheet : BottomSheetDialogFragment() {
    override fun getTheme() = R.style.ThemeOverlay_ShareLy_FileQueue

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        (super.onCreateDialog(savedInstanceState) as BottomSheetDialog).apply {
            behavior.skipCollapsed = true
            behavior.maxHeight = (resources.displayMetrics.heightPixels * 0.82f).toInt()
        }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        SheetFileQueueBinding.inflate(inflater, container, false).root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = SheetFileQueueBinding.bind(view)
        val target = QueueTarget.entries.firstOrNull { it.name == arguments?.getString(QueueTarget.ARG_TARGET) }
            ?: return dismiss()
        val queue = (requireActivity().application as ShareLyApp).fileQueues.forTarget(target)
        val adapter = StagedFilesAdapter(queue::remove)
        binding.queueList.adapter = adapter
        binding.clearQueueButton.onBouncyClick(queue::clear)
        binding.doneButton.onBouncyClick { dismiss() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                queue.files.collect { files ->
                    binding.queueSummary.text = binding.root.context.queueSummary(files)
                    binding.clearQueueButton.isEnabled = files.isNotEmpty()
                    binding.queueEmpty.isVisible = files.isEmpty()
                    binding.queueList.isVisible = files.isNotEmpty()
                    adapter.submitList(files)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.state = BottomSheetBehavior.STATE_EXPANDED
    }

    internal companion object {
        const val TAG = "file_queue"

        fun newInstance(target: QueueTarget) = FileQueueBottomSheet().apply {
            arguments = Bundle().apply { putString(QueueTarget.ARG_TARGET, target.name) }
        }
    }
}
