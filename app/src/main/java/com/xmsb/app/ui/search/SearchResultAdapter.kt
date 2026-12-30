package com.xmsb.app.ui.search

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.R
import com.xmsb.app.constants.Categories
import com.xmsb.app.constants.SourceNames
import com.xmsb.app.databinding.ItemFeedArticleBinding
import com.xmsb.app.ui.common.applyValueBadge
import com.xmsb.app.ui.common.highlightTerms
import com.xmsb.app.util.displayPublishedAt
import com.xmsb.app.util.formatRelativeTime
import com.xmsb.app.util.isHighValue
import com.xmsb.app.util.valuePercent

/** 检索结果卡片适配器：按卡片身份 + 内容 Diff，避免无 id/重复 id 时合并丢卡片。 */
class SearchResultAdapter(
    private val onOpen: (SearchCard) -> Unit,
) : ListAdapter<SearchResultAdapter.Row, SearchResultAdapter.VH>(DIFF) {

    data class Row(val card: SearchCard, val industryName: String)

    class VH(val b: ItemFeedArticleBinding) : RecyclerView.ViewHolder(b.root)

    fun submitRows(cards: List<SearchCard>, industryNames: Map<String, String>) {
        val rows = cards.map { card ->
            val key = card.industry?.trim().orEmpty()
            Row(card, if (key.isEmpty()) "" else (industryNames[key] ?: key))
        }
        submitList(rows)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val inflater = LayoutInflater.from(parent.context)
        return VH(ItemFeedArticleBinding.inflate(inflater, parent, false))
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val row = getItem(position)
        val card = row.card
        val item = holder.b
        val ctx = item.root.context
        val red = ContextCompat.getColor(ctx, R.color.ithome_red)

        val title = card.title.ifBlank { "（无标题）" }
        item.tvTitle.text = highlightTerms(title, card.matchedTerms, red)

        val meta = mutableListOf<String>()
        if (!card.category.isNullOrBlank()) meta += Categories.name(card.category)
        if (row.industryName.isNotEmpty()) meta += row.industryName
        meta += SourceNames.name(card.source)
        meta += formatRelativeTime(displayPublishedAt(card.publishedAt, card.publishedAtUtc))
        item.tvMeta.text = meta.joinToString(" · ")

        val percent = valuePercent(card.valueScore, card.relevanceScore)
        applyValueBadge(item.tvScore, percent, card.valueBand)

        val reason = card.relevanceReason?.trim().orEmpty()
        if (isHighValue(percent, card.valueBand) && reason.isNotEmpty()) {
            item.tvSummary.visibility = View.VISIBLE
            item.tvSummary.text = "AI 摘要 · $reason"
        } else {
            item.tvSummary.visibility = View.GONE
        }
        item.root.setOnClickListener { onOpen(card) }
    }

    private companion object {
        val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean =
                identity(oldItem.card) == identity(newItem.card)

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean =
                oldItem == newItem

            private fun identity(card: SearchCard): String =
                listOf(
                    card.articleId,
                    card.source.orEmpty(),
                    card.url,
                    card.title,
                    card.publishedAt.orEmpty(),
                ).joinToString("|")
        }
    }
}
