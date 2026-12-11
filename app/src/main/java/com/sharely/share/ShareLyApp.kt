package com.sharely.share

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.MainThread
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import com.sharely.share.data.AndroidTransferStorage
import com.sharely.share.data.IncomingFileSaver
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.SettingsManager
import com.sharely.share.data.ShareFailure
import com.sharely.share.data.ShareSession
import com.sharely.share.data.db.AppDatabase
import com.sharely.share.data.repository.ClipboardRepository
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.PartialTransferStore
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.data.repository.deletePrivateMedia
import com.sharely.share.nearby.NearbyDiscoveryManager
import com.sharely.share.p2p.WebRtcP2PManager
import com.sharely.share.service.ShareForegroundService
import com.sharely.share.service.ShareLyQuickTileService
import com.sharely.share.ui.main.ShareShortcutsHelper
import com.sharely.share.widget.ShareLyWidgetProvider
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class ShareLyApp : Application() {
    val settingsManager by lazy { SettingsManager(this) }
    val database by lazy { AppDatabase.open(this) }
    internal val fileQueues = FileQueueRepository(::noteLocalActivity)
    val clipboard = ClipboardRepository()
    internal val transferStorage by lazy { AndroidTransferStorage(this) }
    internal val incomingSaver by lazy { IncomingFileSaver(transferStorage) }
    internal val pendingIncoming by lazy { PendingIncomingRepository(cacheDir) }
    internal val partialTransfers by lazy { PartialTransferStore(cacheDir) }
    internal val nearbyDiscovery by lazy { NearbyDiscoveryManager(this, Build.MODEL) }
    internal val nearbyOutgoingCache get() = File(cacheDir, "nearby_outgoing")
    internal val voiceRecordingCache get() = File(cacheDir, "voice_notes/recording")
    internal val privateLanMedia by lazy { PrivateMediaStore(cacheDir, "local") }
    internal val privateOnlineMedia by lazy { PrivateMediaStore(cacheDir, "online") }
    internal fun privateMedia(source: IncomingSource) = if (source == IncomingSource.LAN) privateLanMedia else privateOnlineMedia
    private val pendingOnlineIncoming by lazy { PendingIncomingRepository(cacheDir, IncomingSource.ONLINE.pendingCacheDirectoryName) }
    internal val onlineTransfers by lazy {
        WebRtcP2PManager(
            this, fileQueues.onlineQueue, settingsManager, { database.transferDao() }, pendingOnlineIncoming,
            transferStorage, incomingSaver, privateOnlineMedia, partialTransfers,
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
            privateLanMedia.purgeOrphans()
            privateOnlineMedia.purgeOrphans()
            partialTransfers.pruneOrphans()
            voiceRecordingCache.listFiles().orEmpty().forEach(::deletePrivateMedia)
            nearbyOutgoingCache.listFiles().orEmpty().filter { it.name.startsWith("nearby-") }.forEach(File::delete)
        }
    }
    private val _incomingNotice = MutableStateFlow<IncomingNotice?>(null)
    internal val incomingNotice = _incomingNotice.asStateFlow()
    private val _session = MutableStateFlow<ShareSession>(ShareSession.Idle)
    internal val session = _session.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        AppCompatDelegate.setDefaultNightMode(settingsManager.themeMode)
        ShareLyQuickTileService.requestRefresh(this) // Clear any cached active state after a process restart.
        refreshHomeWidget()
        incomingCacheReady.start()
        processScope.launch {
            incomingCacheReady.join()
            while (true) {
                delay(15 * 60_000L)
                partialTransfers.pruneExpired()
            }
        }
        processScope.launch { ShareShortcutsHelper.publish(this@ShareLyApp) }
    }

    internal fun needsLocalSharingSetup(): Boolean = !settingsManager.hasFinishedFirstRun ||
        (Build.VERSION.SDK_INT >= 33 && !settingsManager.notificationPromptShown &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)

    internal fun refreshHomeWidget() {
        processScope.launch { ShareLyWidgetProvider.updateAllWidgets(this@ShareLyApp) }
    }

    @MainThread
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

    @MainThread
    fun stopSharing() {
        val state = _session.value
        if (state == ShareSession.Starting || state is ShareSession.Active) {
            if (state is ShareSession.Active) {
                state.idleActivity.stopAccepting()
                state.browserPairing.close()
                state.nearbyPairing.close()
                state.nearbySender.cancel()
                state.privateMedia.revoke()
            }
            fileQueues.localQueue.unpublish()
            publishSession(ShareSession.Stopping)
        }
    }

    @MainThread
    internal fun publishSession(state: ShareSession) {
        val wasActive = _session.value is ShareSession.Active
        if (state is ShareSession.Active) nearbyDiscovery.start(state.lan) else nearbyDiscovery.stop()
        _session.value = state
        if (wasActive != (state is ShareSession.Active)) {
            ShareLyQuickTileService.requestRefresh(this)
            refreshHomeWidget()
        }
    }

    internal fun noteLocalActivity() {
        (session.value as? ShareSession.Active)?.idleActivity?.recordActivity()
    }

    internal fun notifyIncoming(receipt: IncomingReceipt) {
        if (receipt.needsReview) return // Manual arrivals are surfaced by the inbox itself.
        _incomingNotice.value = IncomingNotice(receipt, SystemClock.elapsedRealtime() + 5_500L)
    }

    internal fun dismissIncoming(notice: IncomingNotice) {
        _incomingNotice.compareAndSet(notice, null)
    }

    internal class IncomingNotice(val receipt: IncomingReceipt, val expiresAt: Long)
}
