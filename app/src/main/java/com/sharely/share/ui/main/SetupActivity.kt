package com.sharely.share.ui.main

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.view.animation.PathInterpolator
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import com.sharely.share.R
import com.sharely.share.ShareLyApp
import com.sharely.share.databinding.ActivitySetupBinding
import com.sharely.share.service.ShareLyQuickTileService
import com.sharely.share.ui.view.dp
import com.sharely.share.ui.view.motionEnabled
import com.sharely.share.ui.view.onBouncyClick

class SetupActivity : AppCompatActivity() {
    private val app get() = application as ShareLyApp
    private val settings get() = app.settingsManager
    private lateinit var binding: ActivitySetupBinding
    private var quickTileStep = false
    private var notificationStep = NotificationStep.OFFER
    private var tileRequestPending = false
    private var tileAdded = false
    private var completing = false

    private val notifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        resolveNotificationStep(granted)
    }

    override fun attachBaseContext(newBase: Context) {
        delegate.localNightMode = AppCompatDelegate.MODE_NIGHT_YES
        super.attachBaseContext(newBase)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (settings.hasCompletedSetup) {
            completing = savedInstanceState?.getBoolean(STATE_COMPLETING) == true
            if (!completing) finish()
            return
        }
        quickTileStep = savedInstanceState?.getBoolean(STATE_QUICK_TILE) == true
        notificationStep = NotificationStep.entries.getOrNull(savedInstanceState?.getInt(STATE_NOTIFICATIONS) ?: 0)
            ?: NotificationStep.OFFER
        tileAdded = savedInstanceState?.getBoolean(STATE_TILE_ADDED) == true
        configureDashboardSystemBars()
        binding = ActivitySetupBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        binding.root.requestApplyInsets()

        binding.primaryButton.onBouncyClick {
            when {
                quickTileStep -> continueToHome()
                notificationStep == NotificationStep.OFFER -> requestNotifications()
                notificationStep != NotificationStep.REQUESTING -> showStep(quickTile = true)
            }
        }
        binding.laterButton.onBouncyClick {
            // Skipping here shouldn't trigger the permission prompt on the first transfer instead.
            if (Build.VERSION.SDK_INT >= 33) settings.markNotificationPromptShown()
            notificationStep = if (NotificationManagerCompat.from(this).areNotificationsEnabled()) {
                NotificationStep.ENABLED
            } else NotificationStep.SKIPPED
            showStep(quickTile = true)
        }
        binding.addTileButton.onBouncyClick {
            if (Build.VERSION.SDK_INT >= 33) requestQuickTile()
        }
        onBackPressedDispatcher.addCallback(this) {
            if (completing) return@addCallback
            if (quickTileStep) {
                showStep(quickTile = false)
            } else {
                setResult(MainActivity.RESULT_EXIT_FIRST_RUN)
                finish()
            }
        }
        renderStep()
    }

    override fun onPostResume() {
        super.onPostResume()
        // If interrupted by a pause or rotation, continue the handoff instead of replaying the exit.
        if (completing) openHome()
    }

    override fun onPause() {
        if (completing && ::binding.isInitialized) binding.featureCard.animate().cancel()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_QUICK_TILE, quickTileStep)
        outState.putInt(STATE_NOTIFICATIONS, notificationStep.ordinal)
        outState.putBoolean(STATE_TILE_ADDED, tileAdded)
        outState.putBoolean(STATE_COMPLETING, completing)
    }

    private fun requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            settings.markNotificationPromptShown()
            notificationStep = NotificationStep.REQUESTING
            renderStep()
            notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            resolveNotificationStep(NotificationManagerCompat.from(this).areNotificationsEnabled())
        }
    }

    private fun resolveNotificationStep(enabled: Boolean) {
        notificationStep = if (enabled) NotificationStep.ENABLED else NotificationStep.SKIPPED
        if (::binding.isInitialized && !isFinishing && !quickTileStep) renderStep()
    }

    private fun showStep(quickTile: Boolean) {
        quickTileStep = quickTile
        renderStep()
        binding.setupScroll.scrollTo(0, 0)
        val card = binding.featureCard
        card.animate().cancel()
        val animate = motionEnabled()
        card.alpha = if (animate) 0f else 1f
        card.translationY = if (animate) card.dp(if (quickTile) 16f else -16f) else 0f
        if (animate) {
            card.animate().alpha(1f).translationY(0f)
                .setDuration(240L).setInterpolator(FastOutSlowInInterpolator()).start()
        }
    }

    private fun renderStep() = with(binding) {
        stepBadge.text = getString(R.string.setup_step, if (quickTileStep) 2 else 1)
        notificationsContent.isVisible = !quickTileStep
        tileContent.isVisible = quickTileStep
        val notificationsResolved = notificationStep == NotificationStep.ENABLED || notificationStep == NotificationStep.SKIPPED
        notificationStatus.isVisible = notificationsResolved
        if (notificationsResolved) {
            notificationStatus.setText(if (notificationStep == NotificationStep.ENABLED) R.string.setup_notifications_enabled
                else R.string.setup_notifications_skipped)
        }
        laterButton.isVisible = !quickTileStep && !notificationsResolved
        primaryButton.isEnabled = !completing && (quickTileStep || notificationStep != NotificationStep.REQUESTING)
        primaryButton.setText(when {
            quickTileStep -> R.string.setup_continue_home
            notificationsResolved -> R.string.setup_next
            else -> R.string.setup_grant_permission
        })
        addTileButton.isVisible = Build.VERSION.SDK_INT >= 33
        addTileButton.isEnabled = !completing && !tileRequestPending && !tileAdded
        addTileButton.setText(if (tileAdded) R.string.setup_tile_added else R.string.setup_add_tile)
    }

    @RequiresApi(33)
    private fun requestQuickTile() {
        if (tileRequestPending || tileAdded) return
        val statusBar = getSystemService(StatusBarManager::class.java)
        if (statusBar == null) {
            showTileFallback()
            return
        }
        tileRequestPending = true
        renderStep()
        try {
            statusBar.requestAddTileService(
                ComponentName(this, ShareLyQuickTileService::class.java), getString(R.string.app_name),
                Icon.createWithResource(this, R.drawable.ic_sharely_tile), mainExecutor,
            ) { result ->
                if (!isFinishing && !isDestroyed) {
                    tileRequestPending = false
                    when (result) {
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED,
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED -> tileAdded = true
                        StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_NOT_ADDED -> Unit
                        else -> showTileFallback()
                    }
                    renderStep()
                }
            }
        } catch (_: RuntimeException) {
            tileRequestPending = false
            renderStep()
            showTileFallback()
        }
    }

    private fun showTileFallback() {
        if (quickTileStep) Toast.makeText(this, R.string.setup_tile_use_edit, Toast.LENGTH_SHORT).show()
    }

    private fun continueToHome() {
        if (completing || isFinishing) return
        completing = true
        binding.primaryButton.isEnabled = false
        binding.addTileButton.isEnabled = false
        settings.hasCompletedSetup = true
        app.refreshHomeWidget()
        val card = binding.featureCard
        if (!motionEnabled() || !card.isAttachedToWindow) {
            openHome()
            return
        }
        card.animate().cancel()
        card.alpha = 1f
        card.translationY = 0f
        card.animate().scaleX(0.94f).scaleY(0.94f).alpha(0f)
            .setDuration(280L).setInterpolator(PathInterpolator(0.4f, 0f, 0.2f, 1f))
            .withEndAction { openHome() }.start()
    }

    @Suppress("DEPRECATION") // The existing singleTask dashboard may receive this via onNewIntent.
    private fun openHome() {
        if (isFinishing || isDestroyed) return
        if (Build.VERSION.SDK_INT >= 34) overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        startActivity(SetupHomeRoute.completionIntent(this))
        finish()
        if (Build.VERSION.SDK_INT < 34) overridePendingTransition(0, 0)
    }

    private enum class NotificationStep { OFFER, REQUESTING, ENABLED, SKIPPED }

    private companion object {
        const val STATE_QUICK_TILE = "quick_tile_step"
        const val STATE_NOTIFICATIONS = "notifications_step"
        const val STATE_TILE_ADDED = "tile_added"
        const val STATE_COMPLETING = "completing_setup"
    }
}
