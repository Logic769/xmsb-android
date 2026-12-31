package com.xmsb.app.ui.profile

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.constants.Categories
import com.xmsb.app.constants.SourceNames
import com.xmsb.app.data.model.FavoriteItem
import com.xmsb.app.databinding.ItemFavoriteBinding
import com.xmsb.app.util.formatRelativeTime

/** 我的收藏列表适配器：勾选（本页批量取消用）+ 点击进详情 + 单条取消收藏；勾选变化只更新对应行。 */
class FavoriteAdapter(
    private val onToggle: (String) -> Unit,
    private val onOpen: (FavoriteItem) -> Unit,
    private val onRemove: (String) -> Unit,
) : ListAdapter<FavoriteAdapter.Row, FavoriteAdapter.VH>(DIFF) {

    data class Row(
        val item: FavoriteItem,
        val checked: Boolean,
        val removing: Boolean = false,
        val removeFailed: Boolean = false,
    )

    fun submit(
        list: List<FavoriteItem>,
        selectedIds: Set<String>,
        removingIds: Set<String> = emptySet(),
        failedIds: Set<String> = emptySet(),
    ) {
        submitList(list.map {
            Row(
                item = it,
                checked = it.articleId in selectedIds,
                removing = it.articleId in removingIds,
                removeFailed = it.articleId in failedIds,
            )
        })
    }

    class VH(val b: ItemFavoriteBinding) : RecyclerView.ViewHolder(b.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val inflater = LayoutInflater.from(parent.context)
        return VH(ItemFavoriteBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = getItem(position)
        val item = row.item
        val b = holder.b
        val category = Categories.name(item.category)
        if (category.isNotEmpty()) {
            b.tvCategory.visibility = View.VISIBLE
            b.tvCategory.text = category
        } else {
            b.tvCategory.visibility = View.GONE
        }
        b.tvTitle.text = item.title.ifBlank { "（无标题）" }
        // 复选框与取消按钮向 TalkBack 播报对应标题，选中状态仍由 CheckBox 自身播报
        b.cbSelect.contentDescription = "选择收藏：${b.tvTitle.text}"
        val removeText = when {
            row.removing -> "取消中…"
            row.removeFailed -> "重试取消"
            else -> "取消收藏"
        }
        b.tvUnfavorite.text = removeText
        b.tvUnfavorite.isEnabled = !row.removing
        b.tvUnfavorite.alpha = if (row.removing) 0.5f else 1f
        b.tvUnfavorite.contentDescription = when {
            row.removing -> "正在取消收藏：${b.tvTitle.text}"
            row.removeFailed -> "上次取消失败，重试取消收藏：${b.tvTitle.text}"
            else -> "取消收藏：${b.tvTitle.text}"
        }
        b.tvMeta.text = listOf(
            SourceNames.name(item.source.orEmpty()),
            "收藏于 " + formatRelativeTime(item.favoritedAt),
        ).filter { it.isNotBlank() }.joinToString(" · ")

        b.cbSelect.setOnCheckedChangeListener(null)
        b.cbSelect.isChecked = row.checked
        b.cbSelect.setOnCheckedChangeListener { _, _ -> onToggle(item.articleId) }
        b.root.setOnClickListener { onOpen(item) }
        b.tvUnfavorite.setOnClickListener { if (!row.removing) onRemove(item.articleId) }
    }

    companion object {
        private val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean =
                identity(oldItem.item) == identity(newItem.item)

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean = oldItem == newItem

            private fun identity(item: FavoriteItem): String = listOf(
                item.articleId,
                item.url.orEmpty(),
                item.title,
                item.favoritedAt,
            ).joinToString("|")
        }
    }
}
