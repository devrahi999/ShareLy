package com.sharely.share.ui.main

import android.content.Intent
import com.sharely.share.R
import com.sharely.share.data.repository.QueueTarget
import com.sharely.share.ui.main.ShareShortcutsHelper.LauncherDestination
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import org.w3c.dom.NodeList

class ShareShortcutsHelperTest {
    @Test
    fun definesTwoStableShortcutsWithTheSendDraftLabelsAndDistinctIcons() {
        val shortcuts = ShareShortcutsHelper.shortcuts
        assertEquals(listOf("share_local_wifi", "share_online_p2p"), shortcuts.map { it.id })
        assertEquals(listOf(QueueTarget.LOCAL, QueueTarget.ONLINE), shortcuts.map { it.target })
        assertEquals(listOf(R.string.shortcut_send_local_label, R.string.online_send), shortcuts.map { it.label })
        assertEquals(2, shortcuts.map { it.icon }.distinct().size)
        assertEquals(2, shortcuts.map { it.launchAction }.distinct().size)
    }

    @Test
    fun onlyRecognizedShortcutIdsRouteSingleAndMultipleSharesDirectly() {
        for (shortcut in ShareShortcutsHelper.shortcuts) {
            assertEquals(shortcut.target, ShareShortcutsHelper.sharedFileTarget(Intent.ACTION_SEND, shortcut.id))
            assertEquals(shortcut.target, ShareShortcutsHelper.sharedFileTarget(Intent.ACTION_SEND_MULTIPLE, shortcut.id))
            assertNull(ShareShortcutsHelper.sharedFileTarget(Intent.ACTION_MAIN, shortcut.id))
            assertNull(ShareShortcutsHelper.sharedFileTarget(shortcut.launchAction, shortcut.id))
        }
        assertNull(ShareShortcutsHelper.sharedFileTarget(Intent.ACTION_SEND, null))
        assertNull(ShareShortcutsHelper.sharedFileTarget(Intent.ACTION_SEND_MULTIPLE, "unknown"))
        assertNull(ShareShortcutsHelper.sharedFileTarget(Intent.ACTION_SEND, "shortcut_send_local"))
        assertNull(ShareShortcutsHelper.sharedFileTarget(Intent.ACTION_SEND_MULTIPLE, "shortcut_send_online"))
    }

    @Test
    fun launcherActionsRouteWithoutTreatingShareIntentsAsLaunches() {
        assertEquals(LauncherDestination.SEND_LOCAL, ShareShortcutsHelper.launcherDestination(ShareShortcutsHelper.shortcuts[0].launchAction))
        assertEquals(LauncherDestination.SEND_ONLINE, ShareShortcutsHelper.launcherDestination(ShareShortcutsHelper.shortcuts[1].launchAction))
        assertEquals(LauncherDestination.SCAN_QR, ShareShortcutsHelper.launcherDestination("com.sharely.share.action.SCAN_QR"))
        for (unrelated in listOf(null, Intent.ACTION_MAIN, Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE, "shortcut_scan_qr")) {
            assertNull(ShareShortcutsHelper.launcherDestination(unrelated))
        }
    }

    @Test
    fun staticLauncherShortcutsUseRecognizedActionsAndTheMainActivity() {
        val shortcuts = resource("res/xml/shortcuts.xml").getElementsByTagName("shortcut").elements()
        assertEquals(listOf("shortcut_scan_qr", "shortcut_send_local", "shortcut_send_online"), shortcuts.map { it.android("shortcutId") })
        assertEquals(3, shortcuts.map { it.android("icon") }.filter(String::isNotEmpty).distinct().size)
        assertEquals(listOf("@string/scan_qr", "@string/shortcut_send_local_label", "@string/online_send"), shortcuts.map { it.android("shortcutShortLabel") })
        val destinations = shortcuts.map { shortcut ->
            assertEquals("true", shortcut.android("enabled"))
            val launch = shortcut.getElementsByTagName("intent").elements().single()
            assertEquals("com.sharely.share", launch.android("targetPackage"))
            assertEquals("com.sharely.share.ui.main.MainActivity", launch.android("targetClass"))
            ShareShortcutsHelper.launcherDestination(launch.android("action"))
        }
        assertEquals(listOf(LauncherDestination.SCAN_QR, LauncherDestination.SEND_LOCAL, LauncherDestination.SEND_ONLINE), destinations)
    }

    @Test
    fun launcherHasThreeUniqueIdsAndLabelsAcrossStaticAndDynamicShortcuts() {
        val labelsByName = listOf("strings", "strings_local_controls", "strings_online").flatMap { file ->
            resource("res/values/$file.xml").getElementsByTagName("string").elements()
        }.associate { "@string/${it.getAttribute("name")}" to it.textContent }

        for (sdk in listOf(25, 28, 29, 33, 36)) {
            val xml = if (sdk < 29) "xml" else "xml-v29"
            val static = resource("res/$xml/shortcuts.xml").getElementsByTagName("shortcut").elements()
            val dynamic = ShareShortcutsHelper.dynamicShortcutsFor(sdk)
            val ids = static.map { it.android("shortcutId") } + dynamic.map { it.id }
            val labels = static.map { it.android("shortcutShortLabel") } + dynamic.map { shortcut ->
                val name = R.string::class.java.fields.single { it.getInt(null) == shortcut.label }.name
                "@string/$name"
            }
            val actions = static.map { it.getElementsByTagName("intent").elements().single().android("action") } +
                dynamic.map { it.launchAction }

            assertEquals("API $sdk IDs", 3, ids.toSet().size)
            assertEquals("API $sdk labels", listOf("Scan QR", "Send Local", "Send Online"), labels.map(labelsByName::getValue))
            assertEquals("API $sdk actions", listOf(LauncherDestination.SCAN_QR, LauncherDestination.SEND_LOCAL, LauncherDestination.SEND_ONLINE),
                actions.map(ShareShortcutsHelper::launcherDestination))
        }
    }

    @Test
    fun manifestAndShareTargetDeclareTheSameActivityAndMimeCoverage() {
        val activityName = "com.sharely.share.ui.main.MainActivity"
        val expectedMime = setOf("image/*", "video/*", "audio/*", "application/pdf", "application/*", "text/plain", "*/*")
        val manifest = resource("AndroidManifest.xml")
        val activity = manifest.getElementsByTagName("activity").elements().single { it.android("name") == activityName }
        assertEquals("true", activity.android("exported"))
        assertEquals("singleTask", activity.android("launchMode"))
        val metadata = activity.getElementsByTagName("meta-data").elements().single { it.android("name") == "android.app.shortcuts" }
        assertEquals("@xml/shortcuts", metadata.android("resource"))
        val filters = activity.getElementsByTagName("intent-filter").elements()
        assertTrue(filters.any { filter -> filter.hasAction(Intent.ACTION_MAIN) &&
            filter.getElementsByTagName("category").elements().any { it.android("name") == Intent.CATEGORY_LAUNCHER } })
        for (action in listOf(Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE)) {
            val filter = filters.single { it.hasAction(action) }
            assertEquals(expectedMime, filter.mimeTypes())
            assertTrue(filter.getElementsByTagName("category").elements().any { it.android("name") == Intent.CATEGORY_DEFAULT })
        }
        val target = resource("res/xml-v29/shortcuts.xml").getElementsByTagName("share-target").elements().single()
        assertEquals(activityName, target.android("targetClass"))
        assertEquals(expectedMime, target.mimeTypes())
        assertEquals(ShareShortcutsHelper.CATEGORY, target.getElementsByTagName("category").elements().single().android("name"))
    }

    private fun Element.mimeTypes() = getElementsByTagName("data").elements().map { it.android("mimeType") }.toSet()
    private fun Element.hasAction(action: String) = getElementsByTagName("action").elements().any { it.android("name") == action }
    private fun Element.android(name: String) = getAttributeNS("http://schemas.android.com/apk/res/android", name)
    private fun NodeList.elements() = List(length) { item(it) as Element }

    private fun resource(path: String): Element {
        val sourceDir = listOf(File("src/main"), File("app/src/main")).first { it.resolve("AndroidManifest.xml").isFile }
        return DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }
            .newDocumentBuilder().parse(sourceDir.resolve(path)).documentElement
    }
}
