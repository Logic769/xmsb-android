package com.xmsb.app.ui.category

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.SourceStat
import com.xmsb.app.data.repo.ArticleQuery
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.UiPhase
import kotlinx.coroutines.CoroutineScope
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

/** 分类空态错误按钮固定为重试动作，因此文案固定“重试”（401/403 也不显示“返回/重新登录”）。 */
const val CATEGORY_ERROR_RETRY_LABEL = "重试"

/**
 * 分类浏览 VM：保留网页端核心规则——
 * - limit/offset 分页（无 page），loadMore 追加；换筛选/换 tab/换每页条数都从 offset=0 重来
 * - 4 个 tab 映射到 category；筛选面板里选到无 tab 对应的大类时不亮任何 tab（selectedTab = -1）
 * - 自定义区间起止倒置时不发请求，进入 rangeInvalid 状态
 * - 发布单位/行业词表失败只少一组筛选项，不阻塞列表
 */
class CategoryViewModel(
    private val repo: ArticleRepository,
    private val handle: SavedStateHandle? = null,
    private val scopeProvider: (() -> CoroutineScope)? = null,
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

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
        val errorPhase: UiPhase? = null,
        /** 刷新失败但保留旧列表：显式旧数据标记。 */
        val stale: Boolean = false,
        val updatedAt: String? = null,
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
    private var restoredFromSavedState = false

    init {
        val h = handle
        // 以 sort 键存在作为「曾保存过筛选」的标记（空大类/默认筛选也能恢复）
        if (h != null && h.get<String>(KEY_SORT) != null) {
            val savedPageSize = h.get<Int>(KEY_PAGE_SIZE)?.takeIf { it in CategoryFilter.PAGE_SIZES } ?: 10
            _state.value = UiState(
                filter = CategoryFilter(
                    category = h.get<String>(KEY_CATEGORY) ?: "",
                    timeRange = h.get<String>(KEY_TIME_RANGE) ?: "all",
                    customFrom = h.get<String>(KEY_CUSTOM_FROM) ?: "",
                    customTo = h.get<String>(KEY_CUSTOM_TO) ?: "",
                    sources = h.get<ArrayList<String>>(KEY_SOURCES)?.toList() ?: emptyList(),
                    industry = h.get<String>(KEY_INDUSTRY) ?: "",
                    sort = h.get<String>(KEY_SORT) ?: CategoryFilter.SORT_DEFAULT,
                    pageSize = savedPageSize,
                ),
            )
            restoredFromSavedState = true
        }
    }

    private fun persistFilter(filter: CategoryFilter) {
        val h = handle ?: return
        h[KEY_CATEGORY] = filter.category
        h[KEY_TIME_RANGE] = filter.timeRange
        h[KEY_CUSTOM_FROM] = filter.customFrom
        h[KEY_CUSTOM_TO] = filter.customTo
        h[KEY_SOURCES] = ArrayList(filter.sources)
        h[KEY_INDUSTRY] = filter.industry
        h[KEY_SORT] = filter.sort
        h[KEY_PAGE_SIZE] = filter.pageSize
    }

    /** 首次进入时按初始大类初始化（由 Fragment 的 arguments 传入）；旋转/重建只执行一次。 */
    fun ensureInitialized(initialCategory: String?) {
        if (initialized) return
        initialized = true
        if (restoredFromSavedState) {
            // 进程重建后恢复上次筛选与页大小；忽略本次入口参数，避免覆盖用户筛选
            reload()
            return
        }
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
                errorPhase = null,
                stale = false,
                loadMoreError = null,
            )
        }
        persistFilter(_state.value.filter)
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
        scope().launch {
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
        scope().launch {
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
                errorPhase = null,
                stale = false,
                loadMoreError = null,
            )
        }
        persistFilter(newFilter)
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
                    errorPhase = null,
                    stale = false,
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
                errorPhase = null,
                stale = false,
                loadMoreError = null,
                items = if (keepItems) it.items else emptyList(),
                total = if (keepItems) it.total else 0,
                undatedExcluded = if (keepItems) it.undatedExcluded else 0,
            )
        }
        firstJob = scope().launch {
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
                            errorPhase = null,
                            stale = false,
                            updatedAt = clockText(),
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
                            error = UiCopy.errorText(e, "加载公告失败"),
                            errorPhase = UiCopy.phaseOf(e) ?: UiPhase.ERROR,
                            stale = it.items.isNotEmpty(),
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
        moreJob = scope().launch {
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
                        it.copy(
                            loadingMore = false,
                            loadMoreError = UiCopy.errorText(e, "加载失败"),
                        )
                    }
                },
            )
        }
    }

    companion object {
        private const val KEY_CATEGORY = "category_filter_category"
        private const val KEY_TIME_RANGE = "category_filter_time_range"
        private const val KEY_CUSTOM_FROM = "category_filter_custom_from"
        private const val KEY_CUSTOM_TO = "category_filter_custom_to"
        private const val KEY_SOURCES = "category_filter_sources"
        private const val KEY_INDUSTRY = "category_filter_industry"
        private const val KEY_SORT = "category_filter_sort"
        private const val KEY_PAGE_SIZE = "category_filter_page_size"

        private fun clockText(): String =
            java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date())

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                CategoryViewModel(container.articleRepository, handle = createSavedStateHandle())
            }
        }
    }
}
