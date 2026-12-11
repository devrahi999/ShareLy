package com.sharely.share.ui.main

import android.content.DialogInterface
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.text.BidiFormatter
import androidx.core.view.ViewCompat
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.ShareMode
import com.sharely.share.data.ShareSession
import com.sharely.share.databinding.PopupNearbyApprovalBinding
import com.sharely.share.ui.view.motionEnabled
import com.sharely.share.ui.view.onBouncyClick

class NearbyApprovalPopup : AppCompatDialogFragment() {
    internal val requestId get() = arguments?.getString(REQUEST_ID)
    private val pairing get() = (requireActivity().application as ShareLyApp).session.value.let { (it as? ShareSession.Active)?.nearbyPairing }

    override fun getTheme() = R.style.Theme_ShareLy_Popup

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?) =
        PopupNearbyApprovalBinding.inflate(inflater, container, false).root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val incoming = pairing?.request?.value?.takeIf { it.id == requestId } ?: return
        val offer = incoming.offer
        val ui = PopupNearbyApprovalBinding.bind(view)
        view.clipToOutline = true
        val size = getString(R.string.online_queue_megabytes, offer.totalBytes / 1_000_000.0)
        val count = resources.getQuantityString(R.plurals.queue_files, offer.fileCount, offer.fileCount)
        val sender = BidiFormatter.getInstance().unicodeWrap(offer.senderDeviceName)
        val title = getString(R.string.nearby_approval_title, sender)
        ui.nearbyRequestTitle.text = title
        ui.nearbyRequestDetails.text = when (offer.mode) {
            ShareMode.FILES -> getString(R.string.nearby_approval_files, count, size)
            ShareMode.VIEW_ONCE -> getString(R.string.private_nearby_view_once, count, size)
            ShareMode.VOICE_NOTE -> getString(R.string.private_nearby_voice)
        }
        ViewCompat.setAccessibilityPaneTitle(view, title)
        view.requestFocus()
        fun decide(accept: Boolean) {
            ui.nearbyAccept.isEnabled = false
            ui.nearbyDecline.isEnabled = false
            pairing?.decide(incoming.id, accept)
        }
        ui.nearbyDecline.onBouncyClick { decide(false) }
        ui.nearbyAccept.onBouncyClick { decide(true) }
    }

    override fun onCancel(dialog: DialogInterface) {
        requestId?.let { pairing?.decide(it, accept = false) }
        super.onCancel(dialog)
    }

    override fun onStart() {
        super.onStart()
        val margin = resources.getDimensionPixelSize(R.dimen.page_margin)
        val width = minOf(resources.displayMetrics.widthPixels - 2 * margin, resources.getDimensionPixelSize(R.dimen.popup_max_width))
        dialog?.window?.apply {
            if (!motionEnabled()) setWindowAnimations(0)
            setLayout(width, WindowManager.LayoutParams.WRAP_CONTENT)
        }
    }

    internal companion object {
        const val TAG = "nearby_approval"
        private const val REQUEST_ID = "nearby_request"
        fun newInstance(id: String) = NearbyApprovalPopup().apply { arguments = Bundle().apply { putString(REQUEST_ID, id) } }
    }
}
