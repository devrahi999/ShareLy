package com.sharely.share.ui.main

import android.content.Context
import android.widget.TextView
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sharely.share.R
import com.sharely.share.data.repository.StagedFile
import com.sharely.share.databinding.ItemStagedFileBinding
import com.sharely.share.ui.view.onBouncyClick
import java.util.Locale

internal fun Context.queueSummary(files: List<StagedFile>, useMegabytes: Boolean = false): String {
    val sizeLabel = queueSize(files, useMegabytes) ?: getString(R.string.queue_size_unknown)
    return getString(R.string.queue_summary, resources.getQuantityString(R.plurals.queue_files, files.size, files.size), sizeLabel)
}

internal fun Context.queueSize(files: List<StagedFile>, useMegabytes: Boolean = false): String? {
    val sizes = files.mapNotNull(StagedFile::size)
    if (files.isNotEmpty() && sizes.isEmpty()) return null
    val total = sizes.fold(0L) { sum, size -> sum + minOf(size, Long.MAX_VALUE - sum) }
    val label = when {
        useMegabytes -> getString(R.string.online_queue_megabytes, total / 1_000_000.0)
        files.isEmpty() -> getString(R.string.queue_zero_size)
        else -> Formatter.formatShortFileSize(this, total)
    }
    return if (sizes.size != files.size) getString(R.string.queue_partial_size, label) else label
}

private val shortExtension = Regex("[A-Za-z0-9]{1,5}")

internal fun Context.fileBadgeLabel(fileName: String, mimeType: String): String {
    val extension = fileName.substringAfterLast('.', "")
    return if (shortExtension.matches(extension)) {
        extension.uppercase(Locale.ROOT)
    } else {
        when {
            mimeType.startsWith("image/") -> getString(R.string.queue_badge_image)
            mimeType.startsWith("video/") -> getString(R.string.queue_badge_video)
            mimeType.startsWith("audio/") -> getString(R.string.queue_badge_audio)
            else -> getString(R.string.queue_badge_file)
        }
    }
}

internal fun TextView.renderFileBadge(fileName: String, mimeType: String, amber: Boolean) {
    text = context.fileBadgeLabel(fileName, mimeType)
    setBackgroundResource(if (amber) R.drawable.bg_tag_amber else R.drawable.bg_tag_green)
    setTextColor(context.getColor(if (amber) R.color.color_on_amber_container else R.color.color_on_primary_container))
}

internal fun ItemStagedFileBinding.render(file: StagedFile) {
    val context = root.context
    val amber = file.mimeType.startsWith("video/") || file.name.endsWith(".zip", true) || file.name.endsWith(".apks", true)
    fileBadge.renderFileBadge(file.name, file.mimeType, amber)
    fileName.text = file.name
    fileFolder.text = file.relativePath
    fileFolder.isVisible = !file.relativePath.isNullOrEmpty()
    fileSize.text = file.size?.let { Formatter.formatShortFileSize(context, it) }
        ?: context.getString(R.string.queue_size_unknown)
    removeButton.contentDescription = context.getString(R.string.remove_file, file.name)
}

internal class StagedFilesAdapter(private val remove: (String) -> Unit) :
    ListAdapter<StagedFile, StagedFilesAdapter.Holder>(FileDiff) {
    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) = Holder(
        ItemStagedFileBinding.inflate(LayoutInflater.from(parent.context), parent, false),
    )

    override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(getItem(position))

    inner class Holder(private val binding: ItemStagedFileBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.removeButton.onBouncyClick {
                val index = bindingAdapterPosition
                if (index != RecyclerView.NO_POSITION) remove(getItem(index).id)
            }
        }

        fun bind(file: StagedFile) = binding.render(file)
    }

    private object FileDiff : DiffUtil.ItemCallback<StagedFile>() {
        override fun areItemsTheSame(oldItem: StagedFile, newItem: StagedFile) = oldItem.id == newItem.id
        override fun areContentsTheSame(oldItem: StagedFile, newItem: StagedFile) = oldItem == newItem
    }
}
