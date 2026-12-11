package com.sharely.share.service

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.ShareSession
import com.sharely.share.ui.main.MainActivity
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class ShareLyQuickTileService : TileService() {
    private val app get() = application as ShareLyApp
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var listener: Job? = null

    override fun onTileAdded() = render(app.session.value is ShareSession.Active)

    override fun onStartListening() {
        listener?.cancel()
        listener = scope.launch {
            app.session.map { it is ShareSession.Active }.distinctUntilChanged().collect(::render)
        }
    }

    override fun onStopListening() {
        listener?.cancel()
        listener = null
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        when (app.session.value) {
            is ShareSession.Active -> {
                app.stopSharing()
                render(false)
            }
            ShareSession.Idle, is ShareSession.Failed -> {
                if (isLocked) unlockAndRun(::startLocal) else startLocal()
            }
            ShareSession.Starting, ShareSession.Stopping -> Unit
        }
    }

    private fun startLocal() {
        // Nothing to do if Home started sharing while the lock screen was up.
        val session = app.session.value
        if (session != ShareSession.Idle && session !is ShareSession.Failed) return
        if (app.needsLocalSharingSetup() || !app.startSharing()) openSetup()
    }

    private fun openSetup() {
        val token = UUID.randomUUID().toString().also { pendingSetup = it }
        val intent = Intent(this, MainActivity::class.java).setAction(ACTION_FINISH_SETUP)
            .putExtra(EXTRA_SETUP_TOKEN, token).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivityAndCollapse(PendingIntent.getActivity(this, 0, intent,
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT or PendingIntent.FLAG_CANCEL_CURRENT))
            } else openSetupOnOlderAndroid(intent)
        } catch (error: RuntimeException) {
            pendingSetup = null
            Log.w(TAG, "Could not open sharing setup", error)
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    @Suppress("DEPRECATION")
    private fun openSetupOnOlderAndroid(intent: Intent) {
        // Only Android 14+ rejects the Intent overload and provides the PendingIntent overload.
        check(Build.VERSION.SDK_INT < 34)
        startActivityAndCollapse(intent)
    }

    private fun render(active: Boolean) {
        qsTile?.apply {
            state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            if (Build.VERSION.SDK_INT >= 29) {
                subtitle = getString(if (active) R.string.quick_tile_active else R.string.quick_tile_inactive)
            }
            updateTile()
        }
    }

    internal companion object {
        const val ACTION_FINISH_SETUP = "com.sharely.share.action.FINISH_LOCAL_SETUP"
        private const val EXTRA_SETUP_TOKEN = "local_setup_token"
        private const val TAG = "ShareLyQuickTile"
        private var pendingSetup: String? = null

        fun requestRefresh(context: Context) {
            try {
                requestListeningState(context, ComponentName(context, ShareLyQuickTileService::class.java))
            } catch (error: RuntimeException) {
                Log.w(TAG, "Could not refresh the sharing tile", error)
            }
        }

        fun consumeSetup(intent: Intent): Boolean {
            // MainActivity is exported. Only a real tile tap can start sharing via this action.
            val token = pendingSetup ?: return false
            if (intent.action != ACTION_FINISH_SETUP || runCatching { intent.getStringExtra(EXTRA_SETUP_TOKEN) }.getOrNull() != token) return false
            pendingSetup = null
            return true
        }
    }
}
