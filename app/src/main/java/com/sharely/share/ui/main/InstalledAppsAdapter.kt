package com.sharely.share.ui.main

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sharely.share.R
import com.sharely.share.data.repository.InstalledApp
import com.sharely.share.databinding.ItemInstalledAppBinding
import com.sharely.share.ui.view.onBouncyClick

internal data class AppPickerRow(val app: InstalledApp, val selected: Boolean)

internal class InstalledAppsAdapter(private val toggle: (InstalledApp) -> Unit) :
    ListAdapter<AppPickerRow, InstalledAppsAdapter.Holder>(AppDiff) {
    init { stateRestorationPolicy = StateRestorationPolicy.PREVENT_WHEN_EMPTY }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemInstalledAppBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(private val binding: ItemInstalledAppBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.root.onBouncyClick {
                val position = bindingAdapterPosition
                if (position != RecyclerView.NO_POSITION) toggle(getItem(position).app)
            }
            ViewCompat.setAccessibilityDelegate(binding.root, object : AccessibilityDelegateCompat() {
                override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                    super.onInitializeAccessibilityNodeInfo(host, info)
                    info.className = "android.widget.CheckBox"
                    info.isCheckable = true
                    info.setChecked(if (host.isSelected) AccessibilityNodeInfoCompat.CHECKED_STATE_TRUE else AccessibilityNodeInfoCompat.CHECKED_STATE_FALSE)
                    info.isSelected = false // Announce checked, not checked and selected.
                }
            })
        }

        fun bind(row: AppPickerRow) = with(binding) {
            val app = row.app
            val context = root.context
            val size = context.getString(R.string.app_transfer_size, app.totalSizeBytes / 1_000_000.0)
            val meta = context.getString(R.string.app_transfer_version_size, app.versionName, size)
            appIcon.setImageDrawable(app.icon)
            appName.text = app.appName
            appMeta.text = meta
            splitBadge.isVisible = app.isSplit
            root.isSelected = row.selected
            root.contentDescription = context.getString(
                if (app.isSplit) R.string.app_transfer_split_description else R.string.app_transfer_row_description,
                app.appName, meta,
            )
            checkCircle.setBackgroundResource(if (row.selected) R.drawable.bg_pill_emerald else R.drawable.bg_pill_raised)
            checkCircle.setImageResource(if (row.selected) R.drawable.ic_check else 0)
        }
    }

    private object AppDiff : DiffUtil.ItemCallback<AppPickerRow>() {
        override fun areItemsTheSame(oldItem: AppPickerRow, newItem: AppPickerRow) = oldItem.app.packageName == newItem.app.packageName
        override fun areContentsTheSame(oldItem: AppPickerRow, newItem: AppPickerRow) = oldItem == newItem
    }
}
