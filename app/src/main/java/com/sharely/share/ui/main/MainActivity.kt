package com.sharely.share.ui.main

import android.Manifest
import android.app.Activity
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
import androidx.core.text.BidiFormatter
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.core.widget.TextViewCompat
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.sharely.share.BuildConfig
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.data.FolderReadException
import com.sharely.share.data.FolderReadFailure
import com.sharely.share.data.IncomingReceipt
import com.sharely.share.data.IncomingSource
import com.sharely.share.data.NetworkKind
import com.sharely.share.data.SettingsManager
import com.sharely.share.data.ShareFailure
import com.sharely.share.data.ShareSession
import com.sharely.share.data.ShareSettings
import com.sharely.share.data.ShareLyFileProvider
import com.sharely.share.data.ThemeChoice
import com.sharely.share.data.canSaveUploads
import com.sharely.share.data.canShareViewOnce
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.data.readFolderDocuments
import com.sharely.share.data.repository.FileQueueRepository
import com.sharely.share.data.repository.FileQueueState
import com.sharely.share.data.repository.PendingIncomingFile
import com.sharely.share.data.repository.QueueTarget
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.data.repository.UriSource
import com.sharely.share.data.retainStagedReadAccess
import com.sharely.share.data.stagedFileInfo
import com.sharely.share.databinding.ActivityMainBinding
import com.sharely.share.databinding.ItemStagedFileBinding
import com.sharely.share.databinding.ItemVoiceDestinationBinding
import com.sharely.share.nearby.NearbyPeer
import com.sharely.share.nearby.NearbySendState
import com.sharely.share.p2p.P2pRole
import com.sharely.share.server.APK_MIME_TYPE
import com.sharely.share.server.BINARY_MIME_TYPE
import com.sharely.share.server.NetworkUtils
import com.sharely.share.service.ShareLyQuickTileService
import com.sharely.share.ui.legal.AboutActivity
import com.sharely.share.ui.legal.PrivacyPolicyActivity
import com.sharely.share.ui.main.ShareShortcutsHelper.LauncherDestination
import com.sharely.share.ui.scanner.ScannerActivity
import com.sharely.share.ui.view.DashboardTab
import com.sharely.share.ui.view.dp
import com.sharely.share.ui.view.motionEnabled
import com.sharely.share.ui.view.onBouncyClick
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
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
    private val hasFinishedFirstRun get() = settingsManager.hasFinishedFirstRun
    private val transferDao get() = shareLy.database.transferDao()
    internal val incomingShares by lazy { ViewModelProvider(this)[IncomingShareHandler::class.java] }

    private lateinit var binding: ActivityMainBinding
    private lateinit var historyAdapter: TransferHistoryAdapter
    private lateinit var telemetry: DashboardTelemetry
    private lateinit var incomingBanner: IncomingBanner
    private lateinit var onlinePanel: OnlinePanel
    private lateinit var nearbyPanel: NearbyPanel
    private lateinit var localVoice: VoiceNoteComposer
    private lateinit var onlineVoice: VoiceNoteComposer
    private lateinit var localPrivateMessages: PrivateMediaPanel
    private lateinit var clipboardPrivateMessages: PrivateMediaPanel
    private lateinit var onlinePrivateMessages: PrivateMediaPanel
    private var voiceDevice: VoiceDevice? = null
    private var pickingVoiceDevice = false
    private val nearbyDiscovery get() = shareLy.nearbyDiscovery
    private var displayedNearbyTarget: NearbyPeer? = null
    private val bidi = BidiFormatter.getInstance()
    private val activePage = MutableStateFlow(Page.HOME)
    private val backToHome = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            if (!cancelVoiceRecording(announce = true)) selectPage(Page.HOME)
        }
    }
    private var historyFilter = HistoryFilter.ALL
    private var historyEntries: List<TransferEntity>? = null
    private var clearingHistory = false
    private var networkKind: NetworkKind? = null
    private var networkChecked = false
    private var copyFeedback: Job? = null
    private val homeReveal = SetupHomeReveal()
    private var revealFromCenter = false
    private var pendingLaunchAction: String? = null
    private var externalClipboardDraft = false
    private var startingForClipboard = false
    private val promptedDuplicates = mutableSetOf<String>()

    // Results route back to the launching queue, even after activity recreation or a tab change.
    private val pickLocalMedia = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { stage(QueueTarget.LOCAL, it) }
    private val pickLocalDocuments = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { stage(QueueTarget.LOCAL, it) }
    private val pickOnlineMedia = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(30)) { stage(QueueTarget.ONLINE, it) }
    private val pickOnlineDocuments = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { stage(QueueTarget.ONLINE, it) }
    private val pickLocalFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { stageFolder(QueueTarget.LOCAL, it) }
    private val pickOnlineFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { stageFolder(QueueTarget.ONLINE, it) }
    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
    private val microphonePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        message(if (granted) R.string.voice_permission_ready else R.string.voice_permission_needed)
    }
    private val uploadPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (::binding.isInitialized) renderUploadPermission()
    }
    private val firstRun = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        // A new share or shortcut can bring this singleTask activity forward and clear setup.
        // Only an explicit Back from the first-run screens should close the dashboard task.
        if (result.resultCode == RESULT_EXIT_FIRST_RUN && !hasFinishedFirstRun) finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val launch = SetupHomeRoute.from(intent, hasFinishedFirstRun, restored = savedInstanceState != null)
        val originalLaunch = launch == SetupHomeRoute.ORIGINAL_LAUNCH
        pendingLaunchAction = if (savedInstanceState == null) intent.action.takeIf { originalLaunch }
        else savedInstanceState.getString(STATE_PENDING_LAUNCH)
        if (originalLaunch && (savedInstanceState == null ||
                (savedInstanceState.getBoolean("incoming_share_pending") && !incomingShares.hasUnfinishedShare))
        ) {
            incomingShares.offer(intent)
        }
        if (hasFinishedFirstRun) {
            revealFromCenter = launch == SetupHomeRoute.REVEAL_HOME
            showDashboard(savedInstanceState)
        }
    }

    private fun showDashboard(savedInstanceState: Bundle?) {
        configureDashboardSystemBars()
        binding = ActivityMainBinding.inflate(layoutInflater)
        prepareHomeReveal()
        setContentView(binding.root)
        applyInsets()
        onBackPressedDispatcher.addCallback(this, backToHome)
        nearbyPanel = NearbyPanel(binding.shareTab, binding.sendTab.nearbyTransfer,
            { sendToNearby(it) }, ::openNearbyPeers) { activeSession()?.nearbySender?.cancel() }
        telemetry = DashboardTelemetry(binding.shareTab, binding.sendTab, nearbyPanel::renderProgress)
        incomingBanner = IncomingBanner(binding.liveIncoming, shareLy::dismissIncoming, ::openSavedIncoming)
        onlinePanel = OnlinePanel(
            binding.onlineTab, onlineQueue, onlineTransfers,
            restoredControls = savedInstanceState?.getBundle("online_options"),
            onAddFiles = { showPopup(DashboardPopup.Kind.ONLINE_FILES) },
            onAddApps = { openInstalledApps(QueueTarget.ONLINE) },
            onManageQueue = { manageQueue(QueueTarget.ONLINE) },
            onReview = { openIncomingQueue(IncomingSource.ONLINE) },
            onModeChanged = { if (::onlineVoice.isInitialized) onlineVoice.cancel() },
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
        renderIdleAutoOff(settingsManager.idleAutoOffMinutes.value)
        externalClipboardDraft = savedInstanceState?.getBoolean("external_clipboard") == true
        promptedDuplicates.addAll(savedInstanceState?.getStringArrayList("prompted_duplicates").orEmpty())
        voiceDevice = savedInstanceState?.getString("voice_peer_id")?.let { id ->
            savedInstanceState.getString("voice_peer_name")?.let { name -> VoiceDevice(id, name) }
        }
        bindPrivateMedia()
        renderSession(shareLy.session.value)
        renderQueue(localQueue.state.value)
        bindActions()
        val savedPage = savedInstanceState?.getString("page")
        selectPage(Page.entries.firstOrNull { it.name == savedPage } ?: Page.HOME, animate = false)
        observeDashboard()
        observeOnlineApprovals()
        observeExternalShares()
        observeNearby()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("page", activePage.value.name)
        outState.putString(STATE_PENDING_LAUNCH, pendingLaunchAction)
        outState.putInt("filter", historyFilter.ordinal)
        outState.putBoolean("external_clipboard", externalClipboardDraft)
        outState.putBoolean("incoming_share_pending", incomingShares.hasUnfinishedShare)
        voiceDevice?.let { device ->
            outState.putString("voice_peer_id", device.id)
            outState.putString("voice_peer_name", device.name)
        }
        outState.putStringArrayList("prompted_duplicates", ArrayList(promptedDuplicates))
        if (::onlinePanel.isInitialized) {
            outState.putString("online_mode", onlinePanel.mode.name)
            outState.putBundle("online_options", onlinePanel.saveControls())
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        when (SetupHomeRoute.from(intent, hasFinishedFirstRun)) {
            SetupHomeRoute.REVEAL_HOME -> {
                // This is navigation only. Don't replace the launch action or the grant-bearing intent.
                revealFromCenter = true
                prepareHomeReveal()
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) homeReveal.startAfterLayout()
                return
            }
            SetupHomeRoute.SETUP_RETURN -> return
            SetupHomeRoute.ORIGINAL_LAUNCH -> Unit
        }
        setIntent(intent)
        pendingLaunchAction = intent.action
        incomingShares.offer(intent)
        if (lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) dispatchPendingLaunch()
    }

    override fun onPostResume() {
        super.onPostResume()
        if (isFinishing) return
        if (!::binding.isInitialized) {
            if (!hasFinishedFirstRun) {
                val screen = if (settingsManager.onboardingCompleted) SetupActivity::class.java else OnboardingActivity::class.java
                firstRun.launch(Intent(this, screen))
                return
            }
            showDashboard(null)
        }
        homeReveal.startAfterLayout()
        dispatchPendingLaunch()
    }

    private fun prepareHomeReveal() {
        if (!revealFromCenter || !::binding.isInitialized) return
        revealFromCenter = false
        homeReveal.prepare(binding.root)
    }

    private fun dispatchPendingLaunch() {
        if (!::binding.isInitialized) return // Keep the request through first-run setup.
        val action = pendingLaunchAction ?: return
        pendingLaunchAction = null // Restoring Main behind the scanner must not launch it again.
        when (action) {
            ACTION_SHOW_LOCAL -> selectPage(Page.HOME, animate = false)
            ACTION_SHOW_ONLINE -> {
                onlineTransfers.state.value.role?.let(onlinePanel::selectMode)
                selectPage(Page.ONLINE, animate = false)
            }
            ShareLyQuickTileService.ACTION_FINISH_SETUP -> if (ShareLyQuickTileService.consumeSetup(intent)) {
                selectPage(Page.HOME, animate = false)
                startSharing()
            }
            else -> when (ShareShortcutsHelper.launcherDestination(action)) {
                LauncherDestination.SEND_LOCAL -> openSendDraft(QueueTarget.LOCAL, animate = false)
                LauncherDestination.SEND_ONLINE -> openSendDraft(QueueTarget.ONLINE, animate = false)
                LauncherDestination.SCAN_QR -> openScanner()
                null -> Unit
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (::binding.isInitialized) renderUploadPermission()
    }

    override fun onPause() {
        homeReveal.cancel()
        cancelVoiceRecording()
        if (::localPrivateMessages.isInitialized) {
            localPrivateMessages.stopPlayback()
            clipboardPrivateMessages.stopPlayback()
            onlinePrivateMessages.stopPlayback()
        }
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && ::binding.isInitialized) binding.root.post(::maybePromptDuplicates)
        else if (!hasFocus) cancelVoiceRecording()
    }

    private fun applyInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val ime = WindowInsetsCompat.Type.ime()
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or ime)
            view.updatePadding(safe.left, safe.top, safe.right, safe.bottom)
            val showDock = !insets.isVisible(ime)
            val dockReappeared = showDock && !binding.bottomControls.isVisible
            binding.bottomControls.isVisible = showDock
            if (dockReappeared) view.post(::maybePromptDuplicates)
            insets
        }
        binding.root.requestApplyInsets()
    }

    private fun bindActions() = with(binding) {
        bottomNav.onTabSelected = { tab -> selectPage(Page.entries.first { it.dockTab == tab }) }
        incomingReview.root.onRowClick { openIncomingQueue() }
        incomingReview.reviewButton.onBouncyClick { openIncomingQueue() }
        networkBadge.onBouncyClick { showPopup(DashboardPopup.Kind.BROWSERS) }
        supportFragmentManager.setFragmentResultListener(DashboardPopup.CLEAR_HISTORY_RESULT, this@MainActivity) { _, _ ->
            clearTransferHistory()
        }
        supportFragmentManager.setFragmentResultListener(DashboardPopup.SHARE_QUEUE_RESULT, this@MainActivity) { _, result ->
            confirmShare(result.getStringArrayList(DashboardPopup.SHARE_QUEUE_IDS).orEmpty(), result.getBoolean(DashboardPopup.SHARE_QUEUE_VIEW_ONCE))
        }
        supportFragmentManager.setFragmentResultListener(DashboardPopup.ONLINE_FILES_RESULT, this@MainActivity) { _, result ->
            val choice = result.getString(DashboardPopup.ONLINE_FILES_PICKER)
            DashboardPopup.QueuePicker.entries.firstOrNull { it.name == choice }?.let { pickQueueFiles(QueueTarget.ONLINE, it) }
        }
        supportFragmentManager.setFragmentResultListener(ExternalShareChooserSheet.RESULT, this@MainActivity) { _, result ->
            val batch = incomingShares.pending.value as? ExternalShare.Files ?: return@setFragmentResultListener
            val target = batch.destination(result.getString(ExternalShareChooserSheet.BATCH_ID), result.getString(QueueTarget.ARG_TARGET))
                ?: return@setFragmentResultListener
            stageExternalShare(batch, target)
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
            scanButton.onBouncyClick(::openScanner)
            clipboardButton.onBouncyClick { selectPage(Page.CLIPBOARD) }
            browsersButton.onBouncyClick { showPopup(DashboardPopup.Kind.BROWSERS) }
        }
        with(sendTab) {
            photoTile.onRowClick { pickQueueFiles(QueueTarget.LOCAL, DashboardPopup.QueuePicker.PHOTOS) }
            videoTile.onRowClick { pickQueueFiles(QueueTarget.LOCAL, DashboardPopup.QueuePicker.VIDEOS) }
            documentTile.onRowClick { pickQueueFiles(QueueTarget.LOCAL, DashboardPopup.QueuePicker.DOCUMENTS) }
            archiveTile.onRowClick { pickQueueFiles(QueueTarget.LOCAL, DashboardPopup.QueuePicker.ARCHIVES) }
            folderTile.onBouncyClick { pickQueueFiles(QueueTarget.LOCAL, DashboardPopup.QueuePicker.FOLDER) }
            appTransferCard.onRowClick { openInstalledApps(QueueTarget.LOCAL) }
            sendPrivacy.privacyToggle.onBouncyClick(localQueue::toggleViewOnce)
            clearNearbyTarget.onBouncyClick(nearbyDiscovery::clearTarget)
            sendNearbyQueueButton.onBouncyClick(::sendNearbyQueue)
            shareQueueButton.onBouncyClick(::confirmBrowserQueue)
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
            autoSortToggle.onCheckedChangeListener = settingsManager::setAutoSortIncoming
            duplicateShieldToggle.onCheckedChangeListener = settingsManager::setDuplicateShield
            idleAutoOffPills().forEach { (pill, minutes) -> pill.onBouncyClick { settingsManager.setIdleAutoOffMinutes(minutes) } }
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

    private fun showPopup(kind: DashboardPopup.Kind, files: List<StagedFile> = emptyList(), viewOnce: Boolean = false) {
        val manager = supportFragmentManager
        if (!manager.isStateSaved && manager.findFragmentByTag(DashboardPopup.TAG) == null) {
            DashboardPopup.newInstance(kind, files, viewOnce).showNow(manager, DashboardPopup.TAG)
        }
    }

    private fun confirmShare(ids: List<String>, viewOnce: Boolean) {
        val state = shareLy.session.value
        if (state == ShareSession.Stopping || !localQueue.publish(ids, viewOnce)) {
            message(if (state == ShareSession.Stopping) R.string.share_stopping_note else R.string.share_confirmation_changed)
            return
        }
        if (state == ShareSession.Idle || state is ShareSession.Failed) startSharing()
        renderQueuePublication(localQueue.state.value, shareLy.session.value)
    }

    private fun sendNearbyQueue() {
        val target = displayedNearbyTarget
        val session = shareLy.session.value
        val selected = nearbyDiscovery.selectedNearbyTarget.value
        if (target == null || session !is ShareSession.Active || selected?.sameEndpoint(target) != true ||
            nearbyDiscovery.currentPeer(target) == null
        ) {
            message(R.string.nearby_target_gone)
            return
        }
        nearbyDiscovery.sendSelected(target) { peer -> startNearbyTransfer(session, peer, localQueue.state.value) }
    }

    private fun confirmBrowserQueue() {
        val queue = localQueue.state.value
        if (nearbyDiscovery.selectedNearbyTarget.value == null && canConfirmQueue(queue, shareLy.session.value)) {
            showPopup(DashboardPopup.Kind.SHARE_QUEUE, queue.files, queue.draftViewOnce)
        }
    }

    private fun openSavedIncoming(receipt: IncomingReceipt) {
        val firstSaved = receipt.firstSavedFile ?: return
        if (receipt.fileCount == 1) {
            openHistoryItem(firstSaved)
        } else {
            selectHistoryFilter(HistoryFilter.RECEIVED)
            selectPage(Page.HISTORY)
        }
    }

    private fun openIncomingQueue(source: IncomingSource? = null, promptDuplicates: Boolean = false) {
        val pending = source?.let { shareLy.pendingFilesForReview(it).value } ?: allPendingFiles()
        val manager = supportFragmentManager
        if (pending.isNotEmpty() && !manager.isStateSaved && manager.findFragmentByTag(IncomingQueueBottomSheet.TAG) == null) {
            val conflicts = pending.autoSaveDuplicateIds()
            promptedDuplicates.addAll(conflicts)
            IncomingQueueBottomSheet.newInstance(source, if (promptDuplicates) conflicts else emptySet())
                .showNow(manager, IncomingQueueBottomSheet.TAG)
        }
    }

    private fun allPendingFiles() = pendingIncoming.files.value + onlineTransfers.pendingFiles.value

    private fun List<PendingIncomingFile>.autoSaveDuplicateIds() =
        asSequence().filter { it.conflict?.autoSave == true }.map(PendingIncomingFile::id).toSet()

    private fun maybePromptDuplicates() {
        val conflicts = allPendingFiles().autoSaveDuplicateIds()
        promptedDuplicates.retainAll(conflicts)
        if (conflicts.all { it in promptedDuplicates } || !lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) ||
            !hasWindowFocus() || supportFragmentManager.isStateSaved || !binding.bottomControls.isVisible) return
        // Do not cover an approval, an open preview, or a share destination the user is choosing.
        if (onlineTransfers.state.value.reviewableRequest != null || activeSession()?.nearbyPairing?.request?.value != null ||
            incomingShares.pending.value is ExternalShare.Files ||
            supportFragmentManager.fragments.any { it is DialogFragment && it.isAdded }) return
        openIncomingQueue(promptDuplicates = true)
    }

    private fun renderIncomingReview(files: List<PendingIncomingFile>) = with(binding.incomingReview) {
        if (files.isEmpty()) {
            root.isVisible = false
            promptedDuplicates.clear()
            return@with
        }
        val title = getString(R.string.incoming_pending_badge, files.size)
        val sender = singleIncomingSender(files)?.let { getString(R.string.incoming_banner_from, it) }
            ?: getString(R.string.incoming_multiple_senders)
        incomingCount.text = title
        incomingReviewSender.text = sender
        val duplicatesWaiting = files.any { it.conflict != null }
        incomingReviewBadge.setBackgroundResource(if (duplicatesWaiting) R.drawable.bg_tag_amber else R.drawable.bg_tag_green)
        incomingReviewBadge.imageTintList = ColorStateList.valueOf(getColor(
            if (duplicatesWaiting) R.color.color_on_amber_container else R.color.color_on_primary_container,
        ))
        val description = getString(R.string.incoming_review_description, title, sender)
        root.contentDescription = if (duplicatesWaiting) getString(R.string.queue_summary, description, getString(R.string.duplicate_shield)) else description
        root.isVisible = true
        if (duplicatesWaiting) root.post(::maybePromptDuplicates) else promptedDuplicates.clear()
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
            DashboardPopup.QueuePicker.FOLDER -> if (target == QueueTarget.LOCAL) pickLocalFolder.launch(null) else pickOnlineFolder.launch(null)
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

    private fun openScanner() = startActivity(Intent(this, ScannerActivity::class.java))

    internal fun sendToNearby(peer: NearbyPeer): Boolean {
        val session = activeSession()
        val current = nearbyDiscovery.currentPeer(peer)
        if (session == null || current == null || !session.lan.canReachPeer(current.address)) {
            message(R.string.nearby_target_gone)
            return false
        }
        val draft = localQueue.state.value
        if (draft.files.isEmpty()) {
            if (!nearbyDiscovery.selectTarget(current)) return false
            renderQueuePublication(draft, session)
            selectPage(Page.SEND)
            binding.sendTab.root.scrollTo(0, 0)
            return true
        }
        return startNearbyTransfer(session, current, draft).also { if (it) nearbyDiscovery.clearTarget() }
    }

    private fun startNearbyTransfer(session: ShareSession.Active, peer: NearbyPeer, draft: FileQueueState): Boolean {
        if (draft.files.isEmpty()) return false
        if (draft.draftViewOnce && draft.files.any { !it.canShareViewOnce() }) {
            message(R.string.view_once_unsupported)
            return false
        }
        if (session.nearbySender.start(peer, draft.files, draft.draftViewOnce)) return true // Never publishes the draft.
        message(if (session.nearbySender.state.value?.phase?.running == true) R.string.nearby_sender_busy else R.string.nearby_target_gone)
        return false
    }

    private fun openNearbyPeers() {
        val manager = supportFragmentManager
        if (!manager.isStateSaved && manager.findFragmentByTag(NearbyPeersBottomSheet.TAG) == null) {
            NearbyPeersBottomSheet().showNow(manager, NearbyPeersBottomSheet.TAG)
        }
    }

    private fun bindPrivateMedia() = with(binding) {
        localPrivateMessages = PrivateMediaPanel(shareTab.privateMedia, lifecycleScope, IncomingSource.LAN, message = ::message)
        clipboardPrivateMessages = PrivateMediaPanel(clipboardTab.privateMedia, lifecycleScope, IncomingSource.LAN, message = ::message)
        onlinePrivateMessages = PrivateMediaPanel(onlineTab.privateMedia, lifecycleScope, IncomingSource.ONLINE,
            onStop = { onlineTransfers.cancel() }, message = ::message)

        val local = clipboardTab.voiceComposer
        val online = onlineTab.sendOnlinePanel.voiceComposer
        localVoice = VoiceNoteComposer(local, lifecycleScope, shareLy.voiceRecordingCache, R.string.voice_hint_local,
            ::checkMicrophonePermission, ::localVoiceDelivery, onRecordingChanged = {
                if (localVoice.isRecording) {
                    shareLy.noteLocalActivity()
                    clipboardPrivateMessages.stopPlayback()
                    pickingVoiceDevice = false
                }
                renderVoiceDevice()
            }, message = ::message)
        onlineVoice = VoiceNoteComposer(online, lifecycleScope, shareLy.voiceRecordingCache, R.string.voice_hint_online,
            ::checkMicrophonePermission, ::onlineVoiceDelivery, onRecordingChanged = {
                if (onlineVoice.isRecording) onlinePrivateMessages.stopPlayback()
            }, message = ::message)
        clipboardTab.localVoiceDestination.onBouncyClick {
            pickingVoiceDevice = !pickingVoiceDevice
            renderVoiceDevice()
        }
        renderVoiceDevice()
        // Don't create a recording while process startup is still removing orphaned recordings.
        local.microphone.isEnabled = false
        online.microphone.isEnabled = false
        lifecycleScope.launch {
            shareLy.incomingCacheReady.join()
            local.microphone.isEnabled = true
            online.microphone.isEnabled = true
        }
    }

    private fun cancelVoiceRecording(announce: Boolean = false): Boolean {
        val recording = (::localVoice.isInitialized && localVoice.isRecording) || (::onlineVoice.isInitialized && onlineVoice.isRecording)
        if (::localVoice.isInitialized) localVoice.cancel(announce)
        if (::onlineVoice.isInitialized) onlineVoice.cancel(announce)
        return recording
    }

    private fun checkMicrophonePermission(): Boolean {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return true
        microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
        return false
    }

    private fun renderVoiceDevice(): Unit = with(binding.clipboardTab) {
        val selected = voiceDevice
        localVoiceDestination.text = if (selected == null) getString(R.string.voice_target_browser)
            else getString(R.string.voice_target_nearby, BidiFormatter.getInstance().unicodeWrap(selected.name))
        localVoiceDestination.isEnabled = !localVoice.isRecording
        localVoiceChoices.isVisible = pickingVoiceDevice
        if (!pickingVoiceDevice) return@with
        localVoiceChoices.removeAllViews()
        fun addChoice(label: String, device: VoiceDevice?) {
            val button = ItemVoiceDestinationBinding.inflate(layoutInflater, localVoiceChoices, true).root
            button.text = label
            button.onBouncyClick {
                voiceDevice = device
                pickingVoiceDevice = false
                renderVoiceDevice()
                localVoiceDestination.requestFocus()
            }
        }
        addChoice(getString(R.string.voice_pick_browser), null)
        val session = activeSession() ?: return@with
        nearbyDiscovery.peers.value.filter { session.lan.canReachPeer(it.address) }.forEach { peer ->
            addChoice(BidiFormatter.getInstance().unicodeWrap(peer.deviceName), VoiceDevice(peer.deviceId, peer.deviceName))
        }
    }

    private fun localVoiceDelivery(): ((File) -> Boolean)? {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return null
        val session = activeSession() ?: return noVoiceDestination(R.string.voice_start_local)
        val selected = voiceDevice
        if (selected == null) return { file ->
            (activeSession() === session && session.privateMedia.publishVoice(file)).also { published ->
                if (published) {
                    session.idleActivity.recordActivity()
                    message(R.string.voice_posted)
                }
            }
        }
        val peer = nearbyDiscovery.peers.value.firstOrNull { it.deviceId == selected.id && session.lan.canReachPeer(it.address) }
            ?: return noVoiceDestination(R.string.voice_nearby_gone)
        if (session.nearbySender.state.value?.phase?.running == true) return noVoiceDestination(R.string.voice_nearby_busy)
        // Freeze the intended peer. A disappearing handset never falls back to publishing to the browser.
        return { file ->
            (activeSession() === session && peer in nearbyDiscovery.peers.value && session.nearbySender.startVoice(peer, file))
                .also { if (it) message(R.string.voice_nearby_waiting) }
        }
    }

    private fun onlineVoiceDelivery(): ((File) -> Boolean)? {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) return null
        val options = onlinePanel.voiceOptions() ?: return noVoiceDestination(R.string.voice_wait_for_online)
        return { file -> (onlinePanel.voiceOptions() != null && onlineTransfers.startVoice(file, options)).also { if (it) requestNotifications() } }
    }

    private fun noVoiceDestination(@StringRes reason: Int): Nothing? {
        message(reason)
        return null
    }

    private data class VoiceDevice(val id: String, val name: String)

    private fun observeDashboard() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { shareLy.session.collect(::renderSession) }
                launch { settingsManager.settings.collect(::renderSettings) }
                launch { settingsManager.idleAutoOffMinutes.collect(::renderIdleAutoOff) }
                launch { localQueue.state.collect(::renderQueue) }
                launch { nearbyDiscovery.selectedNearbyTarget.collect { renderQueuePublication(localQueue.state.value, shareLy.session.value) } }
                launch { onlineQueue.state.collect(onlinePanel::renderQueue) }
                launch {
                    onlineTransfers.state.collect {
                        if (it.phase.isRunning) onlineVoice.cancel()
                        onlinePanel.render(it)
                        updateKeepAwake(shareLy.session.value, settingsManager.settings.value)
                    }
                }
                launch { onlineTransfers.pendingFiles.collect { onlinePanel.renderPending(it.size) } }
                launch {
                    combine(shareLy.privateLanMedia.inbox, activePage, ::Pair).collect { (files, page) ->
                        localPrivateMessages.render(if (page == Page.HOME) files else emptyList())
                        clipboardPrivateMessages.render(if (page == Page.CLIPBOARD) files else emptyList())
                    }
                }
                launch {
                    combine(shareLy.privateOnlineMedia.inbox, activePage, ::Pair).collect { (files, page) ->
                        onlinePrivateMessages.render(if (page == Page.ONLINE) files else emptyList())
                    }
                }
                launch {
                    // Auto-Save only controls new arrivals. Existing pending files remain reviewable.
                    combine(pendingIncoming.files, onlineTransfers.pendingFiles) { lan, online -> lan + online }
                        .collect(::renderIncomingReview)
                }
                launch {
                    combine(shareLy.incomingNotice, settingsManager.settings) { notice, settings ->
                        notice to settings.autoSaveIncoming
                    }.distinctUntilChanged().collectLatest { (notice, autoSave) ->
                        val remaining = (notice?.expiresAt ?: 0L) - SystemClock.elapsedRealtime()
                        if (notice == null || remaining <= 0L || !autoSave) {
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

    private fun observeExternalShares() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                incomingShares.pending.collect {
                    yield() // Do not run a fragment transaction during a result callback.
                    val manager = supportFragmentManager
                    if (manager.isStateSaved) return@collect
                    val share = incomingShares.pending.value
                    val batch = (share as? ExternalShare.Files)?.takeIf { it.shortcutTarget == null }
                    val shown = manager.findFragmentByTag(ExternalShareChooserSheet.TAG) as? ExternalShareChooserSheet
                    if (shown?.batchId != batch?.id) {
                        shown?.dismissNow()
                        if (batch != null) ExternalShareChooserSheet.newInstance(batch.id).showNow(manager, ExternalShareChooserSheet.TAG)
                    }
                    when (share) {
                        is ExternalShare.Files -> share.shortcutTarget?.let { stageExternalShare(share, it) }
                        is ExternalShare.Text -> if (incomingShares.consume(share)) {
                            externalClipboardDraft = true
                            selectPage(Page.CLIPBOARD)
                            binding.clipboardTab.clipboardInput.setText(share.text)
                            renderClipboardSend()
                        }
                        ExternalShare.TextTooLong -> if (incomingShares.consume(share)) message(R.string.external_share_text_too_long)
                        ExternalShare.Unreadable -> if (incomingShares.consume(share)) message(R.string.external_share_unreadable)
                        else -> Unit
                    }
                }
            }
        }
    }

    private fun stageExternalShare(batch: ExternalShare.Files, target: QueueTarget) {
        if (!incomingShares.consume(batch)) return
        stageResolved(target, batch.files)
        openSendDraft(target)
        if (batch.incomplete && batch.shortcutTarget != null) message(R.string.external_share_incomplete)
        if (target == QueueTarget.ONLINE && onlineTransfers.state.value.phase.isRunning) message(R.string.external_share_online_queued)
    }

    private fun openSendDraft(target: QueueTarget, animate: Boolean = true) {
        when (target) {
            QueueTarget.LOCAL -> selectPage(Page.SEND, animate)
            QueueTarget.ONLINE -> {
                onlinePanel.selectMode(onlineModeForDraft())
                selectPage(Page.ONLINE, animate)
            }
        }
    }

    private fun onlineModeForDraft() = onlineTransfers.state.value.let { state ->
        // Staging a new draft must not hide the controls for an active receiver.
        state.role.takeIf { state.phase.isRunning } ?: P2pRole.SENDER
    }

    private fun observeNearby() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    NetworkUtils.observeAddresses(applicationContext).collect { addresses ->
                        networkKind = addresses.firstOrNull()?.kind
                        networkChecked = true
                        renderNetwork()
                    }
                }
                launch {
                    nearbyDiscovery.peers.collect { peers ->
                        nearbyPanel.renderPeers(peers)
                        if (pickingVoiceDevice) renderVoiceDevice()
                    }
                }
                launch {
                    shareLy.session.collectLatest { state ->
                        val session = state as? ShareSession.Active
                        if (session == null) {
                            renderNearbySender(null)
                            return@collectLatest
                        }
                        session.nearbyPairing.setForeground(true)
                        try {
                            coroutineScope {
                                launch { session.nearbySender.state.collect(::renderNearbySender) }
                                launch {
                                    settingsManager.settings.map { it.pinEnabled }.distinctUntilChanged().collect {
                                        nearbyDiscovery.advertise(session.port, it)
                                    }
                                }
                            }
                        } finally {
                            nearbyDiscovery.advertise(null)
                            session.nearbyPairing.setForeground(false)
                        }
                    }
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                shareLy.session.collectLatest { state ->
                    val pairing = (state as? ShareSession.Active)?.nearbyPairing
                    (pairing?.request ?: flowOf(null)).collect {
                        yield()
                        val manager = supportFragmentManager
                        if (manager.isStateSaved) return@collect
                        val request = pairing?.request?.value
                        val shown = manager.findFragmentByTag(NearbyApprovalPopup.TAG) as? NearbyApprovalPopup
                        if (request?.id != shown?.requestId) {
                            shown?.dismissNow()
                            if (request != null) NearbyApprovalPopup.newInstance(request.id).showNow(manager, NearbyApprovalPopup.TAG)
                        }
                    }
                }
            }
        }
    }

    private fun renderNearbySender(state: NearbySendState?) {
        nearbyPanel.renderSender(state)
        if (displayedNearbyTarget != null) renderQueuePublication(localQueue.state.value, shareLy.session.value)
    }

    private fun selectPage(page: Page, animate: Boolean = true) {
        val currentPage = activePage.value
        if (animate && currentPage == page) return
        if (currentPage != page) {
            cancelVoiceRecording()
            if (pickingVoiceDevice) {
                pickingVoiceDevice = false
                renderVoiceDevice()
            }
        }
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
        if (active == null) localVoice.cancel()
        val starting = state == ShareSession.Starting
        val stopping = state == ShareSession.Stopping
        with(binding.shareTab) {
            radar.pulsing = starting || active != null
            waveLoader.isVisible = starting || stopping
            beaconButton.isEnabled = !stopping
            val on = active != null || starting || stopping
            val orb = if (on) R.drawable.bg_beacon_stop else R.drawable.bg_beacon_start
            beaconButton.background = InsetDrawable(AppCompatResources.getDrawable(this@MainActivity, orb), beaconButton.dp(12f).roundToInt())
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
                ShareSession.Idle, is ShareSession.Failed -> R.string.home_sharing_off
                ShareSession.Starting -> R.string.home_sharing_starting
                ShareSession.Stopping -> R.string.home_sharing_stopping
                is ShareSession.Active -> R.string.home_sharing_on
            })
            shareStatus.setTextColor(getColor(if (on) R.color.color_telemetry else R.color.color_text_primary))
            val note = when (state) {
                ShareSession.Idle, is ShareSession.Active -> null
                ShareSession.Starting -> R.string.share_starting_note
                ShareSession.Stopping -> R.string.share_stopping_note
                is ShareSession.Failed -> shareFailureText(state.reason)
            }
            shareNote.isVisible = note != null
            if (note != null) {
                shareNote.setText(note)
                shareNote.setTextColor(getColor(if (state is ShareSession.Failed) R.color.color_danger else R.color.color_text_secondary))
            }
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
        nearbyPanel.renderSession(state)
        renderNetwork()
        updateKeepAwake(state, settingsManager.settings.value)
        renderIncoming(clipboard.messages.value.browserToPhoneText?.text.orEmpty())
        renderClipboardSend()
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
        autoSortToggle.setChecked(settings.autoSortIncoming)
        duplicateShieldToggle.setChecked(settings.duplicateShield)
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

    private fun idleAutoOffPills() = with(binding.settingsTab) {
        listOf(idleTen to 10, idleFifteen to SettingsManager.DEFAULT_IDLE_AUTO_OFF_MINUTES, idleThirty to 30, idleNever to 0)
    }

    private fun renderIdleAutoOff(minutes: Int) {
        idleAutoOffPills().forEach { (pill, choice) -> pill.isSelected = minutes == choice }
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
                stageResolved(target, result, selected.size > FileQueueRepository.MAX_FILES)
            }
        }
    }

    private fun stageFolder(target: QueueTarget, treeUri: Uri?) {
        if (treeUri == null) return
        lifecycleScope.launch {
            val context = applicationContext
            val files = try {
                context.readFolderDocuments(treeUri)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: FolderReadException) {
                message(when (error.reason) {
                    FolderReadFailure.UNREADABLE -> R.string.folder_read_error
                    FolderReadFailure.EMPTY -> R.string.folder_empty
                    FolderReadFailure.TOO_MANY_FILES -> R.string.folder_too_large
                    FolderReadFailure.PATH_TOO_LONG -> R.string.folder_path_too_long
                })
                return@launch
            } catch (_: Exception) {
                message(R.string.folder_read_error)
                return@launch
            }
            if (shareLy.fileQueues.forTarget(target).stage(files, wholeFolder = true)) {
                withContext(Dispatchers.IO) { context.retainStagedReadAccess(treeUri) }
            } else message(R.string.folder_queue_full)
        }
    }

    private fun stageResolved(target: QueueTarget, files: List<StagedFile>, capped: Boolean = false) {
        val queue = shareLy.fileQueues.forTarget(target)
        val allFit = queue.stage(files)
        val queued = queue.currentFiles.mapNotNullTo(HashSet()) { (it.source as? UriSource)?.uri }
        lifecycleScope.launch(Dispatchers.IO) {
            for (file in files) {
                val uri = (file.source as? UriSource)?.uri ?: continue
                if (uri in queued) applicationContext.retainStagedReadAccess(Uri.parse(uri))
            }
        }
        if (!allFit || capped) Toast.makeText(this, getString(R.string.queue_limit, FileQueueRepository.MAX_FILES), Toast.LENGTH_SHORT).show()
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
        queue.files.isNotEmpty() && !queue.isPublicationCurrent && session != ShareSession.Stopping &&
            (!queue.draftViewOnce || queue.files.all { it.canShareViewOnce() })

    private fun renderQueuePublication(queue: FileQueueState, session: ShareSession) {
        val target = nearbyDiscovery.selectedNearbyTarget.value.takeIf { session is ShareSession.Active }
        val peerName = target?.let { bidi.unicodeWrap(it.deviceName) }
        displayedNearbyTarget = target
        val live = if (session is ShareSession.Active) queue.publishedIds.size else 0
        val drafts = queue.files.size - live
        val fullyLive = queue.isPublicationCurrent && session is ShareSession.Active
        fun fileCount(count: Int) = resources.getQuantityString(R.plurals.queue_files, count, count)
        val liveLabel = getString(R.string.share_queue_live_hint, fileCount(live))
        with(binding.shareTab.liveFilesNote) {
            isVisible = live > 0
            text = liveLabel
        }
        with(binding.sendTab) {
            nearbyTargetBanner.isVisible = peerName != null
            if (peerName != null) nearbyTargetLabel.text = getString(R.string.nearby_target_banner, peerName)
            val unsupported = queue.draftViewOnce && queue.files.any { !it.canShareViewOnce() }
            sendPrivacy.renderPrivacy(queue.draftViewOnce, editable = session != ShareSession.Stopping, hint = when {
                unsupported -> R.string.view_once_unsupported
                queue.draftViewOnce && target != null -> R.string.nearby_private_hint
                queue.draftViewOnce -> R.string.view_once_local_hint
                queue.hasProtectedPublication -> R.string.view_once_still_live
                else -> null
            })
            // Keep separate click targets: peer loss can happen between touch-down and click delivery.
            with(sendNearbyQueueButton) {
                isVisible = peerName != null
                isEnabled = target != null && queue.files.isNotEmpty() && !unsupported &&
                    (session as? ShareSession.Active)?.nearbySender?.state?.value?.phase?.running != true
                if (peerName != null) text = getString(R.string.nearby_target_send, peerName, fileCount(queue.files.size))
            }
            with(shareQueueButton) {
                isVisible = target == null
                isEnabled = target == null && canConfirmQueue(queue, session)
                if (isActivated != fullyLive) {
                    isActivated = fullyLive
                    setCompoundDrawablesRelativeWithIntrinsicBounds(if (fullyLive) R.drawable.ic_check else R.drawable.ic_send_files, 0, 0, 0)
                }
                if (target == null) {
                    val size = queue.files.takeIf { it.isNotEmpty() }?.let { queueSize(it) }
                    text = when {
                        fullyLive -> getString(R.string.share_queue_sent)
                        queue.isPublicationCurrent && session == ShareSession.Starting -> getString(R.string.portal_starting)
                        queue.confirmedIds.isNotEmpty() -> size?.let { getString(R.string.share_queue_update_size, it) }
                            ?: getString(R.string.share_queue_update)
                        else -> size?.let { getString(R.string.share_queue_size, it) } ?: getString(R.string.share_queue)
                    }
                }
            }
            shareQueueNote.isVisible = queue.files.isNotEmpty()
            shareQueueNote.text = when {
                target != null -> getString(R.string.nearby_target_send_hint)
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
        val input = binding.clipboardTab.clipboardInput
        val text = input.text?.toString().orEmpty()
        if (activeSession() != null) return deliverClipboard(text)
        if (!externalClipboardDraft) return message(R.string.clipboard_not_sharing)
        if (text.isBlank()) return message(R.string.clipboard_empty_input)
        if (startingForClipboard) return
        startingForClipboard = true
        renderClipboardSend()
        lifecycleScope.launch {
            try {
                startSharing()
                when (val session = shareLy.session.first { it != ShareSession.Starting }) {
                    is ShareSession.Active -> if (input.text?.toString() == text) deliverClipboard(text)
                    is ShareSession.Failed -> message(shareFailureText(session.reason))
                    else -> message(R.string.clipboard_not_sharing)
                }
            } finally {
                startingForClipboard = false
                renderClipboardSend()
            }
        }
    }

    private fun deliverClipboard(text: String) {
        if (!clipboard.sendToBrowser(text)) {
            message(R.string.clipboard_empty_input)
            return
        }
        shareLy.noteLocalActivity()
        val input = binding.clipboardTab.clipboardInput
        input.text?.clear()
        externalClipboardDraft = false
        renderClipboardSend()
        hideKeyboard(input)
        message(R.string.clipboard_sent)
    }

    private fun renderClipboardSend() = with(binding.clipboardTab.sendButton) {
        isEnabled = !startingForClipboard
        setText(when {
            startingForClipboard -> R.string.portal_starting
            externalClipboardDraft && activeSession() == null -> R.string.external_share_start_and_send
            else -> R.string.send
        })
    }

    private fun renderUploadPermission() {
        binding.settingsTab.uploadPermissionPanel.isVisible = !canSaveUploads()
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            settingsManager.markNotificationPromptShown()
        ) {
            shareLy.refreshHomeWidget()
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
        const val ACTION_SHOW_LOCAL = "com.sharely.share.action.SHOW_LOCAL"
        const val ACTION_SHOW_ONLINE = "com.sharely.share.action.SHOW_ONLINE"
        const val ACTION_SETUP_COMPLETED = "com.sharely.share.action.SETUP_COMPLETED"
        const val EXTRA_REVEAL_FROM_CENTER = "com.sharely.share.extra.REVEAL_FROM_CENTER"
        const val RESULT_EXIT_FIRST_RUN = Activity.RESULT_FIRST_USER
        private const val STATE_PENDING_LAUNCH = "pending_launch_action"
        private val ARCHIVE_TYPES = arrayOf(
            "application/zip", "application/x-zip-compressed", "application/x-7z-compressed",
            "application/vnd.rar", "application/x-rar-compressed", "application/gzip", "application/x-gzip",
            "application/x-tar", "application/x-bzip2", "application/x-xz", "application/zstd",
        )
    }
}
