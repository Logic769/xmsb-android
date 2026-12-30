package com.xmsb.app.ui.category

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.SourceStat
import com.xmsb.app.data.repo.ArticleQuery
import com.xmsb.app.data.repo.ArticleRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.joda.time.LocalDate

/** 分类筛选状态（对齐网页端 CategoryView 的 PageState；empty category = 全部）。 */
data class CategoryFilter(
    val category: String = "",
    val timeRange: String = "all",
    val customFrom: String = "",
    val customTo: String = "",
    val sources: List<String> = emptyList(),
    val industry: String = "",
    val sort: String = "published_desc",
    val pageSize: Int = 10,
) {
    /** 是否处于筛选条件（不含排序与每页条数；与网页端 hasFilters 一致）。 */
    val hasFilters: Boolean
        get() = category.isNotEmpty() || timeRange != "all" || sources.isNotEmpty() || industry.isNotEmpty()

    companion object {
        val SORT_OPTIONS: List<Pair<String, String>> = listOf(
            "published_desc" to "发布时间 ↓",
            "published_asc" to "发布时间 ↑",
            "value_score_desc" to "价值 ↓",
            "value_score_asc" to "价值 ↑",
        )
        const val SORT_DEFAULT = "published_desc"
        val PAGE_SIZES: List<Int> = listOf(10, 20, 50)
    }
}

/** 快捷范围/自定义起止 → 后端 YYYY-MM-DD（近 N 天 = 含今天的 N 个自然日）。 */
fun resolveRange(filter: CategoryFilter, today: LocalDate = LocalDate.now()): Pair<String, String> =
    when (filter.timeRange) {
        "7d" -> today.minusDays(6).toString() to today.toString()
        "30d" -> today.minusDays(29).toString() to today.toString()
        "custom" -> filter.customFrom.trim() to filter.customTo.trim()
        else -> "" to ""
    }

fun isRangeInverted(from: String, to: String): Boolean =
    from.isNotEmpty() && to.isNotEmpty() && from > to

/**
 * 分类浏览 VM：保留网页端核心规则——
 * - limit/offset 分页（无 page），loadMore 追加；换筛选/换 tab/换每页条数都从 offset=0 重来
 * - 4 个 tab 映射到 category；筛选面板里选到无 tab 对应的大类时不亮任何 tab（selectedTab = -1）
 * - 自定义区间起止倒置时不发请求，进入 rangeInvalid 状态
 * - 发布单位/行业词表失败只少一组筛选项，不阻塞列表
 */
class CategoryViewModel(private val repo: ArticleRepository) : ViewModel() {

    data class UiState(
        val filter: CategoryFilter = CategoryFilter(),
        val items: List<ArticleSummary> = emptyList(),
        val total: Int = 0,
        val undatedExcluded: Int = 0,
        val loading: Boolean = false,
        val refreshing: Boolean = false,
        val loadingMore: Boolean = false,
        val loadedOnce: Boolean = false,
        val rangeInvalid: Boolean = false,
        val error: String? = null,
        val loadMoreError: String? = null,
        val sources: List<SourceStat> = emptyList(),
        val sourcesError: String? = null,
        val industries: List<IndustryDef> = emptyList(),
        val industriesError: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var requestSeq = 0
    private var firstJob: Job? = null
    private var moreJob: Job? = null
    private var taxonomyStarted = false
    private var initialized = false

    /** 首次进入时按初始大类初始化（由 Fragment 的 arguments 传入）；旋转/重建只执行一次。 */
    fun ensureInitialized(initialCategory: String?) {
        if (initialized) return
        initialized = true
        if (initialCategory.isNullOrEmpty()) {
            ensureLoaded()
        } else {
            navigateTo(initialCategory)
        }
    }

    /**
     * 从首页/统计卡/分类分布跳转：重置全部筛选（时间/发布单位/行业/排序恢复默认），
     * 只保留目标大类与当前每页条数，并强制重新加载。对齐网页端链接 /category 与 /category?cat=。
     */
    fun navigateTo(category: String?) {
        val target = category ?: ""
        firstJob?.cancel()
        moreJob?.cancel()
        _state.update {
            it.copy(
                filter = CategoryFilter(category = target, pageSize = it.filter.pageSize),
                items = emptyList(),
                total = 0,
                undatedExcluded = 0,
                loadedOnce = false,
                loading = false,
                refreshing = false,
                loadingMore = false,
                rangeInvalid = false,
                error = null,
                loadMoreError = null,
            )
        }
        reload()
    }

    fun ensureLoaded() {
        val s = _state.value
        if (!s.loadedOnce && !s.loading && !s.refreshing && firstJob?.isActive != true) {
            reload()
        }
    }

    fun loadTaxonomy() {
        if (taxonomyStarted) return
        taxonomyStarted = true
        viewModelScope.launch {
            repo.sources().fold(
                onSuccess = { list ->
                    _state.update { it.copy(sources = list, sourcesError = null) }
                },
                onFailure = {
                    _state.update {
                        it.copy(sourcesError = "发布单位加载失败，其他筛选不受影响")
                    }
                },
            )
        }
        viewModelScope.launch {
            repo.industries().fold(
                onSuccess = { list ->
                    _state.update { it.copy(industries = list, industriesError = null) }
                },
                onFailure = {
                    _state.update {
                        it.copy(industriesError = "行业领域加载失败，其他筛选不受影响")
                    }
                },
            )
        }
    }

    fun setCategory(category: String) {
        val f = _state.value.filter
        if (f.category == category) return
        applyFilter(f.copy(category = category))
    }

    fun applyFilter(newFilter: CategoryFilter) {
        if (newFilter == _state.value.filter) {
            // 筛选没变时，「重新加载 / 重置」也允许触发一次重试
            if (_state.value.error != null || (_state.value.items.isEmpty() && _state.value.loadedOnce)) {
                reload()
            }
            return
        }
        firstJob?.cancel()
        moreJob?.cancel()
        _state.update {
            it.copy(
                filter = newFilter,
                items = emptyList(),
                total = 0,
                undatedExcluded = 0,
                loadedOnce = false,
                loading = false,
                refreshing = false,
                loadingMore = false,
                rangeInvalid = false,
                error = null,
                loadMoreError = null,
            )
        }
        reload()
    }

    fun resetFilters() {
        applyFilter(CategoryFilter(pageSize = _state.value.filter.pageSize))
    }

    fun refresh() {
        reload(showRefreshing = true)
    }

    fun retry() {
        reload()
    }

    fun reload(showRefreshing: Boolean = false) {
        firstJob?.cancel()
        moreJob?.cancel()
        val f = _state.value.filter
        val (from, to) = resolveRange(f)
        val seq = ++requestSeq
        if (isRangeInverted(from, to)) {
            _state.update {
                it.copy(
                    items = emptyList(),
                    total = 0,
                    undatedExcluded = 0,
                    loading = false,
                    refreshing = false,
                    loadingMore = false,
                    loadMoreError = null,
                    error = null,
                    rangeInvalid = true,
                    loadedOnce = true,
                )
            }
            return
        }
        val keepItems = showRefreshing && _state.value.items.isNotEmpty()
        _state.update {
            it.copy(
                loading = !keepItems,
                refreshing = showRefreshing,
                loadingMore = false,
                rangeInvalid = false,
                error = null,
                loadMoreError = null,
                items = if (keepItems) it.items else emptyList(),
                total = if (keepItems) it.total else 0,
                undatedExcluded = if (keepItems) it.undatedExcluded else 0,
            )
        }
        firstJob = viewModelScope.launch {
            val result = repo.listArticles(
                ArticleQuery(
                    category = f.category.ifBlank { null },
                    sources = f.sources,
                    industry = f.industry.ifBlank { null },
                    publishedFrom = from.ifBlank { null },
                    publishedTo = to.ifBlank { null },
                    sort = f.sort,
                    limit = f.pageSize,
                    offset = 0,
                ),
            )
            if (seq != requestSeq) return@launch
            result.fold(
                onSuccess = { page ->
                    _state.update {
                        it.copy(
                            items = page.items,
                            total = page.total,
                            undatedExcluded = page.undatedExcluded,
                            loading = false,
                            refreshing = false,
                            loadingMore = false,
                            loadedOnce = true,
                            error = null,
                            loadMoreError = null,
                        )
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            loadingMore = false,
                            loadedOnce = true,
                            error = e.message ?: "加载公告失败",
                        )
                    }
                },
            )
        }
    }

    /** offset = 当前已加载条数；fromUser = true 时允许从失败 footer 重试。 */
    fun loadMore(fromUser: Boolean = false) {
        val s = _state.value
        if (s.loading || s.loadingMore || s.refreshing || s.rangeInvalid) return
        if (s.items.isEmpty() || s.items.size >= s.total) return
        if (s.loadMoreError != null && !fromUser) return
        val f = s.filter
        val (from, to) = resolveRange(f)
        if (isRangeInverted(from, to)) return
        val seq = requestSeq
        val offset = s.items.size
        _state.update { it.copy(loadingMore = true, loadMoreError = null) }
        moreJob = viewModelScope.launch {
            val result = repo.listArticles(
                ArticleQuery(
                    category = f.category.ifBlank { null },
                    sources = f.sources,
                    industry = f.industry.ifBlank { null },
                    publishedFrom = from.ifBlank { null },
                    publishedTo = to.ifBlank { null },
                    sort = f.sort,
                    limit = f.pageSize,
                    offset = offset,
                ),
            )
            if (seq != requestSeq) return@launch
            result.fold(
                onSuccess = { page ->
                    _state.update { cur ->
                        val seen = cur.items.mapTo(HashSet()) { it.articleId }
                        val appended = page.items.filter { it.articleId !in seen }
                        // 空页/全是重复项但 total 仍更大：说明后端分页没有进展，直接结束，
                        // 否则 footer 永远停在“点击加载更多”，滚动会反复请求同一 offset。
                        val nextTotal = if (appended.isEmpty() && cur.items.size < page.total) {
                            cur.items.size
                        } else {
                            page.total
                        }
                        cur.copy(
                            items = cur.items + appended,
                            total = nextTotal,
                            undatedExcluded = page.undatedExcluded,
                            loadingMore = false,
                            loadMoreError = null,
                        )
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(loadingMore = false, loadMoreError = e.message ?: "加载失败")
                    }
                },
            )
        }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { CategoryViewModel(container.articleRepository) }
        }
    }
}
