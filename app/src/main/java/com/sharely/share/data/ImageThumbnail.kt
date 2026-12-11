package com.sharely.share.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.sharely.share.server.thumbnailDimensions
import com.sharely.share.server.thumbnailSampleSize
import java.io.ByteArrayOutputStream
import java.io.InputStream

internal fun thumbnailJpeg(open: () -> InputStream): ByteArray? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, bounds) }
    val sample = thumbnailSampleSize(bounds.outWidth, bounds.outHeight) ?: return null
    val options = BitmapFactory.Options().apply {
        inSampleSize = sample
        inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = open().use { BitmapFactory.decodeStream(it, null, options) } ?: return null
    try {
        val size = thumbnailDimensions(decoded.width, decoded.height) ?: return null
        val scaled = Bitmap.createScaledBitmap(decoded, size.width, size.height, true)
        try {
            val bytes = ByteArrayOutputStream()
            return if (scaled.compress(Bitmap.CompressFormat.JPEG, 80, bytes)) bytes.toByteArray() else null
        } finally {
            if (scaled !== decoded) scaled.recycle()
        }
    } finally {
        decoded.recycle()
    }
}
