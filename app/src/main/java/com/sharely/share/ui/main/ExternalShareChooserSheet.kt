package com.sharely.share.ui.main

import android.app.Dialog
import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.sharely.share.R
import com.sharely.share.data.repository.QueueTarget
import com.sharely.share.databinding.SheetExternalShareBinding
import com.sharely.share.ui.view.onBouncyClick

class ExternalShareChooserSheet : BottomSheetDialogFragment() {
    internal val batchId get() = arguments?.getString(BATCH_ID)
    private val handler get() = (requireActivity() as MainActivity).incomingShares
    private fun batch() = (handler.pending.value as? ExternalShare.Files)?.takeIf { it.id == batchId }

    override fun getTheme() = R.style.ThemeOverlay_ShareLy_ExternalShare

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        (super.onCreateDialog(savedInstanceState) as BottomSheetDialog).apply { behavior.skipCollapsed = true }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        SheetExternalShareBinding.inflate(inflater, container, false).root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val binding = SheetExternalShareBinding.bind(view)
        val batch = batch() ?: return
        binding.shareSummary.text = requireContext().queueSummary(batch.files, useMegabytes = true)
        binding.incompleteNotice.isVisible = batch.incomplete
        fun choose(target: QueueTarget) {
            parentFragmentManager.setFragmentResult(RESULT, Bundle().apply {
                putString(BATCH_ID, batch.id)
                putString(QueueTarget.ARG_TARGET, target.name)
            })
        }
        binding.chooseLocal.onBouncyClick { choose(QueueTarget.LOCAL) }
        binding.chooseOnline.onBouncyClick { choose(QueueTarget.ONLINE) }
        binding.closeChooser.onBouncyClick {
            handler.consume(batch)
            dismiss()
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        batch()?.let(handler::consume)
        super.onCancel(dialog)
    }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.state = BottomSheetBehavior.STATE_EXPANDED
    }

    internal companion object {
        const val TAG = "external_share"
        const val RESULT = "external_share_route"
        const val BATCH_ID = "external_share_id"
        fun newInstance(batchId: String) = ExternalShareChooserSheet().apply {
            arguments = Bundle().apply { putString(BATCH_ID, batchId) }
        }
    }
}
