package com.sharely.share.ui.main

import com.sharely.share.data.db.TransferEntity
import com.sharely.share.server.ActiveTransfer
import com.sharely.share.server.TransferDirection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Test

class DashboardDataTest {
    @Test
    fun samplesRealBytesWithoutMixingDifferentTransferCounters() {
        val sampler = TransferRateSampler()
        val first = ActiveTransfer(TransferDirection.DOWNLOAD, 10_000L, "file.txt")
        first.addBytes(1_000)
        assertEquals(0L, sampler.sample(listOf(first), 500L).single().bytesPerSecond)
        first.addBytes(2_000)
        assertEquals(4_000L, sampler.sample(listOf(first), 1_000L).single().bytesPerSecond)

        val second = ActiveTransfer(TransferDirection.UPLOAD, null, null)
        second.addBytes(500)
        val next = sampler.sample(listOf(second), 1_500L).single()
        assertEquals(500L, next.bytes)
        assertEquals(0L, next.bytesPerSecond)
    }

    @Test
    fun groupsTransfersByLocalDateInExistingOrder() {
        fun entry(iso: String) = TransferEntity(
            fileName = "file.txt", fileSize = 1L, mimeType = "text/plain", direction = TransferEntity.DIRECTION_SENT,
            uriString = "content://local/file", timestamp = Instant.parse(iso).toEpochMilli(),
        )
        val newest = entry("2026-12-09T09:10:00Z")
        val earlier = entry("2026-12-09T01:15:00Z")
        val oldest = entry("2026-12-08T22:00:00Z")
        assertEquals(listOf(
            HistoryRow.Day(LocalDate.of(2026, 12, 9)), HistoryRow.File(newest),
            HistoryRow.Day(LocalDate.of(2026, 12, 8)), HistoryRow.File(earlier), HistoryRow.File(oldest),
        ), HistoryRow.from(listOf(newest, earlier, oldest), ZoneOffset.ofHours(-5)))
    }
}
