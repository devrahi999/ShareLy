package com.sharely.share.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ThumbnailSizeTest {
    @Test
    fun preservesAspectRatioWithoutUpscaling() {
        assertEquals(ThumbnailSize(44, 25), thumbnailDimensions(44, 25))
        assertEquals(ThumbnailSize(240, 135), thumbnailDimensions(3840, 2160))
        assertEquals(ThumbnailSize(135, 240), thumbnailDimensions(2160, 3840))
        assertEquals(ThumbnailSize(240, 1), thumbnailDimensions(Int.MAX_VALUE, 1))
        assertEquals(ThumbnailSize(1, 240), thumbnailDimensions(1, Int.MAX_VALUE))
        assertNull(thumbnailDimensions(0, 30))
    }

    @Test
    fun boundsDecodeOnBothAxesWithPowerOfTwoSampling() {
        assertEquals(1, thumbnailSampleSize(240, 130))
        assertEquals(8, thumbnailSampleSize(3840, 2160))
        assertEquals(8, thumbnailSampleSize(2160, 3840))
        val sample = checkNotNull(thumbnailSampleSize(1, Int.MAX_VALUE))
        assertTrue(sample > 1 && sample.countOneBits() == 1)
        assertTrue(Int.MAX_VALUE.toLong() <= 480L * sample)
        assertNull(thumbnailSampleSize(-1, 30))
    }
}
