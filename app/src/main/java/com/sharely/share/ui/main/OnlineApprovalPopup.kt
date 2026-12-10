package com.sharely.share.ui.main

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.appcompat.app.AppCompatDialogFragment
import androidx.core.text.BidiFormatter
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.databinding.PopupOnlineApprovalBinding
import com.sharely.share.ui.view.motionEnabled
import com.sharely.share.ui.view.onBouncyClick

class OnlineApprovalPopup : AppCompatDialogFragment() {
    internal val requestId get() = arguments?.getString(REQUEST_ID)

    override fun getTheme() = R.style.Theme_ShareLy_Popup

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        isCancelable = false
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        PopupOnlineApprovalBinding.inflate(inflater, container, false).root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ui = PopupOnlineApprovalBinding.bind(view)
        val transfers = (requireActivity().application as ShareLyApp).onlineTransfers
        val incoming = transfers.state.value.reviewableRequest?.takeIf { it.requestId == requestId }
        if (incoming == null) {
            view.isVisible = false
            return
        }
        view.clipToOutline = true
        val name = BidiFormatter.getInstance().unicodeWrap(incoming.deviceName)
        val title = getString(R.string.online_approval_title, name)
        ui.requestTitle.text = title
        ViewCompat.setAccessibilityPaneTitle(view, title)
        view.requestFocus()

        fun decide(allow: Boolean) {
            val state = transfers.state.value
            val otp = state.pairingCode
            if (otp == null || state.reviewableRequest?.requestId != incoming.requestId) return
            val submitted = if (allow) transfers.approveReceiver(otp, incoming.requestId) else transfers.rejectReceiver(otp, incoming.requestId)
            if (submitted) {
                ui.allowRequest.isEnabled = false
                ui.rejectRequest.isEnabled = false
            }
        }
        ui.rejectRequest.onBouncyClick { decide(allow = false) }
        ui.allowRequest.onBouncyClick { decide(allow = true) }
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
        const val TAG = "online_approval"
        private const val REQUEST_ID = "request_id"

        fun newInstance(requestId: String) = OnlineApprovalPopup().apply {
            arguments = Bundle().apply { putString(REQUEST_ID, requestId) }
        }
    }
}
