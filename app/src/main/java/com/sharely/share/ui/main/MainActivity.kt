package com.sharely.share.ui.main

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentResolver
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.TransitionDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.format.Formatter
import android.transition.AutoTransition
import android.transition.TransitionManager
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.animation.AlphaAnimation
import android.view.animation.AnimationSet
import android.view.animation.AnimationUtils
import android.view.animation.TranslateAnimation
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.content.res.AppCompatResources
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.sharely.share.BuildConfig
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.NetworkKind
import com.sharely.share.data.ShareFailure
import com.sharely.share.data.ShareSession
import com.sharely.share.data.ShareSettings
import com.sharely.share.data.ShareLyFileProvider
import com.sharely.share.data.ThemeChoice
import com.sharely.share.data.canSaveUploads
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.FileQueueState
import com.sharely.share.data.repository.QueueTarget
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.repository.UriSource
import com.sharely.share.data.retainStagedReadAccess
import com.sharely.share.data.stagedFileInfo
import com.sharely.share.databinding.ActivityMainBinding
import com.sharely.share.databinding.ItemStagedFileBinding
import com.sharely.share.p2p.P2pRole
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.BINARY_MIME_TYPE
import com.sharely.share.server.NetworkUtils
import com.sharely.share.ui.legal.AboutActivity
import com.sharely.share.ui.legal.PrivacyPolicyActivity
import com.sharely.share.ui.scanner.ScannerActivity
import com.sharely.share.ui.view.DashboardTab
import com.sharely.share.ui.view.dp
import com.sharely.share.ui.view.motionEnabled
import com.sharely.share.ui.view.onBouncyClick
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {
    private val shareLy get() = application as ShareLyApp
    private val localQueue get() = shareLy.fileQueues.localQueue
    private val onlineQueue get() = shareLy.fileQueues.onlineQueue
    private val clipboard get() = shareLy.clipboard
    private val pendingIncoming get() = shareLy.pendingIncoming
    private val onlineTransfers get() = shareLy.onlineTransfers
    private val settingsManager get() = shareLy.settingsManager
    private val transferDao get() = shareLy.database.transferDao()

    private lateinit var binding: ActivityMainBinding
    private lateinit var historyAdapter: TransferHistoryAdapter
    private lateinit var telemetry: DashboardTelemetry
    private lateinit var incomingBanner: IncomingBanner
    private lateinit var onlinePanel: OnlinePanel
    private val activePage = MutableStateFlow(Page.HOME)
    private val backToHome = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = selectPage(Page.HOME)
    }
    private var historyFilter = HistoryFilter.ALL
    private var historyEntries: List<TransferEntity>? = null
    private var clearingHistory = false
    private var networkKind: NetworkKind? = null
    private var networkChecked = false
    private var copyFeedback: Job? = null

    // Results route back to the launching queue, even after activity recreation or a tab change.
    private val pickLocalMedia = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { stage(QueueTarget.LOCAL, it) }
    private val pickLocalDocuments = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { stage(QueueTarget.LOCAL, it) }
    private val pickOnlineMedia = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { stage(QueueTarget.ONLINE, it) }
    private val pickOnlineDocuments = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { stage(QueueTarget.ONLINE, it) }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val uploadPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (::binding.isInitialized) renderUploadPermission()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!settingsManager.onboardingCompleted) {
            startActivity(Intent(this, OnboardingActivity::class.java))
            finish()
            return
        }
        configureDashboardSystemBars()
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        applyInsets()
        onBackPressedDispatcher.addCallback(this, backToHome)
        telemetry = DashboardTelemetry(binding.shareTab, binding.sendTab)
        incomingBanner = IncomingBanner(binding.liveIncoming, shareLy::dismissIncoming, ::openIncomingReceipt)
        onlinePanel = OnlinePanel(
            binding.onlineTab, onlineQueue, onlineTransfers,
            restoredControls = savedInstanceState?.getBundle("online_options"),
            onAddFiles = { showPopup(DashboardPopup.Kind.ONLINE_FILES) },
            onAddApps = { openInstalledApps(QueueTarget.ONLINE) },
            onManageQueue = { manageQueue(QueueTarget.ONLINE) },
            onReview = { openIncomingQueue(IncomingSource.ONLINE) },
            requestNotifications = ::requestNotifications,
            hideKeyboard = ::hideKeyboard,
        )
        val savedMode = savedInstanceState?.getString("online_mode")
        onlinePanel.selectMode(P2pRole.entries.firstOrNull { it.name == savedMode } ?: onlineTransfers.state.value.role ?: P2pRole.SENDER)

        historyAdapter = TransferHistoryAdapter(::openHistoryItem)
        binding.historyTab.historyList.apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            itemAnimator = null
            adapter = historyAdapter
        }

        historyFilter = HistoryFilter.entries.getOrNull(savedInstanceState?.getInt("filter") ?: 0) ?: HistoryFilter.ALL
        updateHistoryFilterPills()

        binding.settingsTab.deviceName.text = Build.MODEL?.trim()?.takeIf(String::isNotEmpty) ?: getString(R.string.this_device)
        binding.settingsTab.versionBadge.text = getString(R.string.about_version, BuildConfig.VERSION_NAME)
        renderSettings(settingsManager.settings.value)
        renderSession(shareLy.session.value)
        renderQueue(localQueue.state.value)
        bindActions()
        val savedPage = savedInstanceState?.getString("page")
        val initialPage = if (intent.action == ACTION_SHOW_ONLINE) Page.ONLINE else Page.HOME
        selectPage(Page.entries.firstOrNull { it.name == savedPage } ?: initialPage, animate = false)
        observeDashboard()
        observeOnlineApprovals()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("page", activePage.value.name)
        outState.putInt("filter", historyFilter.ordinal)
        if (::onlinePanel.isInitialized) {
            outState.putString("online_mode", onlinePanel.mode.name)
            outState.putBundle("online_options", onlinePanel.saveControls())
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (::onlinePanel.isInitialized && intent.action == ACTION_SHOW_ONLINE) {
            onlineTransfers.state.value.role?.let(onlinePanel::selectMode)
            selectPage(Page.ONLINE)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) renderUploadPermission()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val ime = WindowInsetsCompat.Type.ime()
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or ime)
            view.updatePadding(safe.left, safe.top, safe.right, safe.bottom)
            binding.bottomNav.isVisible = !insets.isVisible(ime)
            insets
        }
        binding.root.requestApplyInsets()
    }

    private fun bindActions() = with(binding) {
        bottomNav.onTabSelected = { tab -> selectPage(Page.entries.first { it.dockTab == tab }) }
        networkBadge.onBouncyClick { showPopup(DashboardPopup.Kind.BROWSERS) }
        supportFragmentManager.setFragmentResultListener(DashboardPopup.CLEAR_HISTORY_RESULT, this@MainActivity) { _, _ ->
            clearTransferHistory()
        }
        supportFragmentManager.setFragmentResultListener(DashboardPopup.SHARE_QUEUE_RESULT, this@MainActivity) { _, result ->
            confirmShare(result.getStringArrayList(DashboardPopup.SHARE_QUEUE_IDS).orEmpty())
        }
        supportFragmentManager.setFragmentResultListener(DashboardPopup.ONLINE_FILES_RESULT, this@MainActivity) { _, result ->
            val choice = result.getString(DashboardPopup.ONLINE_FILES_PICKER)
            DashboardPopup.QueuePicker.entries.firstOrNull { it.name == choice }?.let { pickQueueFiles(QueueTarget.ONLINE, it) }
        }
        with(shareTab) {
            beaconButton.onBouncyClick {
                when (shareLy.session.value) {
                    ShareSession.Idle, is ShareSession.Failed -> startSharing()
                    ShareSession.Starting, is ShareSession.Active -> shareLy.stopSharing()
                    ShareSession.Stopping -> Unit
                }
            }
            copyLinkButton.onBouncyClick {
                val url = activeSession()?.url ?: return@onBouncyClick
                if (copy(url, R.string.copy_link, R.string.link_copied)) showCopyFeedback()
            }
            sendFilesButton.onBouncyClick { selectPage(Page.SEND) }
            qrButton.onBouncyClick { if (activeSession() != null) showPopup(DashboardPopup.Kind.PORTAL) }
            scanButton.onBouncyClick { startActivity(Intent(this@MainActivity, ScannerActivity::class.java)) }
            clipboardButton.onBouncyClick { selectPage(Page.CLIPBOARD) }
            browsersButton.onBouncyClick { showPopup(DashboardPopup.Kind.BROWSERS) }
            pendingIncomingButton.onBouncyClick { openIncomingQueue(IncomingSource.LAN) }
        }
        with(sendTab) {
            photoTile.onRowClick { pickQueueFiles(QueueTarget.LOCAL, DashboardPopup.QueuePicker.PHOTOS) }
            videoTile.onRowClick { pickQueueFiles(QueueTarget.LOCAL, DashboardPopup.QueuePicker.VIDEOS) }
            documentTile.onRowClick { pickQueueFiles(QueueTarget.LOCAL, DashboardPopup.QueuePicker.DOCUMENTS) }
            archiveTile.onRowClick { pickQueueFiles(QueueTarget.LOCAL, DashboardPopup.QueuePicker.ARCHIVES) }
            appTransferCard.onRowClick { openInstalledApps(QueueTarget.LOCAL) }
            shareQueueButton.onBouncyClick {
                val queue = localQueue.state.value
                if (canConfirmQueue(queue, shareLy.session.value)) showPopup(DashboardPopup.Kind.SHARE_QUEUE, queue.files)
            }
            manageButton.onBouncyClick { manageQueue(QueueTarget.LOCAL) }
        }
        clipboardTab.closeClipboardButton.onBouncyClick { selectPage(Page.HOME) }
        clipboardTab.sendButton.onBouncyClick(::sendClipboard)
        clipboardTab.copyIncomingButton.onBouncyClick {
            clipboard.messages.value.browserToPhoneText?.let { copy(it.text, R.string.incoming_text, R.string.text_copied) }
        }
        with(historyTab) {
            filterAll.onBouncyClick { selectHistoryFilter(HistoryFilter.ALL) }
            filterSent.onBouncyClick { selectHistoryFilter(HistoryFilter.SENT) }
            filterReceived.onBouncyClick { selectHistoryFilter(HistoryFilter.RECEIVED) }
            clearHistoryButton.onBouncyClick { showPopup(DashboardPopup.Kind.CLEAR_HISTORY) }
        }
        with(settingsTab) {
            settingsPinToggle.onCheckedChangeListener = settingsManager::setPinEnabled
            awakeToggle.onCheckedChangeListener = settingsManager::setKeepScreenAwake
            autoSaveToggle.onCheckedChangeListener = settingsManager::setAutoSaveIncoming
            uploadPermissionButton.onBouncyClick {
                if (!canSaveUploads()) uploadPermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
            newPinButton.onBouncyClick(settingsManager::regeneratePin)
            portRow.onRowClick { showPopup(DashboardPopup.Kind.PORT) }
            themeSystem.onBouncyClick { settingsManager.setTheme(ThemeChoice.SYSTEM) }
            themeLight.onBouncyClick { settingsManager.setTheme(ThemeChoice.LIGHT) }
            themeDark.onBouncyClick { settingsManager.setTheme(ThemeChoice.DARK) }
            settingsClearHistoryButton.onBouncyClick { showPopup(DashboardPopup.Kind.CLEAR_HISTORY) }
            aboutRow.onRowClick { startActivity(Intent(this@MainActivity, AboutActivity::class.java)) }
            privacyRow.onRowClick { startActivity(Intent(this@MainActivity, PrivacyPolicyActivity::class.java)) }
        }
    }

    private fun View.onRowClick(action: () -> Unit) {
        ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Button"
            }
        })
        onBouncyClick(action)
    }

    private fun showPopup(kind: DashboardPopup.Kind, files: List<StagedFile> = emptyList()) {
        val manager = supportFragmentManager
        if (!manager.isStateSaved && manager.findFragmentByTag(DashboardPopup.TAG) == null) {
            DashboardPopup.newInstance(kind, files).showNow(manager, DashboardPopup.TAG)
        }
    }

    private fun confirmShare(ids: List<String>) {
        val state = shareLy.session.value
        if (state == ShareSession.Stopping || !localQueue.publish(ids)) {
            message(if (state == ShareSession.Stopping) R.string.share_stopping_note else R.string.share_confirmation_changed)
            return
        }
        if (state == ShareSession.Idle || state is ShareSession.Failed) startSharing()
        renderQueuePublication(localQueue.state.value, shareLy.session.value)
    }

    private fun openIncomingReceipt(receipt: IncomingReceipt) {
        if (receipt.needsReview) {
            openIncomingQueue(receipt.source)
        } else if (receipt.fileCount == 1) {
            receipt.firstSavedFile?.let(::openHistoryItem)
        } else {
            selectHistoryFilter(HistoryFilter.RECEIVED)
            selectPage(Page.HISTORY)
        }
    }

    private fun openIncomingQueue(source: IncomingSource) {
        val manager = supportFragmentManager
        if (incomingFiles(source).value.isNotEmpty() && !manager.isStateSaved && manager.findFragmentByTag(IncomingQueueBottomSheet.TAG) == null) {
            IncomingQueueBottomSheet.newInstance(source).showNow(manager, IncomingQueueBottomSheet.TAG)
        }
    }

    private fun incomingFiles(source: IncomingSource) = when (source) {
        IncomingSource.LAN -> pendingIncoming.files
        IncomingSource.ONLINE -> onlineTransfers.pendingFiles
    }

    private fun openInstalledApps(target: QueueTarget) {
        val manager = supportFragmentManager
        if (!manager.isStateSaved && manager.findFragmentByTag(InstalledAppsBottomSheet.TAG) == null) {
            InstalledAppsBottomSheet.newInstance(target).showNow(manager, InstalledAppsBottomSheet.TAG)
        }
    }

    private fun manageQueue(target: QueueTarget) {
        val manager = supportFragmentManager
        if (!manager.isStateSaved && manager.findFragmentByTag(FileQueueBottomSheet.TAG) == null) {
            FileQueueBottomSheet.newInstance(target).showNow(manager, FileQueueBottomSheet.TAG)
        }
    }

    private fun pickQueueFiles(target: QueueTarget, choice: DashboardPopup.QueuePicker) = launchPicker {
        val pickMedia = if (target == QueueTarget.LOCAL) pickLocalMedia else pickOnlineMedia
        val pickDocuments = if (target == QueueTarget.LOCAL) pickLocalDocuments else pickOnlineDocuments
        when (choice) {
            DashboardPopup.QueuePicker.PHOTOS -> pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            DashboardPopup.QueuePicker.VIDEOS -> pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly))
            DashboardPopup.QueuePicker.DOCUMENTS -> pickDocuments.launch(arrayOf("*/*"))
            DashboardPopup.QueuePicker.ARCHIVES -> pickDocuments.launch(ARCHIVE_TYPES)
        }
    }

    private fun launchPicker(action: () -> Unit) {
        try {
            action()
        } catch (_: ActivityNotFoundException) {
            message(R.string.picker_unavailable)
        }
    }

    private fun startSharing() {
        if (shareLy.startSharing()) requestNotifications()
    }

    private fun observeDashboard() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { shareLy.session.collect(::renderSession) }
                launch {
                    NetworkUtils.observe(applicationContext).collect {
                        networkKind = it?.kind
                        networkChecked = true
                        renderNetwork()
                    }
                }
                launch { settingsManager.settings.collect(::renderSettings) }
                launch { localQueue.state.collect(::renderQueue) }
                launch { onlineQueue.files.collect(onlinePanel::renderQueue) }
                launch {
                    onlineTransfers.state.collect {
                        onlinePanel.render(it)
                        updateKeepAwake(shareLy.session.value, settingsManager.settings.value)
                    }
                }
                launch { onlineTransfers.pendingFiles.collect { onlinePanel.renderPending(it.size) } }
                launch {
                    pendingIncoming.files.collect { files ->
                        binding.shareTab.pendingIncomingButton.apply {
                            isVisible = files.isNotEmpty()
                            text = getString(R.string.incoming_pending_badge, files.size)
                        }
                    }
                }
                launch {
                    combine(shareLy.incomingNotice, pendingIncoming.files, onlineTransfers.pendingFiles) { notice, _, _ ->
                        // Check the current inbox; combine may see a receipt before its files emission.
                        val canShow = notice?.receipt?.let { !it.needsReview || incomingFiles(it.source).value.isNotEmpty() } == true
                        notice to canShow
                    }.distinctUntilChanged().collectLatest { (notice, canShow) ->
                        val remaining = (notice?.expiresAt ?: 0L) - SystemClock.elapsedRealtime()
                        if (notice == null || remaining <= 0L || !canShow) {
                            incomingBanner.render(null)
                            notice?.let(shareLy::dismissIncoming)
                        } else {
                            incomingBanner.render(notice)
                            delay(remaining)
                            shareLy.dismissIncoming(notice)
                        }
                    }
                }
                launch { clipboard.messages.collect { renderIncoming(it.browserToPhoneText?.text.orEmpty()) } }
                launch { observeTransferHistory() }
                launch {
                    combine(shareLy.session, activePage) { session, page ->
                        if (page == Page.HOME || page == Page.SEND) session as? ShareSession.Active else null
                    }.distinctUntilChanged().collectLatest(telemetry::watch)
                }
            }
        }
    }

    private fun observeOnlineApprovals() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                onlineTransfers.state.map { it.reviewableRequest }.distinctUntilChanged().collect {
                    // Replace the previous dialog synchronously; a second request can already be waiting.
                    yield()
                    val manager = supportFragmentManager
                    if (manager.isStateSaved) return@collect
                    val request = onlineTransfers.state.value.reviewableRequest
                    val shown = manager.findFragmentByTag(OnlineApprovalPopup.TAG) as? OnlineApprovalPopup
                    if (request?.requestId != shown?.requestId) {
                        shown?.dismissNow()
                        if (request != null) OnlineApprovalPopup.newInstance(request.requestId).showNow(manager, OnlineApprovalPopup.TAG)
                    }
                }
            }
        }
    }

    private fun selectPage(page: Page, animate: Boolean = true) {
        val currentPage = activePage.value
        if (animate && currentPage == page) return
        if (currentPage == Page.CLIPBOARD && page != currentPage) hideKeyboard(binding.clipboardTab.clipboardInput)
        if (currentPage == Page.ONLINE && page != currentPage) onlinePanel.blurInput()
        val forward = (page.ordinal > currentPage.ordinal) == (binding.root.layoutDirection != View.LAYOUT_DIRECTION_RTL)
        val offset = binding.root.dp(if (forward) 14f else -14f)
        val slide = animate && motionEnabled()
        binding.tabs.inAnimation = if (slide) transition(0f, 1f, offset, 0f, entering = true) else null
        binding.tabs.outAnimation = if (slide) transition(1f, 0f, 0f, -offset, entering = false) else null
        activePage.value = page
        binding.tabs.displayedChild = page.ordinal
        binding.bottomNav.select(page.dockTab, slide && currentPage.dockTab != page.dockTab)
        backToHome.isEnabled = page != Page.HOME
    }

    private fun transition(from: Float, to: Float, fromX: Float, toX: Float, entering: Boolean) = AnimationSet(true).apply {
        addAnimation(AlphaAnimation(from, to))
        addAnimation(TranslateAnimation(fromX, toX, 0f, 0f))
        duration = if (entering) 220L else 140L
        interpolator = AnimationUtils.loadInterpolator(this@MainActivity, if (entering) R.interpolator.surface_enter else R.interpolator.surface_exit)
    }

    private fun beginChange(view: android.view.ViewGroup) {
        if (motionEnabled() && view.isLaidOut && view.isShown) {
            TransitionManager.beginDelayedTransition(view, AutoTransition().apply { duration = 120L })
        }
    }

    private fun renderNetwork() = with(binding.networkBadge) {
        val kind = (shareLy.session.value as? ShareSession.Active)?.network ?: networkKind
        setText(when (kind) {
            NetworkKind.WIFI -> R.string.wifi_ready
            NetworkKind.HOTSPOT -> R.string.hotspot_ready
            null -> if (networkChecked) R.string.network_offline else R.string.network_checking
        })
        contentDescription = getString(R.string.network_badge_description, text)
        val color = getColor(if (kind != null) R.color.color_live else R.color.color_text_secondary)
        TextViewCompat.setCompoundDrawableTintList(this, ColorStateList.valueOf(color))
    }

    private fun renderSession(state: ShareSession) {
        val active = state as? ShareSession.Active
        val starting = state == ShareSession.Starting
        val stopping = state == ShareSession.Stopping
        with(binding.shareTab) {
            radar.pulsing = starting || active != null
            waveLoader.isVisible = starting || stopping
            beaconButton.isEnabled = !stopping
            val on = active != null || starting || stopping
            val orb = if (on) R.drawable.bg_beacon_stop else R.drawable.bg_beacon_start
            beaconButton.background = InsetDrawable(AppCompatResources.getDrawable(this@MainActivity, orb), beaconButton.dp(32f).roundToInt())
            beaconButton.setPadding(0, 0, 0, 0)
            val orbColor = getColor(if (on) R.color.color_on_primary else R.color.color_text_secondary)
            beaconButton.imageTintList = ColorStateList.valueOf(orbColor)
            val orbAction = getString(when (state) {
                is ShareSession.Active -> R.string.stop_share
                ShareSession.Starting -> R.string.cancel_share
                ShareSession.Stopping -> R.string.share_stopping_button
                else -> R.string.start_share
            })
            beaconButton.contentDescription = orbAction
            TooltipCompat.setTooltipText(beaconButton, orbAction)
            shareStatus.setText(when (state) {
                ShareSession.Idle -> R.string.portal_paused
                ShareSession.Starting -> R.string.portal_starting
                ShareSession.Stopping -> R.string.portal_stopping
                is ShareSession.Active -> R.string.portal_active
                is ShareSession.Failed -> R.string.portal_error
            })
            shareStatus.setTextColor(getColor(when (state) {
                is ShareSession.Active -> R.color.color_telemetry
                is ShareSession.Failed -> R.color.color_danger
                else -> R.color.color_text_secondary
            }))
            shareNote.setText(when (state) {
                ShareSession.Idle -> R.string.share_idle_note
                ShareSession.Starting -> R.string.share_starting_note
                ShareSession.Stopping -> R.string.share_stopping_note
                is ShareSession.Active -> R.string.portal_hint
                is ShareSession.Failed -> shareFailureText(state.reason)
            })
            urlSkeleton.isVisible = starting
            connectionUrl.visibility = if (starting) View.INVISIBLE else View.VISIBLE
            connectionUrl.text = active?.url ?: getString(R.string.portal_offline)
            connectionUrl.setTextColor(getColor(if (active != null) R.color.color_telemetry else R.color.color_text_secondary))
            copyLinkButton.isEnabled = active != null
            copyLinkButton.imageTintList = if (active == null) ColorStateList.valueOf(getColor(R.color.color_text_secondary)) else null
            qrButton.isEnabled = active != null
            if (active == null) resetCopyFeedback()
        }
        val address = active?.address ?: getString(R.string.portal_offline)
        val addressColor = getColor(if (active != null) R.color.color_telemetry else R.color.color_text_secondary)
        binding.sendTab.sendAddress.apply { text = address; setTextColor(addressColor) }
        binding.settingsTab.deviceAddress.apply { text = address; setTextColor(addressColor) }
        renderQueuePublication(localQueue.state.value, state)
        renderNetwork()
        updateKeepAwake(state, settingsManager.settings.value)
        renderIncoming(clipboard.messages.value.browserToPhoneText?.text.orEmpty())
    }

    private fun shareFailureText(reason: ShareFailure) = when (reason) {
        ShareFailure.NO_NETWORK -> R.string.share_no_lan
        ShareFailure.PORT_UNAVAILABLE -> R.string.share_port_error
        ShareFailure.START_FAILED -> R.string.share_start_error
        ShareFailure.NETWORK_CHANGED -> R.string.share_network_changed
        ShareFailure.TIMED_OUT -> R.string.share_timed_out
    }

    private fun showCopyFeedback() {
        copyFeedback?.cancel()
        binding.shareTab.copyLinkButton.apply {
            if (motionEnabled()) {
                val icons = arrayOf(
                    AppCompatResources.getDrawable(context, R.drawable.ic_copy),
                    AppCompatResources.getDrawable(context, R.drawable.ic_check),
                ).filterNotNull()
                if (icons.size < 2) {
                    setImageResource(R.drawable.ic_check)
                } else {
                    val transition = TransitionDrawable(icons.toTypedArray()).apply { isCrossFadeEnabled = true }
                    setImageDrawable(transition)
                    transition.startTransition(120)
                }
            } else {
                setImageResource(R.drawable.ic_check)
            }
            contentDescription = getString(R.string.link_copied)
        }
        copyFeedback = lifecycleScope.launch {
            delay(1_500L)
            setCopyIcon()
        }
    }

    private fun setCopyIcon() = with(binding.shareTab.copyLinkButton) {
        setImageResource(R.drawable.ic_copy)
        contentDescription = getString(R.string.copy_link)
    }

    private fun resetCopyFeedback() {
        copyFeedback?.cancel()
        copyFeedback = null
        setCopyIcon()
    }

    private fun activeSession() = shareLy.session.value as? ShareSession.Active

    private fun renderSettings(settings: ShareSettings) = with(binding.settingsTab) {
        settingsPinToggle.setChecked(settings.pinEnabled)
        settingsPinBadge.text = settings.activePin?.let { getString(R.string.pin_badge_format, it) } ?: getString(R.string.pin_off)
        settingsPinBadge.setTextColor(getColor(if (settings.pinEnabled) R.color.color_amber_text else R.color.color_text_secondary))
        settingsPinControls.isVisible = settings.pinEnabled
        awakeToggle.setChecked(settings.keepScreenAwake)
        autoSaveToggle.setChecked(settings.autoSaveIncoming)
        autoSaveHint.setText(if (settings.autoSaveIncoming) R.string.auto_save_on_hint else R.string.auto_save_off_hint)
        portValue.text = settings.serverPort.toString()
        portRow.contentDescription = getString(R.string.port_current_description, portValue.text)
        themeSystem.isSelected = settings.theme == ThemeChoice.SYSTEM
        themeLight.isSelected = settings.theme == ThemeChoice.LIGHT
        themeDark.isSelected = settings.theme == ThemeChoice.DARK
        updateKeepAwake(shareLy.session.value, settings)
    }

    private fun updateKeepAwake(session: ShareSession, settings: ShareSettings) {
        val flag = WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        val keepAwake = settings.keepScreenAwake && (session is ShareSession.Active || onlineTransfers.state.value.phase.isRunning)
        if (keepAwake != (window.attributes.flags and flag != 0)) {
            if (keepAwake) window.addFlags(flag) else window.clearFlags(flag)
        }
    }

    private fun stage(target: QueueTarget, uris: List<Uri>) {
        if (uris.isEmpty()) return
        lifecycleScope.launch {
            val context = applicationContext
            val selected = uris.distinct()
            val result = withContext(Dispatchers.IO) {
                selected.take(FileQueueRepository.MAX_FILES).mapNotNull(context::stagedFileInfo)
            }
            if (result.isEmpty()) {
                message(R.string.queue_read_error)
            } else {
                val queue = shareLy.fileQueues.forTarget(target)
                val allFit = queue.stage(result)
                val queued = queue.currentFiles.mapNotNullTo(HashSet()) { (it.source as? UriSource)?.uri }
                withContext(Dispatchers.IO) {
                    for (file in result) {
                        val uri = (file.source as? UriSource)?.uri ?: continue
                        if (uri in queued) context.retainStagedReadAccess(Uri.parse(uri))
                    }
                }
                if (!allFit || selected.size > FileQueueRepository.MAX_FILES) {
                    Toast.makeText(this@MainActivity, getString(R.string.queue_limit, FileQueueRepository.MAX_FILES), Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun renderQueue(state: FileQueueState) = with(binding.sendTab) {
        val files = state.files
        queueSummary.text = this@MainActivity.queueSummary(files)
        queueEmpty.isVisible = files.isEmpty()
        queuePreview.isVisible = files.isNotEmpty()
        manageButton.isVisible = files.isNotEmpty()
        queuePreview.removeAllViews()
        files.take(3).forEach { file ->
            ItemStagedFileBinding.inflate(layoutInflater, queuePreview, true).apply {
                render(file)
                removeButton.onBouncyClick { localQueue.remove(file.id) }
            }
        }
        renderQueuePublication(state, shareLy.session.value)
    }

    private fun canConfirmQueue(queue: FileQueueState, session: ShareSession) =
        queue.files.isNotEmpty() && !queue.isPublicationCurrent && session != ShareSession.Stopping

    private fun renderQueuePublication(queue: FileQueueState, session: ShareSession) {
        val live = if (session is ShareSession.Active) queue.publishedIds.size else 0
        val drafts = queue.files.size - live
        val fullyLive = session is ShareSession.Active && queue.isPublicationCurrent
        fun fileCount(count: Int) = resources.getQuantityString(R.plurals.queue_files, count, count)
        val liveLabel = getString(R.string.share_queue_live_hint, fileCount(live))
        with(binding.shareTab.liveFilesNote) {
            isVisible = live > 0
            text = liveLabel
        }
        with(binding.sendTab) {
            with(shareQueueButton) {
                isEnabled = canConfirmQueue(queue, session)
                if (isActivated != fullyLive) {
                    isActivated = fullyLive
                    setCompoundDrawablesRelativeWithIntrinsicBounds(if (fullyLive) R.drawable.ic_check else R.drawable.ic_send_files, 0, 0, 0)
                }
                val size = queue.files.takeIf { it.isNotEmpty() }?.let { queueSize(it) }
                text = when {
                    fullyLive -> getString(R.string.share_queue_sent)
                    queue.isPublicationCurrent && session == ShareSession.Starting -> getString(R.string.portal_starting)
                    queue.confirmedIds.isNotEmpty() -> size?.let { getString(R.string.share_queue_update_size, it) }
                        ?: getString(R.string.share_queue_update)
                    else -> size?.let { getString(R.string.share_queue_size, it) } ?: getString(R.string.share_queue)
                }
            }
            shareQueueNote.isVisible = queue.files.isNotEmpty()
            shareQueueNote.text = when {
                session is ShareSession.Failed -> getString(shareFailureText(session.reason))
                session == ShareSession.Starting && queue.isPublicationCurrent -> getString(R.string.share_starting_note)
                live == 0 -> getString(R.string.share_queue_draft_hint)
                drafts == 0 && !fullyLive -> getString(R.string.share_queue_removed_hint, fileCount(live))
                fullyLive -> getString(R.string.share_queue_portal_link_hint)
                else -> getString(R.string.share_queue_live_with_drafts, fileCount(live), fileCount(drafts))
            }
        }
    }

    private fun sendClipboard() {
        if (shareLy.session.value !is ShareSession.Active) {
            message(R.string.clipboard_not_sharing)
            return
        }
        val input = binding.clipboardTab.clipboardInput
        val text = input.text?.toString().orEmpty()
        if (!clipboard.sendToBrowser(text)) {
            message(R.string.clipboard_empty_input)
            return
        }
        input.text?.clear()
        hideKeyboard(input)
        message(R.string.clipboard_sent)
    }

    private fun renderUploadPermission() {
        binding.settingsTab.uploadPermissionPanel.isVisible = !canSaveUploads()
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            settingsManager.markNotificationPromptShown()
        ) {
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun renderIncoming(text: String) = with(binding.clipboardTab) {
        val waiting = text.isEmpty() && shareLy.session.value is ShareSession.Starting
        if (incomingSkeleton.isVisible != waiting || incomingText.isVisible != text.isNotEmpty()) beginChange(incomingBody)
        incomingSkeleton.isVisible = waiting
        incomingEmpty.isVisible = text.isEmpty() && !waiting
        incomingText.isVisible = text.isNotEmpty()
        if (incomingText.text != text) incomingText.text = text
        copyIncomingButton.isEnabled = text.isNotEmpty()
    }

    private fun selectHistoryFilter(next: HistoryFilter) {
        if (historyFilter == next) return
        historyFilter = next
        updateHistoryFilterPills()
        historyEntries?.let { renderHistory(it, scrollToTop = true) }
    }

    private fun updateHistoryFilterPills() = with(binding.historyTab) {
        filterAll.isSelected = historyFilter == HistoryFilter.ALL
        filterSent.isSelected = historyFilter == HistoryFilter.SENT
        filterReceived.isSelected = historyFilter == HistoryFilter.RECEIVED
    }

    private suspend fun observeTransferHistory() {
        activePage.collectLatest { page ->
            if (page != Page.HISTORY) return@collectLatest
            val history = binding.historyTab
            val firstLoad = historyEntries == null
            if (firstLoad) {
                history.historySkeleton.isVisible = true
                history.historyEmpty.isVisible = false
                history.historyList.isVisible = false
            }
            try {
                transferDao.observeAll().collect { entries ->
                    if (historyEntries == null && motionEnabled()) delay(180L)
                    historyEntries = entries
                    renderHistory(entries)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("ShareLyHistory", "Could not load transfer history", error)
                historyEntries = null
                with(history) {
                    historySkeleton.isVisible = false
                    historyList.isVisible = false
                    clearHistoryButton.isVisible = false
                    historySummary.setText(R.string.history_intro)
                    historyEmpty.isVisible = true
                    historyEmptyTitle.setText(R.string.history_unavailable)
                    historyEmptyHint.setText(R.string.history_try_again)
                }
            }
        }
    }

    private fun renderHistory(entries: List<TransferEntity>, scrollToTop: Boolean = false) = with(binding.historyTab) {
        val filtered = historyFilter.direction?.let { direction -> entries.filter { it.direction == direction } } ?: entries
        historyAdapter.submitList(HistoryRow.from(filtered)) { if (scrollToTop) historyList.scrollToPosition(0) }
        val total = entries.fold(0L) { sum, entry -> sum + entry.fileSize.coerceIn(0L, Long.MAX_VALUE - sum) }
        historySummary.text = if (entries.isEmpty()) getString(R.string.history_intro) else
            getString(R.string.history_summary, Formatter.formatShortFileSize(this@MainActivity, total))
        clearHistoryButton.isVisible = entries.isNotEmpty()
        historySkeleton.isVisible = false
        historyEmptyTitle.setText(historyFilter.emptyTitle)
        historyEmptyHint.setText(R.string.history_empty_hint)
        historyEmpty.isVisible = filtered.isEmpty()
        historyList.isVisible = filtered.isNotEmpty()
    }

    private fun clearTransferHistory() {
        if (clearingHistory) return
        clearingHistory = true
        binding.settingsTab.settingsClearHistoryButton.isEnabled = false
        binding.historyTab.clearHistoryButton.isEnabled = false
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) { transferDao.clearAll() }
                historyEntries = emptyList()
                renderHistory(emptyList())
                message(R.string.history_cleared)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Log.w("ShareLyHistory", "Could not clear transfer history", error)
                message(R.string.history_clear_failed)
            } finally {
                clearingHistory = false
                binding.settingsTab.settingsClearHistoryButton.isEnabled = true
                binding.historyTab.clearHistoryButton.isEnabled = true
            }
        }
    }

    private fun openHistoryItem(entry: TransferEntity) {
        lifecycleScope.launch {
            val viewIntent = withContext(Dispatchers.IO) { historyOpenIntent(entry) }
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return@launch
            if (viewIntent == null) return@launch message(R.string.history_file_missing)
            try {
                startActivity(viewIntent)
            } catch (_: ActivityNotFoundException) {
                val receivedSplit = entry.direction == TransferEntity.DIRECTION_RECEIVED && entry.fileName.endsWith(".apks", true)
                message(if (receivedSplit) R.string.history_open_split_hint else R.string.history_no_viewer)
            } catch (_: SecurityException) {
                message(R.string.history_file_missing)
            }
        }
    }

    @Suppress("DEPRECATION") // The int-flags PackageManager overload also works on Android 7–12.
    private fun historyOpenIntent(entry: TransferEntity): Intent? {
        val savedUri = Uri.parse(entry.uriString)
        return try {
            if (savedUri.scheme == "package" && entry.direction == TransferEntity.DIRECTION_SENT) {
                val installedPackage = savedUri.schemeSpecificPart ?: return null
                packageManager.getApplicationInfo(installedPackage, 0)
                return packageManager.getLaunchIntentForPackage(installedPackage)
                    ?: Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, savedUri)
            }
            if (savedUri.scheme != ContentResolver.SCHEME_CONTENT) return null
            val installApk = entry.direction == TransferEntity.DIRECTION_RECEIVED && entry.fileName.endsWith(".apk", true)
            val uri = if (installApk) ShareLyFileProvider.receivedApkUri(this, savedUri) ?: return null else savedUri
            contentResolver.openAssetFileDescriptor(uri, "r")?.use {
                val mime = if (installApk) APK_MIME_TYPE else
                    entry.mimeType.takeUnless { it == BINARY_MIME_TYPE } ?: contentResolver.getType(uri) ?: BINARY_MIME_TYPE
                Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (_: Exception) {
            // A document can be deleted, moved, or no longer shared with ShareLy.
            null
        }
    }

    private fun hideKeyboard(view: View) {
        view.clearFocus()
        WindowCompat.getInsetsController(window, binding.root).hide(WindowInsetsCompat.Type.ime())
    }

    private fun copy(text: String, @StringRes label: Int, @StringRes confirmation: Int): Boolean {
        val clipboardManager = getSystemService(ClipboardManager::class.java) ?: return false
        clipboardManager.setPrimaryClip(ClipData.newPlainText(getString(label), text))
        if (Build.VERSION.SDK_INT < 33) message(confirmation)
        return true
    }

    private fun message(@StringRes text: Int) {
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private enum class HistoryFilter(@get:StringRes val emptyTitle: Int, val direction: String? = null) {
        ALL(R.string.history_empty_all),
        SENT(R.string.history_empty_sent, TransferEntity.DIRECTION_SENT),
        RECEIVED(R.string.history_empty_received, TransferEntity.DIRECTION_RECEIVED),
    }

    private enum class Page(val dockTab: DashboardTab) {
        HOME(DashboardTab.HOME), SEND(DashboardTab.SEND), ONLINE(DashboardTab.ONLINE), HISTORY(DashboardTab.HISTORY),
        SETTINGS(DashboardTab.SETTINGS), CLIPBOARD(DashboardTab.HOME),
    }

    internal companion object {
        const val ACTION_SHOW_ONLINE = "com.sharely.share.action.SHOW_ONLINE"
        private val ARCHIVE_TYPES = arrayOf(
            "application/zip", "application/x-zip-compressed", "application/x-7z-compressed",
            "application/vnd.rar", "application/x-rar-compressed", "application/gzip", "application/x-gzip",
            "application/x-tar", "application/x-bzip2", "application/x-xz", "application/zstd",
        )
    }
}
