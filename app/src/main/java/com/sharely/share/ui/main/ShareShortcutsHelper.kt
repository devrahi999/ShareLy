package com.sharely.share.ui.main

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import com.sharely.share.R
import com.sharely.share.data.repository.QueueTarget

internal object ShareShortcutsHelper {
    const val CATEGORY = "com.sharely.share.category.SHARE_TARGET"

    enum class LauncherDestination(val action: String) {
        SEND_LOCAL("com.sharely.share.action.OPEN_LOCAL_SEND"),
        SEND_ONLINE("com.sharely.share.action.OPEN_ONLINE_SEND"),
        SCAN_QR("com.sharely.share.action.SCAN_QR"),
    }

    data class Shortcut(
        val id: String,
        val target: QueueTarget,
        val launchAction: String,
        @get:StringRes val label: Int,
        @get:DrawableRes val icon: Int,
    )

    val shortcuts = listOf(
        Shortcut("share_local_wifi", QueueTarget.LOCAL, LauncherDestination.SEND_LOCAL.action,
            R.string.shortcut_send_local_label, R.drawable.ic_share_shortcut_local),
        Shortcut("share_online_p2p", QueueTarget.ONLINE, LauncherDestination.SEND_ONLINE.action,
            R.string.online_send, R.drawable.ic_share_shortcut_online),
    )

    fun sharedFileTarget(action: String?, shortcutId: String?): QueueTarget? = when (action) {
        Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> shortcuts.firstOrNull { it.id == shortcutId }?.target
        else -> null
    }

    fun launcherDestination(action: String?): LauncherDestination? = LauncherDestination.entries.firstOrNull { it.action == action }

    // Keep this cutover in sync with res/xml-v29/shortcuts.xml. The dynamic Send entries serve
    // both the launcher and Direct Share; publishing them alongside their static counterparts duplicates them.
    fun dynamicShortcutsFor(sdk: Int): List<Shortcut> = if (sdk >= Build.VERSION_CODES.Q) shortcuts else emptyList()

    fun publish(context: Context) {
        val items = dynamicShortcutsFor(Build.VERSION.SDK_INT)
        if (items.isEmpty()) return
        try {
            val activity = ComponentName(context, MainActivity::class.java)
            val dynamicShortcuts = items.mapIndexed { rank, item ->
                ShortcutInfoCompat.Builder(context, item.id)
                    .setActivity(activity)
                    .setShortLabel(context.getString(item.label))
                    .setIcon(IconCompat.createWithResource(context, item.icon))
                    .setCategories(setOf(CATEGORY))
                    .setLongLived(true)
                    .setRank(rank)
                    .setIntent(Intent(item.launchAction).setComponent(activity))
                    .build()
            }
            ShortcutManagerCompat.setDynamicShortcuts(context, dynamicShortcuts)
        } catch (error: RuntimeException) {
            Log.w("ShareLyShortcuts", "Could not publish sharing shortcuts", error)
        }
    }
}
