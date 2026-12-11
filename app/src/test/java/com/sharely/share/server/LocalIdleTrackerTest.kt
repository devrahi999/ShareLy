package com.sharely.share.server

import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.StagedFile
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalIdleTrackerTest {
    private var now = 0L
    private val activity = LocalIdleTracker { now }

    @Test
    fun expiresAtTheIdleDeadlineAndDoesNotAdmitNewWork() {
        now = 15 * MINUTE - 1
        assertFalse(activity.stopIfIdle(15))
        now++
        assertTrue(activity.stopIfIdle(15))
        assertFalse(activity.recordActivity())
        assertNull(activity.beginTransfer())
        assertFalse(activity.stopIfIdle(15)) // Post the stop notification only once.
    }

    @Test
    fun givesAFreshIdleWindowAfterTheLastOverlappingTransferEnds() {
        now = 10 * MINUTE // A transfer wins admission at the deadline before the watchdog runs.
        val upload = checkNotNull(activity.beginTransfer())
        now += 40 * MINUTE
        val download = checkNotNull(activity.beginTransfer())
        assertFalse(activity.stopIfIdle(10))
        upload.close()
        upload.close()
        now += 40 * MINUTE
        assertFalse(activity.stopIfIdle(10))

        download.close()
        now += 10 * MINUTE - 1
        assertFalse(activity.stopIfIdle(10))
        now++
        assertTrue(activity.stopIfIdle(10))
    }

    @Test
    fun neverDoesNotExpireEvenAfterDaysAndNewSettingsUseTheLastActivity() {
        now = 5 * 24 * 60 * MINUTE
        assertFalse(activity.stopIfIdle(0))
        checkNotNull(activity.beginTransfer()).use {
            now += 30 * MINUTE
            assertFalse(activity.stopIfIdle(0))
            assertFalse(activity.stopIfIdle(30))
        }
        now += 30 * MINUTE
        assertFalse(activity.stopIfIdle(0))
        assertTrue(activity.stopIfIdle(30))
    }

    @Test
    fun localStagingAndPublicationRefreshActivityButOnlineStagingDoesNot() {
        val queues = FileQueueRepository { activity.recordActivity() }
        val file = StagedFile("content://local/photo", "photo.png", 1, "image/png")
        now = 9 * MINUTE
        assertTrue(queues.localQueue.stage(listOf(file)))
        now = 17 * MINUTE
        assertFalse(activity.stopIfIdle(10))
        assertTrue(queues.localQueue.publish(listOf(file.id)))
        now = 26 * MINUTE
        assertFalse(activity.stopIfIdle(10))
        assertTrue(queues.onlineQueue.stage(listOf(file)))
        now = 27 * MINUTE
        assertTrue(activity.stopIfIdle(10))
    }

    private companion object { const val MINUTE = 60_000L }
}
