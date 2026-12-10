package com.sharely.share.ui.legal

import android.view.View
import androidx.annotation.StringRes
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import com.sharely.share.databinding.LegalScreenToolbarBinding
import com.sharely.share.ui.main.configureDashboardSystemBars
import com.sharely.share.ui.view.onBouncyClick

internal fun AppCompatActivity.showLegalScreen(root: View, toolbar: LegalScreenToolbarBinding, @StringRes title: Int) {
    configureDashboardSystemBars()
    setContentView(root)
    ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
        val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        view.updatePadding(safe.left, safe.top, safe.right, safe.bottom)
        insets
    }
    root.requestApplyInsets()
    toolbar.title.setText(title)
    toolbar.backButton.onBouncyClick(onBackPressedDispatcher::onBackPressed)
}
