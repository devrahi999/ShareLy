package com.sharely.share

import android.app.Application
import android.os.SystemClock
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.SettingsManager
import com.sharely.share.data.ShareFailure
import com.sharely.share.data.ShareSession
import com.sharely.share.data.db.AppDatabase
import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.p2p.WebRtcP2PManager
import com.sharely.share.service.ShareForegroundService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ShareLyApp : Application() {
    val settingsManager by lazy { SettingsManager(this) }
    val database by lazy { AppDatabase.open(this) }
    internal val fileQueues = FileQueueRepository()
    val clipboard = ClipboardRepository()
    internal val pendingIncoming by lazy { PendingIncomingRepository(cacheDir) }
    private val pendingOnlineIncoming by lazy { PendingIncomingRepository(cacheDir, "incoming_online_pending") }
    internal val onlineTransfers by lazy {
        WebRtcP2PManager(
            this, fileQueues.onlineQueue, settingsManager, { database.transferDao() }, pendingOnlineIncoming,
            requestForeground = { id ->
                ContextCompat.startForegroundService(this, ShareForegroundService.startOnlineIntent(this, id))
            },
            onIncoming = ::notifyIncoming,
        )
    }
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    internal val incomingCacheReady by lazy {
        processScope.launch(start = CoroutineStart.LAZY) {
            pendingIncoming.purgeOrphans()
            pendingOnlineIncoming.purgeOrphans()
        }
    }
    private val _incomingNotice = MutableStateFlow<IncomingNotice?>(null)
    internal val incomingNotice = _incomingNotice.asStateFlow()
    private val _session = MutableStateFlow<ShareSession>(ShareSession.Idle)
    internal val session = _session.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(settingsManager.themeMode)
        incomingCacheReady.start()
    }

    fun startSharing(): Boolean {
        if (_session.value !is ShareSession.Idle && _session.value !is ShareSession.Failed) return false
        _session.value = ShareSession.Starting
        return try {
            ContextCompat.startForegroundService(this, ShareForegroundService.startIntent(this))
            true
        } catch (error: RuntimeException) {
            Log.w("ShareLyApp", "Could not start the local sharing service", error)
            fileQueues.localQueue.unpublish()
            _session.value = ShareSession.Failed(ShareFailure.START_FAILED)
            false
        }
    }

    fun stopSharing() {
        if (_session.value is ShareSession.Starting || _session.value is ShareSession.Active) {
            fileQueues.localQueue.unpublish()
            _session.value = ShareSession.Stopping
        }
    }

    internal fun publishSession(state: ShareSession) {
        _session.value = state
    }

    internal fun notifyIncoming(receipt: IncomingReceipt) {
        _incomingNotice.value = IncomingNotice(receipt, SystemClock.elapsedRealtime() + 5_500L)
    }

    internal fun dismissIncoming(notice: IncomingNotice) {
        _incomingNotice.compareAndSet(notice, null)
    }

    internal class IncomingNotice(val receipt: IncomingReceipt, val expiresAt: Long)
}
