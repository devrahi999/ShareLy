package com.sharely.share.server

internal const val THUMBNAIL_EDGE = 240
private const val DECODE_EDGE = THUMBNAIL_EDGE * 2

internal data class ThumbnailSize(val width: Int, val height: Int)

/** Bound both dimensions, including very tall images, and use a power of two for BitmapFactory. */
internal fun thumbnailSampleSize(width: Int, height: Int): Int? {
    if (width <= 0 || height <= 0) return null
    var sample = 1
    val longest = maxOf(width, height).toLong()
    while (longest > DECODE_EDGE.toLong() * sample) sample *= 2
    return sample
}

internal fun thumbnailDimensions(width: Int, height: Int): ThumbnailSize? {
    if (width <= 0 || height <= 0) return null
    val longest = maxOf(width, height)
    fun scale(size: Int) = if (longest <= THUMBNAIL_EDGE) size
        else ((size.toLong() * THUMBNAIL_EDGE + longest / 2) / longest).toInt().coerceAtLeast(1)
    return ThumbnailSize(scale(width), scale(height))
}
