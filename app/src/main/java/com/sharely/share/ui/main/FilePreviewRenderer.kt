package com.sharely.share.ui.main

import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import com.sharely.share.R
import com.sharely.share.databinding.DialogPendingFilePreviewBinding
import com.sharely.share.ui.view.onBouncyClick
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest

internal class FilePreviewRenderer(
    private val ui: DialogPendingFilePreviewBinding,
    private val requestedPage: MutableStateFlow<Int>,
    private val windowManager: WindowManager,
    private val secure: Boolean = false,
) {
    private val context get() = ui.root.context

    init {
        val margin = context.resources.getDimensionPixelSize(R.dimen.page_margin)
        ViewCompat.setOnApplyWindowInsetsListener(ui.root) { root, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            root.updatePadding(margin + safe.left, margin + safe.top, margin + safe.right, margin + safe.bottom)
            insets
        }
        ViewCompat.setAccessibilityPaneTitle(ui.root, context.getString(R.string.incoming_preview_title))
        ui.previewImage.clipToOutline = true
        ui.videoFrame.clipToOutline = true
        ui.textPreview.clipToOutline = true
        ui.protectedPreviewNote.isVisible = secure
    }

    suspend fun render(name: String, resolve: suspend () -> PendingPreviewTarget?) {
        ui.previewFileName.text = name
        ui.previewLoading.isVisible = true
        ui.previewError.isVisible = false
        ui.previewImage.contentDescription = name
        try {
            try {
                val target = resolve()
                when (target?.type) {
                    PendingPreviewType.IMAGE -> showImage(target.file)
                    PendingPreviewType.VIDEO -> {
                        previewPendingVideo(ui, target.file, windowManager, secure)
                        showFailure() // Playback only returns on an error.
                    }
                    PendingPreviewType.AUDIO -> {
                        try {
                            previewPendingAudio(ui.audioPreview.controls, target.file) {
                                ui.audioPreview.root.isVisible = true
                                ui.previewLoading.isVisible = false
                            }
                        } finally { ui.audioPreview.root.isVisible = false }
                        showFailure()
                    }
                    PendingPreviewType.PDF -> showPdf(target.file)
                    PendingPreviewType.TEXT -> if (secure) showFailure() else showText(target.file)
                    null -> showFailure()
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                showFailure()
            } catch (_: OutOfMemoryError) {
                showFailure()
            }
            awaitCancellation()
        } finally {
            // Drop drawable references without recycling a bitmap that may still be in a render frame.
            ui.previewImage.setImageDrawable(null)
            ui.previewImage.isVisible = false
            ui.pdfControls.isVisible = false
            ui.previewText.text = null
            ui.textPreview.isVisible = false
        }
    }

    private suspend fun showImage(file: File) {
        val bitmap = loadPendingPreview { decodePendingImage(file, PREVIEW_BITMAP_EDGE) } ?: return showFailure()
        ui.previewImage.setImageBitmap(bitmap)
        ui.previewImage.isVisible = true
        ui.previewLoading.isVisible = false
    }

    private suspend fun showPdf(file: File) {
        requestedPage.collectLatest { index ->
            ui.previousPage.isEnabled = false
            ui.nextPage.isEnabled = false
            ui.previewImage.setImageDrawable(null)
            ui.previewImage.isVisible = false
            ui.previewError.isVisible = false
            ui.previewLoading.isVisible = true
            val page = loadPendingPreview { renderPendingPdfPage(file, index) }
            if (page == null) {
                ui.pdfControls.isVisible = false
                showFailure()
                return@collectLatest
            }
            ui.previewImage.setImageBitmap(page.bitmap)
            ui.previewImage.isVisible = true
            val renderedIndex = page.index // Click listeners don't retain the rendered bitmap.
            ui.pageNumber.text = context.getString(R.string.incoming_preview_page, renderedIndex + 1, page.count)
            ui.previousPage.onBouncyClick { requestedPage.value = renderedIndex - 1 }
            ui.nextPage.onBouncyClick { requestedPage.value = renderedIndex + 1 }
            ui.previousPage.isEnabled = renderedIndex > 0
            ui.nextPage.isEnabled = renderedIndex < page.count - 1
            ui.pdfControls.isVisible = true
            ui.previewLoading.isVisible = false
        }
    }

    private suspend fun showText(file: File) {
        val text = loadPendingPreview { readPendingText(file) } ?: return showFailure()
        ui.previewText.text = text.text.ifEmpty { context.getString(R.string.incoming_preview_text_empty) }
        ui.textTruncated.isVisible = text.truncated
        ui.textPreview.isVisible = true
        ui.previewLoading.isVisible = false
    }

    private fun showFailure() {
        ui.previewLoading.isVisible = false
        ui.previewError.isVisible = true
    }
}
