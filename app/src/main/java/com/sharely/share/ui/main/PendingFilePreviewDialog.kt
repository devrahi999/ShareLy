package com.sharely.share.ui.main

import android.app.Dialog
import android.content.res.Configuration
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentDialog
import androidx.core.view.WindowCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.IncomingSource
import com.sharely.share.databinding.DialogPendingFilePreviewBinding
import com.sharely.share.ui.view.onBouncyClick
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class PendingFilePreviewDialog : DialogFragment() {
    private val requestedPage = MutableStateFlow(0)

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        val host = requireActivity()
        val nightMode = (host.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            Configuration.UI_MODE_NIGHT_YES
        // Override only the resources. The wrapper still uses the activity's WindowManager and token.
        val theme = R.style.Theme_ShareLy_PendingPreview
        val themedHost = ContextThemeWrapper(host, theme).apply {
            applyOverrideConfiguration(Configuration().apply { uiMode = nightMode })
        }
        return ComponentDialog(themedHost, theme).apply {
            requestWindowFeature(Window.FEATURE_NO_TITLE)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestedPage.value = savedInstanceState?.getInt(PAGE) ?: 0
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(PAGE, requestedPage.value)
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View =
        DialogPendingFilePreviewBinding.inflate(inflater, container, false).root

    override fun onStart() {
        super.onStart()
        dialog?.window?.apply {
            WindowCompat.setDecorFitsSystemWindows(this, false)
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        }
        view?.requestApplyInsets()
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val ui = DialogPendingFilePreviewBinding.bind(view)
        val renderer = FilePreviewRenderer(ui, requestedPage, checkNotNull(requireDialog().window).windowManager)
        ui.closeButton.onBouncyClick { dismiss() }

        val app = requireActivity().application as ShareLyApp
        val id = arguments?.getString(FILE_ID)
        val source = if (arguments?.getBoolean(ONLINE) == true) IncomingSource.ONLINE else IncomingSource.LAN
        // Keep only the repository ID in arguments. If the cache is purged, close instead of keeping a stale preview.
        val cacheDir = app.cacheDir
        val files = app.pendingFilesForReview(source)
        val preview = files.value.firstOrNull { it.id == id }
        ui.previewFileName.text = preview?.fileName
        if (preview != null && source == IncomingSource.LAN) app.noteLocalActivity()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                files.map { pending -> pending.firstOrNull { it.id == id } }.distinctUntilChanged().collectLatest { file ->
                    if (file == null) dismissAllowingStateLoss()
                    else renderer.render(file.fileName) { resolvePendingPreview(cacheDir, source, file) }
                }
            }
        }
    }

    internal companion object {
        const val TAG = "pending_file_preview"
        private const val FILE_ID = "pending_file_id"
        private const val ONLINE = "pending_file_online"
        private const val PAGE = "pending_pdf_page"

        fun newInstance(source: IncomingSource, id: String) = PendingFilePreviewDialog().apply {
            arguments = Bundle().apply {
                putString(FILE_ID, id)
                putBoolean(ONLINE, source == IncomingSource.ONLINE)
            }
        }
    }
}
