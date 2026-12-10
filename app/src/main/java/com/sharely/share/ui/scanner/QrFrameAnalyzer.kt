package com.sharely.share.ui.scanner

import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.ReaderException
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader

internal class QrFrameAnalyzer(private val onDecoded: (String) -> Unit) : ImageAnalysis.Analyzer {
    private val reader = QRCodeReader()
    private val hints = mapOf(DecodeHintType.TRY_HARDER to true)
    private var luminance = ByteArray(0)

    override fun analyze(image: ImageProxy) {
        val decoded = try {
            decode(image)
        } finally {
            image.close()
        }
        decoded?.let(onDecoded)
    }

    private fun decode(image: ImageProxy): String? {
        val plane = image.planes.firstOrNull() ?: return null
        val width = image.width
        val height = image.height
        val side = minOf(width, height)
        if (side <= 0) return null
        val rowStride = plane.rowStride
        val pixelStride = plane.pixelStride
        if (rowStride <= 0 || pixelStride <= 0) return null

        // Copy only the center square of the Y plane. ZXing handles rotations of the QR itself.
        val buffer = plane.buffer.duplicate()
        val start = buffer.position() + ((height - side) / 2) * rowStride + ((width - side) / 2) * pixelStride
        if (start + (side - 1L) * (rowStride + pixelStride) >= buffer.limit()) return null
        val needed = side * side
        if (luminance.size != needed) luminance = ByteArray(needed)
        for (row in 0 until side) {
            val offset = start + row * rowStride
            if (pixelStride == 1) {
                buffer.position(offset)
                buffer.get(luminance, row * side, side)
            } else {
                for (column in 0 until side) {
                    luminance[row * side + column] = buffer.get(offset + column * pixelStride)
                }
            }
        }

        val source = PlanarYUVLuminanceSource(luminance, side, side, 0, 0, side, side, false)
        return try {
            reader.decode(BinaryBitmap(HybridBinarizer(source)), hints).text
        } catch (_: ReaderException) {
            null // A frame without a readable QR is normal.
        } finally {
            reader.reset()
        }
    }
}
