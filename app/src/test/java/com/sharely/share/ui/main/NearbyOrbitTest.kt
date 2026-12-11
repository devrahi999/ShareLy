package com.sharely.share.ui.main

import com.sharely.share.nearby.NearbyPeer
import com.sharely.share.server.NetworkUtils
import com.sharely.share.ui.view.OrbitBox
import com.sharely.share.ui.view.OrbitSlots
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyOrbitTest {
    @Test fun displaysAtMostSixSlotsAndCountsOnlyTheHiddenPhones() {
        val address = checkNotNull(NetworkUtils.privateIpv4("192.168.1.10"))
        val peers = List(48) { NearbyPeer("device-$it", "Phone $it", address, 8080, false) }
        for (count in 0..peers.size) {
            val orbit = nearbyOrbitItems(peers.take(count))
            val visible = if (count > 6) 5 else count
            assertEquals(peers.take(visible), orbit.filterIsInstance<NearbyOrbitItem.Device>().map { it.peer })
            assertEquals(minOf(count, 6), orbit.size)
            assertEquals(if (count > 6) listOf(NearbyOrbitItem.More(count - 5)) else emptyList(), orbit.filterIsInstance<NearbyOrbitItem.More>())
        }
    }

    @Test fun slotsStayInsideTheCardAndClearOfThePowerButtonAtFullHeight() {
        val height = 256
        val beacon = 88
        // Includes 360dp and 390dp after removing page/card padding, a narrow window, and tablet width.
        for (width in listOf(240, 295, 296, 326, 536)) {
            val orbit = OrbitSlots(width, height, beacon, 96, 6, 336)
            assertTrue(orbit.nodeWidth in 48..96)
            val center = OrbitBox((width - beacon) / 2, (height - beacon) / 2, (width + beacon) / 2, (height + beacon) / 2)
            val boxes = List(OrbitSlots.CAPACITY) { orbit.bounds(it, orbit.nodeMaxHeight) }
            boxes.forEachIndexed { index, box ->
                assertTrue(box.left >= 0 && box.top >= 0 && box.right <= width && box.bottom <= height)
                assertFalse(box.overlaps(center))
                assertTrue(boxes.take(index).none { box.overlaps(it) })
                val mirrored = orbit.bounds(index, orbit.nodeMaxHeight, rtl = true)
                assertEquals(OrbitBox(width - box.right, box.top, width - box.left, box.bottom), mirrored)
                assertFalse(mirrored.overlaps(center))
            }
        }
    }

    private fun OrbitBox.overlaps(other: OrbitBox) = left < other.right && right > other.left && top < other.bottom && bottom > other.top
}
