package com.sharely.share.ui.main

import android.content.Intent
import android.os.Bundle
import androidx.activity.addCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.sharely.share.ShareLyApp
import com.sharely.share.databinding.ActivityOnboardingBinding
import com.sharely.share.ui.view.onBouncyCheck
import com.sharely.share.ui.view.onBouncyClick
import com.sharely.share.ui.view.renderSolidCheck

class OnboardingActivity : AppCompatActivity() {
    private var agreed = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val settings = (application as ShareLyApp).settingsManager
        if (settings.onboardingCompleted) {
            openSetupIfNeeded()
            return
        }
        configureDashboardSystemBars()
        val binding = ActivityOnboardingBinding.inflate(layoutInflater)
        setContentView(binding.root)
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.updatePadding(safe.left, safe.top, safe.right, safe.bottom)
            insets
        }
        binding.root.requestApplyInsets()
        onBackPressedDispatcher.addCallback(this) {
            setResult(MainActivity.RESULT_EXIT_FIRST_RUN)
            finish()
        }

        fun render() {
            binding.agreementRow.isSelected = agreed
            binding.agreementCheck.renderSolidCheck(agreed)
            binding.continueButton.isEnabled = agreed
        }
        agreed = savedInstanceState?.getBoolean("agreed") ?: false
        render()
        binding.agreementRow.onBouncyCheck { agreed = !agreed; render() }
        binding.continueButton.onBouncyClick {
            if (agreed) {
                binding.continueButton.isEnabled = false
                settings.completeOnboarding()
                openSetupIfNeeded()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("agreed", agreed)
    }

    private fun openSetupIfNeeded() {
        if (!(application as ShareLyApp).settingsManager.hasCompletedSetup) {
            // Keep MainActivity as the result owner and keep its original share intent in place.
            startActivity(Intent(this, SetupActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT))
        }
        finish()
    }
}
