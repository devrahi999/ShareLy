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
import com.sharely.share.databinding.ItemNearbyPeerBinding
import com.sharely.share.databinding.SheetNearbyPeersBinding
import com.sharely.share.ui.view.onBouncyClick
import kotlinx.coroutines.launch

class NearbyPeersBottomSheet : BottomSheetDialogFragment() {
    override fun getTheme() = R.style.ThemeOverlay_ShareLy_ExternalShare

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog =
        (super.onCreateDialog(savedInstanceState) as BottomSheetDialog).apply { behavior.skipCollapsed = true }

    override fun onStart() {
        super.onStart()
        (dialog as? BottomSheetDialog)?.behavior?.state = BottomSheetBehavior.STATE_EXPANDED
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        SheetNearbyPeersBinding.inflate(inflater, container, false).root

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ui = SheetNearbyPeersBinding.bind(view)
        val dashboard = requireActivity() as MainActivity
        val discovery = (dashboard.application as ShareLyApp).nearbyDiscovery
        ui.closeNearbyPeers.onBouncyClick { dismiss() }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                discovery.peers.collect { peers ->
                    ui.nearbyListEmpty.isVisible = peers.isEmpty()
                    ui.nearbyPeerList.removeAllViews()
                    peers.forEach { peer ->
                        ItemNearbyPeerBinding.inflate(layoutInflater, ui.nearbyPeerList, true).apply {
                            nearbyPeerName.text = peer.deviceName
                            root.onNearbyClick(peer.deviceName) { if (dashboard.sendToNearby(peer)) dismiss() }
                        }
                    }
                }
            }
        }
    }

    internal companion object { const val TAG = "nearby_peers" }
}
