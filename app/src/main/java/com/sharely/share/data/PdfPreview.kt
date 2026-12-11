package com.sharely.share.data

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.IOException
import kotlin.math.roundToInt

internal data class PreviewPdfPage(val index: Int, val count: Int, val bitmap: Bitmap)

/** Consumes the descriptor. Render a single bounded page instead of exposing the document. */
internal fun renderPdfPage(descriptor: ParcelFileDescriptor, requestedPage: Int, maxEdge: Int): PreviewPdfPage? {
    val renderer = try {
        PdfRenderer(descriptor)
    } catch (error: Throwable) {
        runCatching { descriptor.close() }
        throw error
    }
    return renderer.use { pdf ->
        val count = pdf.pageCount
        if (count <= 0) return@use null
        val index = requestedPage.coerceIn(0, count - 1)
        pdf.openPage(index).use { page ->
            val width = page.width
            val height = page.height
            if (width <= 0 || height <= 0) throw IOException("Invalid PDF page dimensions")
            val scale = maxEdge.toDouble() / maxOf(width, height)
            val bitmap = Bitmap.createBitmap((width * scale).roundToInt().coerceAtLeast(1),
                (height * scale).roundToInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                PreviewPdfPage(index, count, bitmap)
            } catch (error: Throwable) {
                bitmap.recycle()
                throw error
            }
        }
    }
}
