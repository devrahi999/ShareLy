package com.sharely.share.ui.legal

import android.content.ActivityNotFoundException
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.sharely.share.BuildConfig
import com.sharely.share.R
import com.sharely.share.databinding.ActivityAboutBinding
import com.sharely.share.ui.view.onBouncyClick

class AboutActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityAboutBinding.inflate(layoutInflater)
        showLegalScreen(binding.root, binding.toolbar, R.string.about_title)
        binding.versionBadge.text = getString(R.string.about_version, BuildConfig.VERSION_NAME)
        binding.shareAppButton.onBouncyClick(::shareApp)
    }

    private fun shareApp() {
        val url = "https://play.google.com/store/apps/details?id=${BuildConfig.APPLICATION_ID}"
        val share = Intent(Intent.ACTION_SEND).setType("text/plain")
            .putExtra(Intent.EXTRA_TEXT, getString(R.string.about_share_message, url))
        try {
            startActivity(Intent.createChooser(share, getString(R.string.about_share_action)))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, R.string.about_share_unavailable, Toast.LENGTH_SHORT).show()
        }
    }
}
