package com.xmsb.app.ui.profile

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.constants.Categories
import com.xmsb.app.constants.SourceNames
import com.xmsb.app.data.model.HistoryItem
import com.xmsb.app.databinding.ItemHistoryBinding
import com.xmsb.app.util.formatRelativeTime

/** 浏览历史列表适配器：点击进详情；翻页/删除时按行 Diff，避免整表重绑。 */
class HistoryAdapter(
    private val onOpen: (HistoryItem) -> Unit,
) : ListAdapter<HistoryItem, HistoryAdapter.VH>(DIFF) {

    fun submit(list: List<HistoryItem>) {
        submitList(list)
    }

    class VH(val b: ItemHistoryBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val inflater = LayoutInflater.from(parent.context)
        return VH(ItemHistoryBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = getItem(position)
        val b = holder.b
        val category = Categories.name(item.category)
        if (category.isNotEmpty()) {
            b.tvCategory.visibility = View.VISIBLE
            b.tvCategory.text = category
        } else {
            b.tvCategory.visibility = View.GONE
        }
        b.tvTitle.text = item.title.ifBlank { "（无标题）" }
        b.tvMeta.text = listOf(
            SourceNames.name(item.source.orEmpty()),
            formatRelativeTime(item.viewedAt),
        ).filter { it.isNotBlank() }.joinToString(" · ")
        b.root.setOnClickListener { onOpen(item) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<HistoryItem>() {
            override fun areItemsTheSame(oldItem: HistoryItem, newItem: HistoryItem): Boolean =
                identity(oldItem) == identity(newItem)

            override fun areContentsTheSame(oldItem: HistoryItem, newItem: HistoryItem): Boolean =
                oldItem == newItem

            private fun identity(item: HistoryItem): String = listOf(
                item.articleId,
                item.url.orEmpty(),
                item.title,
                item.viewedAt,
            ).joinToString("|")
        }
    }
}
