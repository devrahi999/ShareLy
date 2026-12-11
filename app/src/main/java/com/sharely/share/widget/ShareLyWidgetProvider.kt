package com.sharely.share.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.widget.RemoteViews
import androidx.annotation.ColorRes
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.ShareSession
import com.sharely.share.ui.main.MainActivity
import com.sharely.share.ui.main.ShareShortcutsHelper.LauncherDestination

class ShareLyWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(context: Context, appWidgetManager: AppWidgetManager, appWidgetIds: IntArray) {
        updateWidgets(context, appWidgetManager, appWidgetIds)
    }

    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) {
        updateWidgets(context, manager, intArrayOf(id))
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_WIDGET_TOGGLE_LOCAL) {
            super.onReceive(context, intent)
            return
        }
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val app = context.applicationContext as ShareLyApp
        val manager = AppWidgetManager.getInstance(context) ?: return
        if (!intent.hasExtra(EXTRA_START_LOCAL) ||
            id !in manager.getAppWidgetIds(ComponentName(context, ShareLyWidgetProvider::class.java))
        ) return
        // A second tap on an old rendering must not undo the first tap.
        val start = intent.getBooleanExtra(EXTRA_START_LOCAL, false)
        when (app.session.value) {
            is ShareSession.Active -> if (!start) app.stopSharing()
            ShareSession.Idle, is ShareSession.Failed -> {
                // A cached widget can predate a permission or app change. Recheck before starting.
                if (start && (app.needsLocalSharingSetup() || !app.startSharing())) {
                    app.refreshHomeWidget()
                    try {
                        context.startActivity(WidgetTap(MainActivity.ACTION_SHOW_LOCAL, id).intent(context))
                    } catch (error: RuntimeException) {
                        Log.w(TAG, "Could not open local sharing", error)
                    }
                }
            }
            ShareSession.Starting, ShareSession.Stopping -> Unit // Ignore repeat taps while changing state.
        }
    }

    internal companion object {
        const val ACTION_WIDGET_TOGGLE_LOCAL = "com.sharely.share.ACTION_WIDGET_TOGGLE_LOCAL"
        const val EXTRA_START_LOCAL = "com.sharely.share.extra.WIDGET_START_LOCAL"
        private const val TAG = "ShareLyWidget"
        private val refreshLock = Any()
        private val quickActions = listOf(
            R.id.widgetSendLocal to LauncherDestination.SEND_LOCAL,
            R.id.widgetSendOnline to LauncherDestination.SEND_ONLINE,
            R.id.widgetScanQr to LauncherDestination.SCAN_QR,
        )

        fun updateAllWidgets(context: Context) {
            val manager = AppWidgetManager.getInstance(context) ?: return
            updateWidgets(context, manager, manager.getAppWidgetIds(ComponentName(context, ShareLyWidgetProvider::class.java)))
        }

        private fun updateWidgets(context: Context, manager: AppWidgetManager, ids: IntArray) {
            if (ids.isEmpty()) return
            // Serialize service-driven refreshes with launcher callbacks, and read state at render time.
            synchronized(refreshLock) {
                val app = context.applicationContext as ShareLyApp
                val state = WidgetPowerState.from(app.session.value is ShareSession.Active)
                val needsSetup = state == WidgetPowerState.OFF && app.needsLocalSharingSetup()
                try {
                    for (id in ids) {
                        val views = RemoteViews(context.packageName, R.layout.widget_sharely).apply {
                            setTextViewText(R.id.widgetSubtitle, context.getString(state.status))
                            setTextColor(R.id.widgetSubtitle, context.getColor(state.statusColor))
                            setInt(R.id.widgetPower, "setBackgroundResource", state.background)
                            setImageViewResource(R.id.widgetPower, state.icon)
                            setContentDescription(R.id.widgetPower, context.getString(if (needsSetup) R.string.widget_setup_local else state.description))
                            setOnClickPendingIntent(R.id.widgetPower, state.tap(id, needsSetup).pendingIntent(context))
                            for ((view, destination) in quickActions) {
                                setOnClickPendingIntent(view, WidgetTap(destination.action, id).pendingIntent(context))
                            }
                        }
                        manager.updateAppWidget(id, views)
                    }
                } catch (error: RuntimeException) {
                    Log.w(TAG, "Could not update the home screen widget", error)
                }
            }
        }
    }
}

internal enum class WidgetPowerState(
    @get:StringRes val status: Int,
    @get:ColorRes val statusColor: Int,
    @get:DrawableRes val background: Int,
    @get:DrawableRes val icon: Int,
    @get:StringRes val description: Int,
) {
    ON(R.string.widget_sharing_active, R.color.widget_primary, R.drawable.bg_widget_power_active,
        R.drawable.ic_widget_power_active, R.string.widget_stop_local),
    OFF(R.string.widget_sharing_off, R.color.widget_text_secondary, R.drawable.bg_widget_power_idle,
        R.drawable.ic_widget_power_idle, R.string.widget_start_local);

    fun tap(widgetId: Int, needsSetup: Boolean): WidgetTap {
        // Use an activity PendingIntent for setup instead of relying on a background activity launch.
        return if (this == OFF && needsSetup) WidgetTap(MainActivity.ACTION_SHOW_LOCAL, widgetId)
        else WidgetTap(ShareLyWidgetProvider.ACTION_WIDGET_TOGGLE_LOCAL, widgetId, startLocal = this == OFF)
    }

    companion object {
        fun from(active: Boolean) = if (active) ON else OFF
    }
}

/** The desired action is fixed when rendered; the receiver checks it against the live session. */
internal data class WidgetTap(val action: String, val widgetId: Int, val startLocal: Boolean? = null) {
    val isBroadcast get() = startLocal != null
    // Start and stop must not share a PendingIntent, since UPDATE_CURRENT would replace their extras.
    val requestCode get() = if (startLocal == false) widgetId.inv() else widgetId

    fun intent(context: Context): Intent = (if (isBroadcast) {
        Intent(context, ShareLyWidgetProvider::class.java).addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
    } else {
        Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }).setAction(action).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, widgetId).apply {
        startLocal?.let { putExtra(ShareLyWidgetProvider.EXTRA_START_LOCAL, it) }
    }

    fun pendingIntent(context: Context): PendingIntent {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return if (isBroadcast) PendingIntent.getBroadcast(context, requestCode, intent(context), flags)
        else PendingIntent.getActivity(context, requestCode, intent(context), flags)
    }
}
