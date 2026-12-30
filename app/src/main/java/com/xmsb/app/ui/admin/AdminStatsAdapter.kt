package com.xmsb.app.ui.admin

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.data.model.AdminCategory
import com.xmsb.app.data.model.AdminStats
import com.xmsb.app.databinding.ViewAdminCategoryRowBinding
import com.xmsb.app.databinding.ViewAdminStatsHeaderBinding
import com.xmsb.app.util.isYmd
import org.joda.time.LocalDate

/**
 * 统计看板适配器：第 0 项是头部（4 统计卡 + 趋势折线 + 成功率环 + 分类标题），之后是分类分布横条。
 * 头部与分类行都用 ViewBinding；放 RecyclerView 里滚动，避免嵌套 ScrollView。
 */
class AdminStatsAdapter : ListAdapter<AdminStatsAdapter.Row, RecyclerView.ViewHolder>(DIFF) {

    sealed interface Row {
        data class Header(val stats: AdminStats, val selectedDays: Int) : Row
        data class Category(val item: AdminCategory, val maxCount: Int) : Row
    }

    fun submit(stats: AdminStats, selectedDays: Int) {
        val maxCount = stats.categories.maxOfOrNull { it.count.coerceAtLeast(0) } ?: 0
        val rows = ArrayList<Row>(1 + stats.categories.size)
        rows += Row.Header(stats, selectedDays)
        for (category in stats.categories) rows += Row.Category(category, maxCount)
        submitList(rows)
    }

    override fun getItemViewType(position: Int): Int = when (getItem(position)) {
        is Row.Header -> TYPE_HEADER
        is Row.Category -> TYPE_CATEGORY
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == TYPE_HEADER) {
            HeaderVH(ViewAdminStatsHeaderBinding.inflate(inflater, parent, false))
        } else {
            CategoryVH(ViewAdminCategoryRowBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = getItem(position)) {
            is Row.Header -> bindHeader((holder as HeaderVH).b, row.stats, row.selectedDays)
            is Row.Category -> bindCategory((holder as CategoryVH).b, row.item, row.maxCount)
        }
    }

    private fun bindHeader(b: ViewAdminStatsHeaderBinding, s: AdminStats, fallbackDays: Int) {
        val totals = s.totals
        b.tvTotalArticles.text = totals.articles.toString()
        b.tvTotalSources.text = totals.sources.toString()
        b.tvTotalUsers.text = totals.users.toString()
        b.tvTotalActiveUsers.text = totals.activeUsers.toString()

        // success_rate 服务端已是 0-100；这里只做合法范围夹取，绝不乘 100。
        val rate = if (s.successRate.isNaN() || s.successRate.isInfinite()) {
            0.0
        } else {
            s.successRate.coerceIn(0.0, 100.0)
        }
        b.ringSuccess.setRate(rate)
        val succeeded = s.jobs["succeeded"] ?: 0
        val failed = s.jobs["failed"] ?: 0
        b.tvJobsSucceeded.text = succeeded.toString()
        b.tvJobsFailed.text = failed.toString()

        val days = s.days.takeIf { it in 1..90 } ?: fallbackDays
        b.tvSuccessHint.text = "近 $days 天 · 按已完成任务统计"

        val trend = buildTrend(s, fallbackDays)
        b.tvTrendHint.text = if (trend.filled) {
            "近 ${trend.labels.size} 天 · 按发布日期统计，缺失日期按 0 补齐"
        } else {
            "按返回值展示有数据日期，共 ${trend.labels.size} 天"
        }
        b.trendChart.setData(trend.labels, trend.values)
        b.tvCategoryEmpty.visibility = if (s.categories.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun bindCategory(b: ViewAdminCategoryRowBinding, item: AdminCategory, maxCount: Int) {
        val name = item.category.takeIf { it.isNotBlank() } ?: "未分类"
        val safeCount = item.count.coerceAtLeast(0)
        val fraction = if (maxCount <= 0) 0f else safeCount.toFloat() / maxCount.toFloat()
        b.tvCategoryName.text = name
        b.tvCategoryCount.text = "${item.count} 篇"
        b.barCategory.setFraction(fraction)
        b.barCategory.contentDescription = "$name ${item.count} 篇"
    }

    private data class TrendData(
        val labels: List<String>,
        val values: List<Int>,
        val filled: Boolean,
    )

    /**
     * 优先按 range_start + days 补齐窗口内每一天（缺失日期记 0）；
     * range_start 缺失/非法时退回「只展示有数据的日期」，由标题提示口径。
     */
    private fun buildTrend(s: AdminStats, fallbackDays: Int): TrendData {
        val days = s.days.takeIf { it in 1..90 } ?: fallbackDays.coerceIn(1, 90)
        val startText = s.rangeStart.trim()
        if (isYmd(startText)) {
            val start = runCatching { LocalDate.parse(startText) }.getOrNull()
            if (start != null) {
                val counts = HashMap<String, Int>()
                for (d in s.daily) {
                    val key = d.day.trim()
                    if (key.isNotEmpty()) {
                        counts[key] = (counts[key] ?: 0) + d.count.coerceAtLeast(0)
                    }
                }
                val labels = ArrayList<String>(days)
                val values = ArrayList<Int>(days)
                for (i in 0 until days) {
                    val date = start.plusDays(i)
                    labels.add(date.toString("MM-dd"))
                    values.add(counts[date.toString("yyyy-MM-dd")] ?: 0)
                }
                return TrendData(labels, values, filled = true)
            }
        }
        val sorted = s.daily.sortedBy { it.day }
        return TrendData(
            labels = sorted.map { shortDay(it.day) },
            values = sorted.map { it.count.coerceAtLeast(0) },
            filled = false,
        )
    }

    private fun shortDay(raw: String): String {
        val text = raw.trim()
        return if (text.length >= 10 && text[4] == '-' && text[7] == '-') {
            text.substring(5, 10)
        } else {
            text
        }
    }

    class HeaderVH(val b: ViewAdminStatsHeaderBinding) : RecyclerView.ViewHolder(b.root)

    class CategoryVH(val b: ViewAdminCategoryRowBinding) : RecyclerView.ViewHolder(b.root)

    companion object {
        private const val TYPE_HEADER = 0
        private const val TYPE_CATEGORY = 1

        private val DIFF = object : DiffUtil.ItemCallback<Row>() {
            override fun areItemsTheSame(oldItem: Row, newItem: Row): Boolean = when {
                oldItem is Row.Header && newItem is Row.Header -> true
                oldItem is Row.Category && newItem is Row.Category ->
                    oldItem.item.category == newItem.item.category
                else -> false
            }

            override fun areContentsTheSame(oldItem: Row, newItem: Row): Boolean = oldItem == newItem
        }
    }
}
