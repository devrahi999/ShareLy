package com.sharely.share.ui.main

import android.graphics.Color
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

internal object ConnectionQr {
    fun qrPixels(url: String, sizePx: Int): IntArray {
        val matrix = QRCodeWriter().encode(
            url,
            BarcodeFormat.QR_CODE,
            sizePx,
            sizePx,
            mapOf(EncodeHintType.MARGIN to 4),
        )
        require(matrix.width == sizePx && matrix.height == sizePx) { "QR frame is too small" }
        return IntArray(sizePx * sizePx) { pixel ->
            if (matrix[pixel % sizePx, pixel / sizePx]) Color.BLACK else Color.WHITE
        }
    }
}
