package com.sharely.share.ui.main

import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.sharely.share.R
import com.sharely.share.data.db.TransferEntity
import com.sharely.share.databinding.ItemHistoryDayBinding
import com.sharely.share.databinding.ItemTransferHistoryBinding
import com.sharely.share.ui.view.onBouncyClick
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlin.math.abs

internal sealed interface HistoryRow {
    data class Day(val date: LocalDate) : HistoryRow
    data class File(val entry: TransferEntity) : HistoryRow

    companion object {
        fun from(entries: List<TransferEntity>, zone: ZoneId = ZoneId.systemDefault()): List<HistoryRow> = buildList {
            var previousDay: LocalDate? = null
            for (entry in entries) {
                val day = Instant.ofEpochMilli(entry.timestamp).atZone(zone).toLocalDate()
                if (day != previousDay) add(Day(day))
                add(File(entry))
                previousDay = day
            }
        }
    }
}

internal class TransferHistoryAdapter(
    private val onOpen: (TransferEntity) -> Unit,
) : ListAdapter<HistoryRow, RecyclerView.ViewHolder>(HistoryDiff) {

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is HistoryRow.Day -> R.layout.item_history_day
        is HistoryRow.File -> R.layout.item_transfer_history
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            R.layout.item_history_day -> DayHolder(ItemHistoryDayBinding.inflate(inflater, parent, false))
            else -> FileHolder(ItemTransferHistoryBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is HistoryRow.Day -> (holder as DayHolder).bind(row.date)
            is HistoryRow.File -> (holder as FileHolder).bind(row.entry)
        }
    }

    private class DayHolder(private val binding: ItemHistoryDayBinding) : RecyclerView.ViewHolder(binding.root) {
        fun bind(date: LocalDate) = with(binding.root) {
            val today = LocalDate.now()
            text = when (date) {
                today -> context.getString(R.string.history_today)
                today.minusDays(1) -> context.getString(R.string.history_yesterday)
                else -> date.format(DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM)
                    .withLocale(resources.configuration.locales[0]))
            }
        }
    }

    private inner class FileHolder(private val binding: ItemTransferHistoryBinding) : RecyclerView.ViewHolder(binding.root) {
        init {
            binding.openButton.onBouncyClick {
                val index = bindingAdapterPosition
                if (index != RecyclerView.NO_POSITION) (getItem(index) as? HistoryRow.File)?.let { onOpen(it.entry) }
            }
        }

        fun bind(entry: TransferEntity) = with(binding) {
            val context = root.context
            val received = entry.direction == TransferEntity.DIRECTION_RECEIVED
            fileBadge.renderFileBadge(entry.fileName, entry.mimeType, amber = !received)
            fileName.text = entry.fileName
            val direction = context.getString(if (received) R.string.history_direction_received else R.string.history_direction_sent)
            val size = Formatter.formatShortFileSize(context, entry.fileSize.coerceAtLeast(0L))
            val now = System.currentTimeMillis()
            val time = if (abs(now - entry.timestamp) < DateUtils.MINUTE_IN_MILLIS) {
                context.getString(R.string.history_just_now)
            } else {
                DateUtils.getRelativeTimeSpanString(entry.timestamp, now, DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE)
            }
            fileMeta.text = context.getString(R.string.history_meta_format, direction, size, time)
            browserDevice.isVisible = entry.browserDevice != null
            browserDevice.text = entry.browserDevice?.let {
                context.getString(if (received) R.string.incoming_banner_from else R.string.history_browser_to, it)
            }
            openButton.contentDescription = context.getString(R.string.history_open_file, entry.fileName)
        }
    }

    private object HistoryDiff : DiffUtil.ItemCallback<HistoryRow>() {
        override fun areItemsTheSame(oldItem: HistoryRow, newItem: HistoryRow): Boolean = when (oldItem) {
            is HistoryRow.Day -> newItem is HistoryRow.Day && oldItem.date == newItem.date
            is HistoryRow.File -> newItem is HistoryRow.File && oldItem.entry.id == newItem.entry.id
        }

        override fun areContentsTheSame(oldItem: HistoryRow, newItem: HistoryRow) = oldItem == newItem
    }
}
