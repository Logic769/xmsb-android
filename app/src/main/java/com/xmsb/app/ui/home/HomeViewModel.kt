package com.xmsb.app.ui.home

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.constants.Categories
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.CategoryDef
import com.xmsb.app.data.model.CategoryStat
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.data.repo.ArticlePage
import com.xmsb.app.data.repo.ArticleQuery
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.data.repo.RecommendationResult
import com.xmsb.app.data.repo.TodoResult
import com.xmsb.app.util.dayPart
import com.xmsb.app.util.formatClockTime
import com.xmsb.app.util.isHighValue
import com.xmsb.app.util.isYmd
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.joda.time.LocalDate

/**
 * 首页：3 统计卡 + 近期申报截止 + 推荐 Top10 + 分类分布（分块降级，口径对齐 insight-web HomeView）。
 * - 今日新增：最新 100 篇里 published_at 日期 == 今天
 * - 近 7 天高价值：最新 100 篇里 published_at 落在含今天 7 天窗口且 value_band=high（缺失时回退价值分 ≥80 分）
 * - 待办：/v1/todos 的 meta.total（尚未到期的项目申报截止数）
 */
class HomeViewModel(private val repo: ArticleRepository) : ViewModel() {

    data class DistributionItem(val id: String, val name: String, val count: Int)

    data class UiState(
        val initialLoaded: Boolean = false,
        val loading: Boolean = false,
        val todayCount: Int? = null,
        val highRelevanceCount: Int? = null,
        val pendingCount: Int? = null,
        val todoTotal: Int = 0,
        val todos: List<TodoItem> = emptyList(),
        val todosFailed: Boolean = false,
        val latest: List<ArticleSummary> = emptyList(),
        val latestFailed: Boolean = false,
        val recommendations: List<ArticleSummary> = emptyList(),
        val personalized: Boolean = false,
        val recommendationsFailed: Boolean = false,
        val distribution: List<DistributionItem> = emptyList(),
        val distributionFailed: Boolean = false,
        val totalArticles: Int = 0,
        val refreshedAt: String? = null,
        val error: String? = null,
    )

    private data class Parts(
        val pageOk: Boolean,
        val page: ArticlePage?,
        val recOk: Boolean,
        val rec: RecommendationResult?,
        val todoOk: Boolean,
        val todo: TodoResult?,
        val distOk: Boolean,
        val categories: List<CategoryDef>,
        val stats: List<CategoryStat>,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var inFlight = false
    private var lastAttemptAt = 0L

    /** 是否真正发起了加载（已在途则返回 false，给下拉刷新收指示器用）。 */
    fun load(force: Boolean = false): Boolean {
        if (inFlight) return false
        val now = SystemClock.elapsedRealtime()
        if (!force && _state.value.initialLoaded && lastAttemptAt != 0L && now - lastAttemptAt < LOAD_TTL_MS) {
            return false
        }
        inFlight = true
        viewModelScope.launch {
            var allFailed = false
            try {
                _state.update { it.copy(loading = true) }
                val today = LocalDate.now()
                val todayText = today.toString()
                val windowStart = today.minusDays(6).toString()

                val parts = coroutineScope {
                    val pageD = async { repo.listArticles(ArticleQuery(limit = 100, offset = 0)) }
                    val statsD = async { repo.categoryStats() }
                    val catsD = async { repo.categories() }
                    val recD = async { repo.recommendations(10) }
                    val todoD = async { repo.todos(5) }
                    val pageR = pageD.await()
                    val statsR = statsD.await()
                    val catsR = catsD.await()
                    val recR = recD.await()
                    val todoR = todoD.await()
                    Parts(
                        pageOk = pageR.isSuccess,
                        page = pageR.getOrNull(),
                        recOk = recR.isSuccess,
                        rec = recR.getOrNull(),
                        todoOk = todoR.isSuccess,
                        todo = todoR.getOrNull(),
                        distOk = statsR.isSuccess && catsR.isSuccess,
                        categories = catsR.getOrNull().orEmpty(),
                        stats = statsR.getOrNull().orEmpty(),
                    )
                }

                val failed = mutableListOf<String>()
                if (!parts.pageOk) failed += "公告列表"
                if (!parts.recOk) failed += "推荐"
                if (!parts.todoOk) failed += "待办"
                if (!parts.distOk) failed += "分类分布"
                allFailed = failed.size >= FAILED_BLOCK_COUNT

                val pageItems = parts.page?.items.orEmpty()
                val latestItems = pageItems.take(20)
                val todayCount = if (parts.pageOk) {
                    pageItems.count { dayPart(it.publishedAt) == todayText }
                } else {
                    null
                }
                val highCount = if (parts.pageOk) {
                    pageItems.count { item ->
                        val day = dayPart(item.publishedAt)
                        isYmd(day) && day >= windowStart && day <= todayText &&
                            isHighValue(item.valueScore, item.relevanceScore, item.valueBand)
                    }
                } else {
                    null
                }

                val nameById = parts.categories.associate { it.id to it.name }
                val distribution = if (parts.distOk) {
                    parts.stats
                        .map {
                            DistributionItem(
                                id = it.category,
                                name = nameById[it.category] ?: Categories.name(it.category),
                                count = it.count,
                            )
                        }
                        .sortedByDescending { it.count }
                } else {
                    emptyList()
                }

                val previous = _state.value
                val errorText =
                    when {
                        failed.isEmpty() -> null
                        allFailed -> "数据加载失败：${failed.joinToString("、")}，点击重试"
                        else -> "部分数据加载失败：${failed.joinToString("、")}，点击重试"
                    }
                val refreshedAt =
                    if (failed.isEmpty()) formatClockTime() else previous.refreshedAt
                _state.update {
                    it.copy(
                        initialLoaded = true,
                        loading = false,
                        todayCount = if (parts.pageOk) todayCount else previous.todayCount,
                        highRelevanceCount = if (parts.pageOk) highCount else previous.highRelevanceCount,
                        pendingCount = if (parts.todoOk) parts.todo?.total else previous.pendingCount,
                        todoTotal = if (parts.todoOk) parts.todo?.total ?: 0 else previous.todoTotal,
                        todos = if (parts.todoOk) parts.todo?.items.orEmpty() else previous.todos,
                        todosFailed = !parts.todoOk,
                        latest = if (parts.pageOk) latestItems else previous.latest,
                        latestFailed = !parts.pageOk,
                        recommendations = if (parts.recOk) parts.rec?.items.orEmpty() else previous.recommendations,
                        personalized = if (parts.recOk) parts.rec?.personalized ?: false else previous.personalized,
                        recommendationsFailed = !parts.recOk,
                        distribution = if (parts.distOk) distribution else previous.distribution,
                        distributionFailed = !parts.distOk,
                        totalArticles = if (parts.pageOk) parts.page?.total ?: 0 else previous.totalArticles,
                        refreshedAt = refreshedAt,
                        error = errorText,
                    )
                }
            } finally {
                inFlight = false
                lastAttemptAt = if (allFailed) 0L else SystemClock.elapsedRealtime()
                if (_state.value.loading) _state.update { it.copy(loading = false) }
            }
        }
        return true
    }

    companion object {
        /** 分块数量：公告列表 / 推荐 / 待办 / 分类分布；全部失败时不刷新「更新于」。 */
        private const val LOAD_TTL_MS = 60_000L
        private const val FAILED_BLOCK_COUNT = 4

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { HomeViewModel(container.articleRepository) }
        }
    }
}
