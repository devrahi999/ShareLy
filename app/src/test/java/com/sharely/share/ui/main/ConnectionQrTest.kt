package com.sharely.share.ui.main

import android.graphics.Color
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionQrTest {
    @Test
    fun previewUsesOnlyOpaqueBlackAndWhiteAndDecodesToTheDisplayedUrl() {
        val url = "http://192.168.43.1:8083"
        for (sizePx in listOf(166, 332, 498)) {
            val pixels = ConnectionQr.qrPixels(url, sizePx)
            assertTrue(pixels.all { it == Color.BLACK || it == Color.WHITE })
            assertTrue(pixels.take(sizePx).all { it == Color.WHITE })
            assertTrue(pixels.takeLast(sizePx).all { it == Color.WHITE })

            val source = RGBLuminanceSource(sizePx, sizePx, pixels)
            val qr = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source)))
            assertEquals(url, qr.text)
        }
    }
}
