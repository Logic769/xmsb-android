package com.xmsb.app.ui.category

import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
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
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.databinding.ItemFeedArticleBinding
import com.xmsb.app.databinding.ItemFeedFooterBinding
import com.xmsb.app.ui.common.applyValueBadge
import com.xmsb.app.util.displayPublishedAt
import com.xmsb.app.util.formatRelativeTime
import com.xmsb.app.util.isHighValue
import com.xmsb.app.util.valuePercent

/**
 * 分类公告列表：IT之家 v8 列表（标题 15sp + meta 11sp + 价值徽标替代评论数）+ 加载更多 footer。
 * 不引 Paging（IT之家无此依赖），按 limit/offset 手动追加。
 * 文章行与页脚行统一走 ListAdapter/DiffUtil：加载更多、页脚状态翻转、行业名后到时只更新变化行。
 */
class ArticleAdapter(
    private val onClick: (ArticleSummary) -> Unit,
    private val onFooterClick: () -> Unit,
) : ListAdapter<ArticleAdapter.Row, RecyclerView.ViewHolder>(DIFF) {

    enum class Footer { NONE, LOADING, MORE, END, ERROR }

    sealed interface Row {
        data class Article(val item: ArticleSummary, val industryName: String) : Row
        data class FooterRow(val state: Footer) : Row
    }

    private var items: List<ArticleSummary> = emptyList()
    private var footer: Footer = Footer.NONE
    private var industryNames: Map<String, String> = emptyMap()

    fun currentItems(): List<ArticleSummary> = items
    fun currentFooter(): Footer = footer
    fun currentIndustryNames(): Map<String, String> = industryNames

    /**
     * 状态未变（列表、footer、行业名称表都相同）时不提交，
     * 避免因无关状态变化（如加载中标志翻转）触发列表更新。
     */
    fun submit(
        newItems: List<ArticleSummary>,
        newFooter: Footer,
        newIndustryNames: Map<String, String> = emptyMap(),
    ) {
        if (newItems == items && newFooter == footer && newIndustryNames == industryNames) return
        items = newItems
        footer = newFooter
        industryNames = newIndustryNames
        val rows = ArrayList<Row>(newItems.size + if (newFooter == Footer.NONE) 0 else 1)
        for (item in newItems) {
            val key = item.industry?.trim().orEmpty()
            val name = if (key.isEmpty()) "" else (newIndustryNames[key] ?: key)
            rows += Row.Article(item, name)
        }
        if (newFooter != Footer.NONE) rows += Row.FooterRow(newFooter)
        submitList(rows)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is Row.Article -> TYPE_ARTICLE
        is Row.FooterRow -> TYPE_FOOTER
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_ARTICLE) {
            ArticleHolder(ItemFeedArticleBinding.inflate(inflater, parent, false))
        } else {
            FooterHolder(ItemFeedFooterBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is Row.Article -> (holder as ArticleHolder).bind(row.item, row.industryName)
            is Row.FooterRow -> (holder as FooterHolder).bind(row.state)
        }
    }

    inner class ArticleHolder(
        private val binding: ItemFeedArticleBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(item: ArticleSummary, industryName: String) {
            val ctx = binding.root.context
            binding.tvTitle.text = item.title.ifBlank { "（无标题）" }

            val metaParts = mutableListOf<String>()
            if (!item.category.isNullOrBlank()) metaParts += Categories.name(item.category)
            if (industryName.isNotEmpty()) metaParts += industryName
            metaParts += SourceNames.name(item.source)
            metaParts += formatRelativeTime(displayPublishedAt(item.publishedAt, item.publishedAtUtc))
            binding.tvMeta.text = metaParts.joinToString(" · ")

            val percent = valuePercent(item.valueScore, item.relevanceScore)
            applyValueBadge(binding.tvScore, percent, item.valueBand)

            val reason = item.relevanceReason?.trim().orEmpty()
            if (isHighValue(percent, item.valueBand) && reason.isNotEmpty()) {
                binding.tvSummary.visibility = View.VISIBLE
                val label = "AI 摘要 · "
                val text = SpannableString(label + reason)
                text.setSpan(
                    ForegroundColorSpan(ContextCompat.getColor(ctx, R.color.ithome_red)),
                    0,
                    label.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                text.setSpan(
                    StyleSpan(Typeface.BOLD),
                    0,
                    label.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                binding.tvSummary.text = text
            } else {
                binding.tvSummary.visibility = View.GONE
            }
            binding.root.setOnClickListener { onClick(item) }
        }
    }

    inner class FooterHolder(
        private val binding: ItemFeedFooterBinding,
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(state: Footer) {
            binding.pbFooter.visibility = if (state == Footer.LOADING) View.VISIBLE else View.GONE
            binding.tvFooter.text = when (state) {
                Footer.LOADING -> "正在加载…"
                Footer.MORE -> "点击加载更多"
                Footer.END -> "没有更多了"
                Footer.ERROR -> "加载失败，点击重试"
                Footer.NONE -> ""
            }
            binding.root.setOnClickListener {
                if (state == Footer.MORE || state == Footer.ERROR) onFooterClick()
            }
        }
    }

    companion object {
        private const val TYPE_ARTICLE = 0
        private const val TYPE_FOOTER = 1

        private val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean = when {
                oldItem is Row.Article && newItem is Row.Article ->
                    identity(oldItem.item) == identity(newItem.item)
                oldItem is Row.FooterRow && newItem is Row.FooterRow -> true
                else -> false
            }

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean = oldItem == newItem

            private fun identity(item: ArticleSummary): String = listOf(
                item.articleId,
                item.source.orEmpty(),
                item.url.orEmpty(),
                item.title,
                item.publishedAt.orEmpty(),
            ).joinToString("|")
        }
    }
}
