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
) : ListAdapter<NotificationItem, NotificationAdapter.VH>(DIFF) {

    fun submit(list: List<NotificationItem>) {
        submitList(list)
    }

    class VH(val b: ItemNotificationBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val inflater = LayoutInflater.from(parent.context)
        return VH(ItemNotificationBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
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
        b.root.setOnClickListener { onClick(item) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<NotificationItem>() {
            override fun areItemsTheSame(oldItem: NotificationItem, newItem: NotificationItem): Boolean =
                identity(oldItem) == identity(newItem)

            override fun areContentsTheSame(oldItem: NotificationItem, newItem: NotificationItem): Boolean =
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
