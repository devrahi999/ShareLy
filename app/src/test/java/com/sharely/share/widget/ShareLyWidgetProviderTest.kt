package com.sharely.share.widget

import com.sharely.share.R
import com.sharely.share.ui.main.MainActivity
import com.sharely.share.widget.ShareLyWidgetProvider.Companion.ACTION_WIDGET_TOGGLE_LOCAL
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareLyWidgetProviderTest {
    @Test
    fun activeSharingShowsEmeraldStatusAndSendsAStopRequest() {
        val state = WidgetPowerState.from(active = true)
        assertEquals(R.string.widget_sharing_active, state.status)
        assertEquals(R.color.widget_primary, state.statusColor)
        assertEquals(R.drawable.bg_widget_power_active, state.background)
        assertEquals(R.drawable.ic_widget_power_active, state.icon)
        assertEquals(R.string.widget_stop_local, state.description)
        // Even if setup is needed, stopping a live session doesn't require opening the app.
        val tap = state.tap(widgetId = 14, needsSetup = true)
        assertEquals(WidgetTap(ACTION_WIDGET_TOGGLE_LOCAL, 14, startLocal = false), tap)
        assertTrue(tap.isBroadcast)
    }

    @Test
    fun inactiveSharingShowsMutedStatusAndSendsAStartRequest() {
        val state = WidgetPowerState.from(active = false)
        assertEquals(R.string.widget_sharing_off, state.status)
        assertEquals(R.color.widget_text_secondary, state.statusColor)
        assertEquals(R.drawable.bg_widget_power_idle, state.background)
        assertEquals(R.drawable.ic_widget_power_idle, state.icon)
        assertEquals(R.string.widget_start_local, state.description)
        val tap = state.tap(widgetId = 14, needsSetup = false)
        assertEquals(WidgetTap(ACTION_WIDGET_TOGGLE_LOCAL, 14, startLocal = true), tap)
        assertTrue(tap.isBroadcast)
    }

    @Test
    fun incompleteSetupOpensLocalHomeWithoutSendingAToggleExtra() {
        val tap = WidgetPowerState.OFF.tap(widgetId = 14, needsSetup = true)
        assertEquals(WidgetTap(MainActivity.ACTION_SHOW_LOCAL, 14), tap)
        assertFalse(tap.isBroadcast)
    }

    @Test
    fun startAndStopPendingIntentsKeepSeparateExtrasForEachWidget() {
        val taps = listOf(14, 15).flatMap { id -> WidgetPowerState.entries.map { it.tap(id, needsSetup = false) } }
        assertEquals(taps.size, taps.map { it.requestCode }.toSet().size)
        assertNotEquals(taps.first().startLocal, taps[1].startLocal)
    }

    @Test
    fun widgetDefaultsToFourByTwoWithResizeInBothDirectionsAndNoPolling() {
        val main = listOf(File("src/main"), File("app/src/main")).first { it.resolve("AndroidManifest.xml").isFile }
        val info = DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(main.resolve("res/xml/sharely_widget_info.xml")).documentElement
        val expected = mapOf(
            "minWidth" to "250dp",
            "minHeight" to "110dp",
            "targetCellWidth" to "4",
            "targetCellHeight" to "2",
            "resizeMode" to "horizontal|vertical",
            "widgetCategory" to "home_screen",
            "updatePeriodMillis" to "0",
            "initialLayout" to "@layout/widget_sharely",
        )
        for ((attribute, value) in expected) {
            assertEquals(attribute, value, info.getAttributeNS("http://schemas.android.com/apk/res/android", attribute))
        }
    }
}
