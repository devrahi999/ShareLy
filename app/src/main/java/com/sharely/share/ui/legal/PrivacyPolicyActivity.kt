package com.sharely.share.ui.legal

import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.sharely.share.R
import com.sharely.share.databinding.ActivityPrivacyPolicyBinding

class PrivacyPolicyActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val binding = ActivityPrivacyPolicyBinding.inflate(layoutInflater)
        showLegalScreen(binding.root, binding.toolbar, R.string.privacy_policy)
    }
}
