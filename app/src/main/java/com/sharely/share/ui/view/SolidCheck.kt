package com.sharely.share.ui.view

import android.view.View
import android.widget.ImageView
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CHECKED_STATE_FALSE
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CHECKED_STATE_TRUE
import com.sharely.share.R

/** A full-row touch target with checkbox semantics and a solid, borderless check mark. */
internal fun View.onBouncyCheck(action: () -> Unit) {
    ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = "android.widget.CheckBox"
            info.isCheckable = true
            info.setChecked(if (host.isSelected) CHECKED_STATE_TRUE else CHECKED_STATE_FALSE)
            info.isSelected = false
        }
    })
    onBouncyClick(action)
}

internal fun ImageView.renderSolidCheck(checked: Boolean) {
    setBackgroundResource(if (checked) R.drawable.bg_check_solid_on else R.drawable.bg_check_solid_off)
    setImageResource(if (checked) R.drawable.ic_check else 0)
}
