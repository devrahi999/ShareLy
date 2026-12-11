package com.sharely.share.ui.main

import android.view.LayoutInflater
import androidx.core.text.BidiFormatter
import androidx.core.view.isVisible
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.ShareMode
import com.sharely.share.data.repository.PrivateMedia
import com.sharely.share.databinding.ItemPrivateMediaBinding
import com.sharely.share.databinding.PanelPrivateMediaBinding
import com.sharely.share.ui.view.onBouncyClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Private messages are never rendered in the normal inbox, where files can be selected and saved. */
internal class PrivateMediaPanel(
    private val ui: PanelPrivateMediaBinding,
    private val scope: CoroutineScope,
    private val source: IncomingSource,
    private val onStop: (() -> Unit)? = null,
    private val message: (Int) -> Unit,
) {
    private val context get() = ui.root.context
    private val rows = LinkedHashMap<String, ItemPrivateMediaBinding>()
    private var playback: Playback? = null
    private val bidi = BidiFormatter.getInstance()

    init {
        if (onStop != null) ui.stopPrivateMedia.onBouncyClick(onStop)
    }

    fun render(files: List<PrivateMedia>) {
        ui.root.isVisible = files.isNotEmpty()
        ui.temporaryHint.isVisible = onStop != null
        ui.stopPrivateMedia.isVisible = onStop != null
        val ids = files.mapTo(HashSet(), PrivateMedia::id)
        rows.keys.filter { it !in ids }.forEach { id ->
            if (playback?.id == id) stopPlayback()
            rows.remove(id)?.let { ui.privateItems.removeView(it.root) }
        }
        for (file in files) if (file.id !in rows) rows[file.id] = addRow(file)
    }

    fun stopPlayback() {
        playback?.let { current ->
            playback = null
            current.job.cancel()
            current.row.resetAudio()
        }
    }

    private fun addRow(file: PrivateMedia) = ItemPrivateMediaBinding.inflate(LayoutInflater.from(context), ui.privateItems, true).apply {
        val protected = file.mode == ShareMode.VIEW_ONCE
        val name = if (protected) file.name else context.getString(R.string.voice_note)
        privateName.text = name
        privateSender.text = bidi.unicodeWrap(file.sender)
        privateBadge.isVisible = protected
        fileBadge.renderFileBadge(file.name, file.mimeType, amber = protected)
        audioControls.root.isVisible = false
        if (protected) {
            privateAction.setText(R.string.view_once_open)
            privateAction.contentDescription = context.getString(R.string.view_once_open_description, bidi.unicodeWrap(name))
            privateAction.onBouncyClick { FilePreviewActivity.open(context, source, file.id) }
        } else {
            privateAction.setText(R.string.incoming_preview_play)
            privateAction.onBouncyClick { play(file, this) }
        }
    }

    private fun play(file: PrivateMedia, row: ItemPrivateMediaBinding) {
        if (playback?.id == file.id) return
        if (source == IncomingSource.LAN) (context.applicationContext as ShareLyApp).noteLocalActivity()
        stopPlayback()
        row.privateAction.isEnabled = false
        val next = Playback(file.id, row)
        next.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                previewPendingAudio(row.audioControls, file.file, startPlaying = true) { row.privateAction.isVisible = false }
                message(R.string.voice_play_failed)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message(R.string.voice_play_failed)
            } finally {
                if (playback === next) {
                    playback = null
                    row.resetAudio()
                }
            }
        }
        playback = next
        next.job.start()
    }

    private fun ItemPrivateMediaBinding.resetAudio() {
        audioControls.root.isVisible = false
        privateAction.isVisible = true
        privateAction.isEnabled = true
    }

    private class Playback(val id: String, val row: ItemPrivateMediaBinding) { lateinit var job: Job }
}
