package com.sharely.share.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.text.format.Formatter
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.NetworkKind
import com.sharely.share.data.ShareFailure
import com.sharely.share.data.ShareSession
import com.sharely.share.data.repository.PendingIncomingRepository
import com.sharely.share.data.repository.PrivateMediaStore
import com.sharely.share.nearby.NearbyPairing
import com.sharely.share.nearby.NearbyTransferClient
import com.sharely.share.nearby.nearbyDeviceName
import com.sharely.share.p2p.P2pFailure
import com.sharely.share.server.BrowserPresence
import com.sharely.share.server.DashboardAssets
import com.sharely.share.server.KtorFileServer
import com.sharely.share.server.LocalIdleTracker
import com.sharely.share.server.NetworkUtils
import com.sharely.share.server.PairingGate
import com.sharely.share.server.PinPolicy
import com.sharely.share.server.TransferDirection
import com.sharely.share.server.TransferProgress
import com.sharely.share.ui.main.MainActivity
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ShareForegroundService : Service() {
    private val app get() = application as ShareLyApp
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var sharing: Job? = null
    private var stopWatcher: Job? = null
    private var notificationWatcher: Job? = null
    private var onlineWatcher: Job? = null
    private var onlineRunId: Long? = null
    private val isLocalSessionActive: Boolean get() = sharing != null
    private val isOnlineSessionActive: Boolean get() = onlineRunId != null
    private var lanProgress: LanProgress? = null
    private var shownNotice: TransferNotice? = null
    private val transfers = TransferProgress()
    private var foreground = false
    private var destroyed = false
    private var timedOut = false
    private var lastStartId = 0
    private var lanWakeLock: PowerManager.WakeLock? = null
    private var onlineWakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        when (intent?.action) {
            ACTION_START -> if (!isLocalSessionActive) beginSharing()
            ACTION_STOP -> {
                app.stopSharing()
                stopIfIdle()
            }
            ACTION_START_ONLINE -> beginOnline(intent.getLongExtra(EXTRA_RUN_ID, 0))
            ACTION_STOP_ONLINE -> {
                val id = intent.getLongExtra(EXTRA_RUN_ID, 0)
                if (onlineRunId == id) app.onlineTransfers.cancel(id)
                stopIfIdle()
            }
            else -> stopIfIdle()
        }
        return START_NOT_STICKY
    }

    private fun enterForeground(notice: TransferNotice): Boolean {
        if (timedOut) return false
        if (foreground) return true
        return try {
            if (Build.VERSION.SDK_INT >= 26) {
                checkNotNull(getSystemService(NotificationManager::class.java)).createNotificationChannel(
                    NotificationChannel(CHANNEL, getString(R.string.share_notification_channel), NotificationManager.IMPORTANCE_LOW),
                )
            }
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(notice), type)
            foreground = true
            shownNotice = notice
            true
        } catch (error: RuntimeException) {
            Log.w(TAG, "Could not enter the foreground", error)
            false
        }
    }

    private fun beginSharing() {
        if (!enterForeground(activeNotice(local = true, online = onlineRunId))) {
            finishLan(if (timedOut) ShareFailure.TIMED_OUT else ShareFailure.START_FAILED)
            return
        }
        when (app.session.value) {
            ShareSession.Stopping -> return finishLan(null)
            ShareSession.Starting -> Unit
            else -> return refreshNotification()
        }
        val job = scope.launch(start = CoroutineStart.LAZY) { serve() }
        sharing = job
        refreshNotification()
        job.start()
        if (sharing !== job) return
        stopWatcher = scope.launch {
            app.session.first { it == ShareSession.Stopping }
            releaseLanLocks()
            job.cancel()
        }
    }

    private fun beginOnline(id: Long) {
        val manager = app.onlineTransfers
        if (!enterForeground(activeNotice(local = isLocalSessionActive, online = id))) {
            manager.foregroundUnavailable(id)
            stopIfIdle()
            return
        }
        if (onlineRunId == id) return
        val state = manager.state.value
        if (state.runId != id || !state.phase.isRunning) return refreshNotification()

        onlineWatcher?.cancel()
        onlineRunId = id
        if (onlineWakeLock == null) onlineWakeLock = acquireWakeLock("online")
        refreshNotification()
        val watcher = scope.launch(start = CoroutineStart.LAZY) {
            app.incomingCacheReady.join()
            if (manager.foregroundReady(id)) manager.state.first { it.runId != id || !it.phase.isRunning }
            finishOnline(id)
        }
        onlineWatcher = watcher
        watcher.start()
    }

    private suspend fun serve() {
        val idleActivity = LocalIdleTracker(SystemClock::elapsedRealtime)
        var idleWatchdog: Job? = null
        var server: KtorFileServer? = null
        var incoming: PendingIncomingRepository.Session? = null
        var privateMedia: PrivateMediaStore.Session? = null
        var nearby: NearbyPairing? = null
        var nearbySender: NearbyTransferClient? = null
        var failure: ShareFailure? = null
        try {
            val preferred = app.settingsManager.serverPort
            val networks = withContext(Dispatchers.IO) { NetworkUtils.candidates(this@ShareForegroundService) }
            if (networks.isEmpty()) {
                failure = ShareFailure.NO_NETWORK
                return
            }
            val dashboard = withContext(Dispatchers.IO) {
                DashboardAssets.load { name -> assets.open("web/$name").use { it.readBytes() } }
            }
            delay(250L) // Give the startup indicator a short, stable frame on fast devices.
            val browsers = BrowserPresence(revisionSource = { app.settingsManager.settings.value.pinRevision })
            val storage = app.transferStorage
            val historyDao = app.database.transferDao()
            app.incomingCacheReady.join()
            val inbox = app.pendingIncoming.beginSession()
            incoming = inbox
            val media = withContext(Dispatchers.IO) { app.privateLanMedia.beginSession().also { privateMedia = it } }
            val ports = KtorFileServer.candidatePorts(preferred)
            // Status is public on the LAN; use the model rather than a personal device label.
            val deviceName = Build.MODEL?.trim()?.takeUnless { it.isEmpty() || it.equals(Build.UNKNOWN, ignoreCase = true) }
            for (network in networks) {
                val approvals = NearbyPairing()
                val binding = KtorFileServer.startFirstAvailable(ports) { port ->
                    KtorFileServer(
                        network.host,
                        port,
                        dashboard,
                        app.fileQueues.localQueue,
                        app.clipboard,
                        PairingGate(policySource = {
                            app.settingsManager.settings.value.let { PinPolicy(it.activePin, it.pinRevision) }
                        }),
                        storage,
                        transfers,
                        historyDao,
                        browsers,
                        deviceName = deviceName,
                        incoming = inbox,
                        autoSaveIncoming = { app.settingsManager.settings.value.autoSaveIncoming },
                        onIncoming = app::notifyIncoming,
                        nearby = approvals,
                        nearbyAllowsRemote = { ip -> NetworkUtils.privateIpv4(ip)?.let(network::canReachPeer) == true },
                        incomingSaver = app.incomingSaver,
                        incomingSaveOptions = { app.settingsManager.settings.value.incomingSaveOptions },
                        privateMedia = media,
                        partialTransfers = app.partialTransfers,
                        idleActivity = idleActivity,
                    )
                } ?: continue
                server = binding.server
                nearby = approvals
                if (app.session.value == ShareSession.Stopping) return
                acquireLanLocks(network.kind)
                val sender = NearbyTransferClient(CoroutineScope(currentCoroutineContext()), network, binding.port, nearbyDeviceName(deviceName),
                    storage, transfers, historyDao, app.nearbyOutgoingCache, idleActivity)
                nearbySender = sender
                idleActivity.recordActivity()
                app.publishSession(ShareSession.Active(network, binding.port, transfers, browsers, binding.server.pairing, approvals, sender, media, idleActivity))
                notificationWatcher = scope.launch { showTransferProgress() }
                idleWatchdog = scope.launch { watchLocalIdle(idleActivity) }
                var missedChecks = 0
                while (true) {
                    delay(NetworkUtils.CHECK_INTERVAL_MS)
                    val liveBindings = withContext(Dispatchers.IO) { NetworkUtils.candidates(this@ShareForegroundService) }
                    // Give a brief loss of the same binding a chance to recover. End the old
                    // session as soon as Android reports a replacement network or address.
                    if (network in liveBindings) missedChecks = 0
                    else if (liveBindings.isNotEmpty() || ++missedChecks >= 4) {
                        failure = ShareFailure.NETWORK_CHANGED
                        return
                    }
                }
            }
            failure = ShareFailure.PORT_UNAVAILABLE
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Log.w(TAG, "Could not run the LAN session", error)
            failure = ShareFailure.START_FAILED
        } catch (error: LinkageError) {
            Log.e(TAG, "LAN engine unavailable on this device", error)
            failure = ShareFailure.START_FAILED
        } finally {
            idleWatchdog?.cancel()
            // Stop accepting new work before suspending for teardown, including after a network change.
            app.stopSharing()
            nearby?.close()
            nearbySender?.cancel()
            try {
                server?.stop()
            } catch (error: Exception) {
                Log.w(TAG, "LAN shutdown did not complete cleanly", error)
            } catch (error: LinkageError) {
                Log.w(TAG, "LAN engine could not shut down cleanly", error)
            } finally {
                try {
                    withContext(NonCancellable) {
                        try {
                            withContext(Dispatchers.IO) {
                                try { privateMedia?.close() } finally { incoming?.close() }
                            }
                        } finally {
                            nearbySender?.awaitStopped()
                        }
                    }
                } finally {
                    finishLan(if (timedOut) ShareFailure.TIMED_OUT else failure)
                }
            }
        }
    }

    private suspend fun watchLocalIdle(activity: LocalIdleTracker) {
        val timeout = app.settingsManager.idleAutoOffMinutes
        timeout.collectLatest { minutes ->
            if (minutes == 0) return@collectLatest
            while (isLocalSessionActive) {
                delay(IDLE_CHECK_INTERVAL_MS)
                val session = app.session.value as? ShareSession.Active
                if (session?.idleActivity !== activity) break
                val currentMinutes = timeout.value
                if (activity.stopIfIdle(currentMinutes)) {
                    app.stopSharing() // The Local teardown leaves the Online run and its notification alone.
                    notifyIdleStop(currentMinutes)
                    break
                }
            }
        }
    }

    private fun notifyIdleStop(minutes: Int) {
        val text = getString(R.string.idle_auto_off_notification, minutes)
        val notice = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_sharely_tile)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setSilent(true)
            .setTimeoutAfter(IDLE_NOTICE_DURATION_MS)
            .build()
        try {
            getSystemService(NotificationManager::class.java)?.notify(IDLE_NOTIFICATION_ID, notice)
        } catch (error: SecurityException) {
            Log.w(TAG, "Idle notification unavailable", error)
        }
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        timedOut = true
        app.stopSharing()
        onlineRunId?.let { app.onlineTransfers.cancel(it, P2pFailure.BACKGROUND_TIME_LIMIT) }
        releaseLanLocks()
        releaseOnlineLock()
        stopSelf() // Respect the platform deadline independently of socket cleanup.
    }

    override fun onDestroy() {
        destroyed = true
        if (isLocalSessionActive) app.stopSharing()
        onlineRunId?.let { app.onlineTransfers.cancel(it) }
        releaseLanLocks()
        releaseOnlineLock()
        scope.cancel()
        super.onDestroy()
    }

    private fun finishLan(failure: ShareFailure?) {
        sharing = null
        stopWatcher?.cancel()
        stopWatcher = null
        notificationWatcher?.cancel()
        notificationWatcher = null
        lanProgress = null
        releaseLanLocks()
        app.clipboard.clear()
        app.fileQueues.localQueue.unpublish()
        app.publishSession(if (failure == null) ShareSession.Idle else ShareSession.Failed(failure))
        refreshNotification()
    }

    private fun finishOnline(id: Long) {
        if (onlineRunId != id) return
        onlineRunId = null
        onlineWatcher = null
        releaseOnlineLock()
        refreshNotification()
    }

    private fun stopIfIdle() {
        if (destroyed || timedOut || isLocalSessionActive || isOnlineSessionActive) return
        // A start queued by the other mode may still be on its way to onStartCommand.
        if (stopSelfResult(lastStartId) && foreground) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            foreground = false
        }
    }

    private fun acquireWakeLock(mode: String): PowerManager.WakeLock? = try {
        getSystemService(PowerManager::class.java)
            ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "$TAG:$mode")?.apply {
                setReferenceCounted(false)
                acquire(TimeUnit.HOURS.toMillis(6))
            }
    } catch (error: RuntimeException) {
        Log.w(TAG, "Wake lock unavailable", error)
        null
    }

    @Suppress("DEPRECATION")
    private fun acquireLanLocks(kind: NetworkKind) {
        lanWakeLock = acquireWakeLock("lan")
        if (kind == NetworkKind.WIFI) {
            try {
                wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                    ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "$TAG:wifi")?.apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            } catch (error: RuntimeException) {
                Log.w(TAG, "Wi-Fi lock unavailable", error)
            }
        }
    }

    private fun releaseLanLocks() {
        lanWakeLock?.let { if (it.isHeld) it.release() }
        lanWakeLock = null
        wifiLock?.let { if (it.isHeld) it.release() }
        wifiLock = null
    }

    private fun releaseOnlineLock() {
        onlineWakeLock?.let { if (it.isHeld) it.release() }
        onlineWakeLock = null
    }

    private suspend fun showTransferProgress() {
        transfers.active.collectLatest { active ->
            do {
                val notice = when (active.size) {
                    0 -> null
                    1 -> {
                        val transfer = active.single()
                        val bytes = transfer.bytesTransferred
                        val total = transfer.totalBytes
                        val status = if (transfer.direction == TransferDirection.UPLOAD) R.string.transfer_receiving else R.string.transfer_sending
                        LanProgress(
                            text = getString(status, Formatter.formatShortFileSize(this, bytes)),
                            percent = total?.takeIf { it > 0 }?.let { (bytes * 100.0 / it).toInt().coerceIn(0, 100) },
                        )
                    }
                    else -> LanProgress(getString(R.string.transfer_multiple, active.size))
                }
                if (notice != lanProgress) {
                    lanProgress = notice
                    refreshNotification()
                }
                if (active.isEmpty()) break
                delay(400L)
            } while (true)
        }
    }

    private fun activeNotice(local: Boolean, online: Long?) = TransferNotice(
        text = getString(when {
            local && online != null -> R.string.share_notification_both_active
            local -> R.string.share_notification_local_active
            else -> R.string.online_notification_active
        }),
        progress = lanProgress.takeIf { local },
        onlineRunId = online,
        lanAlsoActive = local && online != null,
    )

    private fun refreshNotification() {
        if (destroyed || timedOut) return
        if (!isLocalSessionActive && !isOnlineSessionActive) return stopIfIdle()
        val notice = activeNotice(isLocalSessionActive, onlineRunId)
        if (!foreground || shownNotice == notice) return
        try {
            getSystemService(NotificationManager::class.java)?.notify(NOTIFICATION_ID, notification(notice))
            shownNotice = notice
        } catch (error: SecurityException) {
            Log.w(TAG, "Transfer notification updates unavailable", error)
        }
    }

    private data class LanProgress(val text: String, val percent: Int? = null)

    private data class TransferNotice(
        val text: String,
        val progress: LanProgress?,
        val onlineRunId: Long?,
        val lanAlsoActive: Boolean,
    )

    private fun notification(notice: TransferNotice): Notification {
        val id = notice.onlineRunId
        val open = Intent(this, MainActivity::class.java)
            .setAction(if (id != null) MainActivity.ACTION_SHOW_ONLINE else null)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val stop = if (id == null) stopIntent(this) else Intent(this, ShareForegroundService::class.java)
            .setAction(ACTION_STOP_ONLINE).putExtra(EXTRA_RUN_ID, id)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(if (id == null) R.drawable.ic_share else R.drawable.ic_online_p2p)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(notice.text)
            .setContentIntent(PendingIntent.getActivity(this, if (id == null) 0 else 2, open, flags))
            .addAction(
                R.drawable.ic_share,
                getString(if (id == null) R.string.stop_share else R.string.online_notification_stop),
                PendingIntent.getService(this, id?.toInt() ?: 1, stop, flags),
            )
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .apply {
                notice.progress?.let {
                    setSubText(it.text)
                    setProgress(100, it.percent ?: 0, it.percent == null)
                }
                if (id != null) setStyle(NotificationCompat.BigTextStyle().bigText(notice.text))
                if (notice.lanAlsoActive) addAction(
                    R.drawable.ic_share, getString(R.string.online_notification_stop_lan),
                    PendingIntent.getService(this@ShareForegroundService, 1, stopIntent(this@ShareForegroundService), flags),
                )
            }
            .build()
    }

    internal companion object {
        private const val TAG = "ShareLyService"
        private const val CHANNEL = "local_sharing"
        private const val NOTIFICATION_ID = 8080
        private const val IDLE_NOTIFICATION_ID = 8081
        private const val IDLE_CHECK_INTERVAL_MS = 15_000L
        private const val IDLE_NOTICE_DURATION_MS = 15_000L
        private const val ACTION_START = "com.sharely.share.action.START_SHARING"
        private const val ACTION_STOP = "com.sharely.share.action.STOP_SHARING"
        private const val ACTION_START_ONLINE = "com.sharely.share.action.START_ONLINE"
        private const val ACTION_STOP_ONLINE = "com.sharely.share.action.STOP_ONLINE"
        private const val EXTRA_RUN_ID = "online_run_id"

        fun startIntent(context: Context) = Intent(context, ShareForegroundService::class.java).setAction(ACTION_START)
        fun startOnlineIntent(context: Context, id: Long) = Intent(context, ShareForegroundService::class.java)
            .setAction(ACTION_START_ONLINE).putExtra(EXTRA_RUN_ID, id)
        private fun stopIntent(context: Context) = Intent(context, ShareForegroundService::class.java).setAction(ACTION_STOP)
    }
}
