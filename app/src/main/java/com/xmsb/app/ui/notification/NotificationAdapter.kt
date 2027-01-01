package com.xmsb.app.ui.notification

import android.graphics.Typeface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.databinding.ItemNotificationBinding
import com.xmsb.app.util.formatRelativeTime

/** 消息列表适配器：未读红点 + 标题加粗；已读状态变化只更新对应行。 */
class NotificationAdapter(
    private val onClick: (NotificationItem) -> Unit,
    private val onRetry: (NotificationItem) -> Unit = {},
) : ListAdapter<NotificationAdapter.Row, NotificationAdapter.VH>(DIFF) {

    data class Row(
        val item: NotificationItem,
        val pending: Boolean = false,
        val failure: String? = null,
    )

    fun submit(
        list: List<NotificationItem>,
        pendingIds: Set<Long> = emptySet(),
        failures: Map<Long, String> = emptyMap(),
        onCommitted: (() -> Unit)? = null,
    ) {
        val rows = list.map { Row(it, it.id in pendingIds, failures[it.id]) }
        // 提交完成回调在 diff 结果真正应用到适配器后触发，用于需要等待列表落地的恢复逻辑
        if (onCommitted == null) {
            submitList(rows)
        } else {
            submitList(rows, Runnable { onCommitted() })
        }
    }

    class VH(val b: ItemNotificationBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val inflater = LayoutInflater.from(parent.context)
        return VH(ItemNotificationBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = getItem(position)
        val item = row.item
        val b = holder.b
        b.viewUnread.visibility = if (item.read) View.INVISIBLE else View.VISIBLE
        b.tvTitle.text = item.title.ifBlank { "新公告提醒" }
        b.tvTitle.setTypeface(null, if (item.read) Typeface.NORMAL else Typeface.BOLD)
        if (item.message.isBlank()) {
            b.tvMessage.visibility = View.GONE
        } else {
            b.tvMessage.visibility = View.VISIBLE
            b.tvMessage.text = item.message
        }
        b.tvTime.text = formatRelativeTime(item.createdAt)
        val syncText = when {
            row.pending -> "正在同步已读…"
            row.failure != null -> "已读同步失败，点击重试"
            else -> ""
        }
        b.tvReadRetry.text = syncText
        b.tvReadRetry.visibility = if (syncText.isEmpty()) View.GONE else View.VISIBLE
        b.tvReadRetry.isClickable = row.failure != null
        b.tvReadRetry.contentDescription = if (row.failure != null) {
            "已读同步失败，重试：${item.title.ifBlank { "消息提醒" }}"
        } else {
            "正在同步已读"
        }
        b.tvReadRetry.setOnClickListener { if (row.failure != null) onRetry(item) }
        b.root.contentDescription = buildString {
            append(if (item.read) "已读，" else "未读，")
            append(item.title.ifBlank { "新公告提醒" })
            if (item.message.isNotBlank()) append("，").append(item.message)
            append("，").append(formatRelativeTime(item.createdAt))
            if (row.pending) append("，正在同步已读")
            if (row.failure != null) append("，已读同步失败，可点击重试")
        }
        b.root.setOnClickListener { onClick(item) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean =
                identity(oldItem.item) == identity(newItem.item)

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean =
                oldItem == newItem

            private fun identity(item: NotificationItem): String = listOf(
                item.id.toString(),
                item.articleId.orEmpty(),
                item.createdAt,
                item.title,
            ).joinToString("|")
        }
    }
}
