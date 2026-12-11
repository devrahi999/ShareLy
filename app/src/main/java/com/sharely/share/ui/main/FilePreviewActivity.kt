package com.sharely.share.ui.main

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.sharely.share.ShareLyApp
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.databinding.DialogPendingFilePreviewBinding
import com.sharely.share.ui.view.onBouncyClick
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/** This screen takes a single-use claim by ID. It never receives or exposes a URI. */
class FilePreviewActivity : AppCompatActivity() {
    private var claim: Pair<PrivateMediaStore, String>? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return finish()
        val source = if (intent.getBooleanExtra(ONLINE, false)) IncomingSource.ONLINE else IncomingSource.LAN
        val app = application as ShareLyApp
        val store = app.privateMedia(source)
        val id = intent.getStringExtra(FILE_ID) ?: return finish()
        val file = store.openOnce(id) ?: return finish()
        claim = store to id
        if (source == IncomingSource.LAN) app.noteLocalActivity()

        WindowCompat.setDecorFitsSystemWindows(window, false)
        val ui = DialogPendingFilePreviewBinding.inflate(layoutInflater)
        val renderer = FilePreviewRenderer(ui, MutableStateFlow(0), windowManager, secure = true)
        ui.closeButton.onBouncyClick(::finish)
        setContentView(ui.root)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                store.viewing.collectLatest { current ->
                    if (current?.id != id) finish() // Sharing stopped while this was open.
                    else renderer.render(file.name) {
                        incomingPreviewType(file.mimeType, file.name)?.let { PendingPreviewTarget(it, file.file) }
                    }
                }
            }
        }
    }

    override fun onPause() {
        super.onPause()
        if (claim != null) finish() // Leaving or rotating the viewer does not make it reopenable.
    }

    override fun finish() {
        releaseView()
        super.finish()
    }

    override fun onDestroy() {
        releaseView()
        super.onDestroy()
    }

    private fun releaseView() {
        val (store, id) = claim ?: return
        claim = null
        store.closeView(id)
    }

    internal companion object {
        private const val FILE_ID = "protected_file_id"
        private const val ONLINE = "protected_file_online"

        fun open(context: Context, source: IncomingSource, id: String) {
            context.startActivity(Intent(context, FilePreviewActivity::class.java)
                .putExtra(FILE_ID, id).putExtra(ONLINE, source == IncomingSource.ONLINE))
        }
    }
}
