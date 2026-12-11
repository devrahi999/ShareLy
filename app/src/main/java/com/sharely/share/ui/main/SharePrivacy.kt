package com.sharely.share.ui.main

import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import com.sharely.share.R
import com.sharely.share.databinding.ViewSharePrivacyBinding

internal fun ViewSharePrivacyBinding.renderPrivacy(selected: Boolean, editable: Boolean, @StringRes hint: Int?) {
    privacyToggle.isSelected = selected
    privacyToggle.isEnabled = editable
    ViewCompat.setStateDescription(privacyToggle, root.context.getString(if (selected) R.string.view_once_on else R.string.view_once_off))
    privacyHint.isVisible = hint != null
    if (hint != null) privacyHint.setText(hint)
}
