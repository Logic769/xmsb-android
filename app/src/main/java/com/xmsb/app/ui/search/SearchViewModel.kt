package com.xmsb.app.ui.search

import android.os.SystemClock
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.constants.Categories
import com.xmsb.app.constants.SourceNames
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.PageScopes
import com.xmsb.app.data.model.normalizeTotalScope
import com.xmsb.app.data.model.pageCountForScope
import com.xmsb.app.data.model.SearchItem
import com.xmsb.app.data.model.SearchPayload
import com.xmsb.app.data.model.SourceStat
import com.xmsb.app.data.model.TagDef
import com.xmsb.app.data.repo.ArticleQuery
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.data.repo.buildSearchQuery
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.category.CategoryFilter
import com.xmsb.app.ui.category.isRangeInverted
import com.xmsb.app.ui.category.resolveRange
import com.xmsb.app.util.isHighValue
import kotlinx.coroutines.Job
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/** 检索结果卡片（检索模式来自 SearchItem，浏览模式来自 ArticleSummary）。 */
data class SearchCard(
    val articleId: String,
    val title: String,
    val source: String?,
    val url: String = "",
    val publishedAt: String?,
    val publishedAtUtc: String?,
    val category: String?,
    val industry: String?,
    /** 高价值时作 AI 摘要展示 */
    val relevanceReason: String?,
    /** 命中词（标题高亮用） */
    val matchedTerms: List<String>,
    /** v2 价值分（优先）；缺失时回退 relevanceScore */
    val valueScore: Double? = null,
    val valueBand: String? = null,
    val relevanceScore: Double? = null,
    /** semantic / keyword / keyword_complement（补集项不得当作语义命中）。 */
    val retrieval: String? = null,
)

private fun SearchItem.toCard(): SearchCard = SearchCard(
    articleId = articleId,
    title = title,
    source = source,
    url = url.orEmpty(),
    publishedAt = publishedAt,
    publishedAtUtc = publishedAtUtc,
    category = category,
    industry = industry,
    relevanceReason = relevanceReason,
    matchedTerms = relevance.matchedTerms,
    valueScore = valueScore,
    valueBand = valueBand,
    relevanceScore = relevanceScore,
    retrieval = retrieval,
)

private fun ArticleSummary.toCard(): SearchCard = SearchCard(
    articleId = articleId,
    title = title,
    source = source,
    url = url.orEmpty(),
    publishedAt = publishedAt,
    publishedAtUtc = publishedAtUtc,
    category = category,
    industry = industry,
    relevanceReason = relevanceReason,
    matchedTerms = emptyList(),
    valueScore = valueScore,
    valueBand = valueBand,
    relevanceScore = relevanceScore,
)

/**
 * 信息检索（对齐 insight-web SearchView）：
 * - 有关键词：GET /v1/search?q=…&per_category=100（类内排序由后端决定，本地按 pageSize 分页）
 * - 无关键词且只选一个大类：GET /v1/articles?category=（服务端 limit/offset 分页）
 * - 无关键词且多选大类：浏览模式一次只看一个大类，收敛为最后一次点选 / 第一个并给提示
 * - 自定义时间倒置：不发请求，状态行提示「时间范围无效」
 * - 词表（tags / sources / industries）失败不阻塞检索
 */
class SearchViewModel(
    private val repo: ArticleRepository,
    private val prefs: Prefs,
    private val json: Json,
    private val handle: SavedStateHandle? = null,
    private val scopeProvider: (() -> CoroutineScope)? = null,
    private val elapsedClock: () -> Long = { SystemClock.elapsedRealtime() },
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    data class UiState(
        val keyword: String = "",
        val submitted: String = "",
        val selectedCategories: List<String> = emptyList(),
        val categoryHint: String = "",
        val tags: List<TagDef> = emptyList(),
        val sources: List<SourceStat> = emptyList(),
        val selectedSources: List<String> = emptyList(),
        /** 发布单位默认只展示前几个，避免 60+ 个胶囊把面板和结果推得太远 */
        val sourcesExpanded: Boolean = false,
        val industries: List<IndustryDef> = emptyList(),
        val selectedIndustry: String = "",
        val timeRange: String = "all",
        val customFrom: String = "",
        val customTo: String = "",
        val sort: String = SORT_RELEVANCE,
        val highRelevanceOnly: Boolean = false,
        val advOpen: Boolean = false,
        val history: List<String> = emptyList(),
        // 检索模式（关键词）
        val payload: SearchPayload? = null,
        /** groups[].items 展平后的全部卡片（未按高价值过滤） */
        val searchCards: List<SearchCard> = emptyList(),
        val elapsedMs: Long? = null,
        // 浏览模式（无关键词 + 单个大类，服务端分页）
        val browseCards: List<SearchCard> = emptyList(),
        val browseTotal: Int = 0,
        /** GET /v1/articles meta.total_scope；仅显式 exact 为精确总数。 */
        val browseTotalScope: String? = null,
        val browseHasMore: Boolean? = null,
        val browseUndated: Int = 0,
        // 通用
        val page: Int = 1,
        val pageSize: Int = 10,
        val loading: Boolean = false,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(
        UiState(history = prefs.readSearchHistory(json)),
    )
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var requestSeq = 0
    private var requestJob: Job? = null

    init {
        loadTaxonomy()
        restoreFromHandle()
    }

    private fun loadTaxonomy() {
        scope().launch {
            repo.tags().onSuccess { list -> _state.update { it.copy(tags = list) } }
        }
        scope().launch {
            repo.sources().onSuccess { list -> _state.update { it.copy(sources = list) } }
        }
        scope().launch {
            repo.industries().onSuccess { list -> _state.update { it.copy(industries = list) } }
        }
    }

    /** 进程死亡/旋转恢复筛选与页码；首次进入 handle 为空时不触发请求。 */
    private fun restoreFromHandle() {
        val h = handle ?: return
        if (!h.contains("s_submitted")) return
        val submitted = h.get<String>("s_submitted").orEmpty()
        val cats = h.get<ArrayList<String>>("s_cats")?.toList() ?: emptyList()
        val sources = h.get<ArrayList<String>>("s_sources")?.toList() ?: emptyList()
        val timeRange = h.get<String>("s_time_range")
            ?.takeIf { t -> TIME_RANGES.any { it.first == t } } ?: "all"
        val sort = h.get<String>("s_sort")
            ?.takeIf { s -> SORT_OPTIONS.any { it.first == s } } ?: SORT_RELEVANCE
        val pageSize = h.get<Int>("s_page_size")?.takeIf { it in PAGE_SIZES } ?: 10
        val page = (h.get<Int>("s_page") ?: 1).coerceAtLeast(1)
        val high = if (submitted.isEmpty()) false else h.get<Boolean>("s_high") ?: false
        val hint = if (submitted.isEmpty() && cats.size == 1) browseHint(cats.first()) else ""
        _state.update {
            it.copy(
                keyword = h.get<String>("s_keyword") ?: submitted,
                submitted = submitted,
                selectedCategories = cats,
                categoryHint = hint,
                selectedSources = sources,
                sourcesExpanded = h.get<Boolean>("s_sources_expanded") ?: false,
                selectedIndustry = h.get<String>("s_industry").orEmpty(),
                timeRange = timeRange,
                customFrom = if (timeRange == "custom") h.get<String>("s_from").orEmpty() else "",
                customTo = if (timeRange == "custom") h.get<String>("s_to").orEmpty() else "",
                sort = sort,
                highRelevanceOnly = high,
                page = page,
                pageSize = pageSize,
            )
        }
        val restored = _state.value
        persistToHandle(restored)
        if (submitted.isNotEmpty() || browseCategory(restored).isNotEmpty()) run()
    }

    private fun persistToHandle(s: UiState) {
        val h = handle ?: return
        h["s_keyword"] = s.keyword
        h["s_submitted"] = s.submitted
        h["s_cats"] = ArrayList(s.selectedCategories)
        h["s_sources"] = ArrayList(s.selectedSources)
        h["s_sources_expanded"] = s.sourcesExpanded
        h["s_industry"] = s.selectedIndustry
        h["s_time_range"] = s.timeRange
        h["s_from"] = s.customFrom
        h["s_to"] = s.customTo
        h["s_sort"] = s.sort
        h["s_high"] = s.highRelevanceOnly
        h["s_page"] = s.page
        h["s_page_size"] = s.pageSize
    }

    // ---------------- 输入 / 提交 ----------------

    fun setAdvOpen(open: Boolean) {
        _state.update { it.copy(advOpen = open) }
    }

    /**
     * 提交检索。input = 输入框当前文本（为空时用状态里的 keyword）。
     * 输入过程不逐字写状态，避免每次按键都触发整页渲染。
     */
    fun submit(input: String? = null) {
        val q = (input ?: _state.value.keyword).trim()
        _state.update { cur ->
            var cats = cur.selectedCategories
            var hint: String
            if (q.isEmpty()) {
                if (cats.size > 1) {
                    cats = listOf(cats[0])
                    hint = browseHint(cats[0])
                } else {
                    hint = ""
                }
            } else {
                hint = ""
            }
            cur.copy(
                keyword = q,
                submitted = q,
                selectedCategories = cats,
                categoryHint = hint,
                highRelevanceOnly = if (q.isEmpty()) false else cur.highRelevanceOnly,
                page = 1,
            )
        }
        persistToHandle(_state.value)
        run()
    }

    /**
     * 由 IT之家风格搜索页提交新关键词：先清掉上一次留在结果页上的分类/高级筛选/排序/页大小，
     * 再以干净的「关键词相关度优先」检索（避免在搜索页直接搜词却套用旧筛选，如上一轮选的「项目申报」大类）。
     */
    fun submitFresh(word: String) {
        val q = word.trim()
        if (q.isEmpty()) return
        _state.update { cur ->
            cur.copy(
                keyword = q,
                submitted = q,
                selectedCategories = emptyList(),
                categoryHint = "",
                selectedSources = emptyList(),
                sourcesExpanded = false,
                selectedIndustry = "",
                timeRange = "all",
                customFrom = "",
                customTo = "",
                sort = SORT_RELEVANCE,
                highRelevanceOnly = false,
                advOpen = false,
                page = 1,
                pageSize = 10,
                payload = null,
                searchCards = emptyList(),
                elapsedMs = null,
                browseCards = emptyList(),
                browseTotal = 0,
                    browseTotalScope = null,
                    browseHasMore = null,
                browseUndated = 0,
                error = null,
            )
        }
        persistToHandle(_state.value)
        run()
    }

    fun searchHot(word: String) {
        submit(word)
    }

    /** 清空关键词并回到闲置态（保留分类，若多选则收敛为一个并给提示）。 */
    fun clear() {
        _state.update { cur ->
            val cats = cur.selectedCategories
            val nextCats: List<String>
            var hint = ""
            if (cats.size > 1) {
                nextCats = listOf(cats[0])
                hint = browseHint(cats[0])
            } else {
                nextCats = cats
            }
            cur.copy(
                keyword = "",
                submitted = "",
                selectedCategories = nextCats,
                categoryHint = hint,
                highRelevanceOnly = false,
                payload = null,
                searchCards = emptyList(),
                elapsedMs = null,
                browseCards = emptyList(),
                browseTotal = 0,
                    browseTotalScope = null,
                    browseHasMore = null,
                browseUndated = 0,
                loading = false,
                error = null,
                page = 1,
            )
        }
        persistToHandle(_state.value)
        run()
    }

    /**
     * 面板里实际展示的发布单位：折叠时只取前 COLLAPSED_SOURCES 个，
     * 但已选中的单位始终保留（否则用户看不到自己选了什么 / 无法取消）。
     */
    fun visibleSources(s: UiState): List<SourceStat> {
        if (s.sourcesExpanded || s.sources.size <= COLLAPSED_SOURCES) return s.sources
        val head = s.sources.take(COLLAPSED_SOURCES)
        if (s.selectedSources.isEmpty()) return head
        val headTokens = head.mapTo(HashSet()) { it.filterValue }
        val extraSelected = s.sources.filter {
            it.filterValue in s.selectedSources && it.filterValue !in headTokens
        }
        return head + extraSelected
    }

    fun hasMoreSources(s: UiState): Boolean = s.sources.size > COLLAPSED_SOURCES

    fun resetFilters() {
        _state.update {
            it.copy(
                selectedCategories = emptyList(),
                selectedSources = emptyList(),
                selectedIndustry = "",
                timeRange = "all",
                customFrom = "",
                customTo = "",
                sort = SORT_RELEVANCE,
                highRelevanceOnly = false,
                sourcesExpanded = false,
                categoryHint = "",
                page = 1,
            )
        }
        persistToHandle(_state.value)
        run()
    }

    fun retry() {
        run()
    }

    /**
     * 底部筛选面板「确定」：一次性应用草稿，只发一次请求。
 * 规则与面板逐项按钮一致：无关键词收敛单分类、高价值禁用、浏览模式排序降级。
     */
    fun applyFilters(
        categories: List<String>,
        sourcesExpanded: Boolean,
        sources: List<String>,
        industry: String,
        timeRange: String,
        customFrom: String,
        customTo: String,
        sort: String,
        highRelevanceOnly: Boolean,
    ) {
        val cur = _state.value
        var nextCats = categories.distinct()
        var hint = ""
        if (cur.submitted.isEmpty()) {
            if (nextCats.size > 1) nextCats = listOf(nextCats.first())
            if (nextCats.size == 1) hint = browseHint(nextCats.first())
        }
        val nextHigh = if (cur.submitted.isEmpty()) false else highRelevanceOnly
        // 自定义时间但起止均为空：规范化为全部时间，避免红点/摘要与实际请求不一致
        val nextRange = if (timeRange == "custom" &&
            customFrom.trim().isEmpty() && customTo.trim().isEmpty()
        ) {
            "all"
        } else {
            timeRange
        }
        val nextFrom = if (nextRange == "custom") customFrom else ""
        val nextTo = if (nextRange == "custom") customTo else ""
        val nextSort = if (cur.submitted.isEmpty() && nextCats.size == 1 && sort == SORT_RELEVANCE) {
            SORT_PUBLISHED_DESC
        } else {
            sort
        }
        val nextSources = sources.distinct()
        val filtersSame = cur.selectedCategories == nextCats &&
            cur.categoryHint == hint &&
            cur.selectedSources == nextSources &&
            cur.selectedIndustry == industry &&
            cur.timeRange == nextRange &&
            cur.customFrom == nextFrom &&
            cur.customTo == nextTo &&
            cur.sort == nextSort &&
            cur.highRelevanceOnly == nextHigh
        if (filtersSame) {
            // 仅展开/收起发布单位不触发检索请求
            if (cur.sourcesExpanded != sourcesExpanded) {
                _state.update { it.copy(sourcesExpanded = sourcesExpanded) }
            }
            return
        }
        _state.update {
            it.copy(
                selectedCategories = nextCats,
                categoryHint = hint,
                selectedSources = nextSources,
                sourcesExpanded = sourcesExpanded,
                selectedIndustry = industry,
                timeRange = nextRange,
                customFrom = nextFrom,
                customTo = nextTo,
                sort = nextSort,
                highRelevanceOnly = nextHigh,
                page = 1,
                error = null,
            )
        }
        persistToHandle(_state.value)
        run()
    }

    // ---------------- 分页 ----------------

    fun changePage(next: Int) {
        val cur = _state.value
        val last = totalPages(cur)
        val target = next.coerceIn(1, last)
        if (target == cur.page) return
        if (browseCategory(cur).isNotEmpty()) {
            // 浏览模式是服务端分页：page 与 loading 在同一次 update 里翻转，
            // 避免界面先看到「新页码 + loading=false」的中间态而提前触发翻页后的滚动
            _state.update { it.copy(page = target, loading = true, error = null) }
            persistToHandle(_state.value)
            run()
        } else {
            // 检索模式数据已在本地，只切页
            _state.update { it.copy(page = target) }
            persistToHandle(_state.value)
        }
    }

    fun changePageSize(size: Int) {
        if (size !in PAGE_SIZES) return
        val cur = _state.value
        _state.update { it.copy(pageSize = size, page = 1) }
        persistToHandle(_state.value)
        if (browseCategory(cur).isNotEmpty()) run()
    }

    // ---------------- 历史搜索 ----------------

    fun clearHistory() {
        prefs.writeSearchHistory(emptyList(), json)
        _state.update { it.copy(history = emptyList()) }
    }

    /** 搜索页可能清空/改写了历史：重新显示结果页时从 Prefs 同步一次。 */
    fun reloadHistory() {
        val hist = prefs.readSearchHistory(json)
        _state.update { if (it.history == hist) it else it.copy(history = hist) }
    }

    private fun rememberSearch(word: String): List<String> {
        // 以 Prefs 为准：搜索页可能已清空历史，不能用本 VM 里可能过期的 state.history 当底
        val base = prefs.readSearchHistory(json)
        val next = (listOf(word) + base.filter { it != word }).take(MAX_HISTORY)
        prefs.writeSearchHistory(next, json)
        return next
    }

    // ---------------- 请求 ----------------

    fun run() {
        requestJob?.cancel()
        requestSeq++
        val seq = requestSeq
        val st = _state.value
        val (from, to) = activeRange(st)
        if (isRangeInverted(from, to)) {
            _state.update {
                it.copy(
                    loading = false,
                    error = null,
                    payload = null,
                    searchCards = emptyList(),
                    elapsedMs = null,
                    browseCards = emptyList(),
                    browseTotal = 0,
                    browseTotalScope = null,
                    browseHasMore = null,
                    browseUndated = 0,
                )
            }
            return
        }
        val keywordMode = st.submitted.isNotEmpty()
        val browse = browseCategory(st)
        if (!keywordMode && browse.isEmpty()) {
            _state.update {
                it.copy(
                    loading = false,
                    error = null,
                    payload = null,
                    searchCards = emptyList(),
                    elapsedMs = null,
                    browseCards = emptyList(),
                    browseTotal = 0,
                    browseTotalScope = null,
                    browseHasMore = null,
                    browseUndated = 0,
                )
            }
            return
        }
        _state.update { it.copy(loading = true, error = null) }
        requestJob = scope().launch {
            if (keywordMode) {
                val started = elapsedClock()
                val result = repo.search(
                    buildSearchQuery(
                        q = st.submitted,
                        categories = st.selectedCategories,
                        sources = st.selectedSources,
                        industries = listOfNotNull(st.selectedIndustry.takeIf { it.isNotBlank() }),
                        publishedFrom = from.ifBlank { null },
                        publishedTo = to.ifBlank { null },
                        highValueOnly = st.highRelevanceOnly,
                        sort = effectiveSort(st),
                        perCategory = 100,
                        includeBody = false,
                    ),
                )
                if (seq != requestSeq) return@launch
                result.fold(
                    onSuccess = { payload ->
                        val elapsed = elapsedClock() - started
                        val history = rememberSearch(st.submitted)
                        val cards = payload.groups.flatMap { it.items }.map { it.toCard() }
                        val visibleCount = if (st.highRelevanceOnly) {
                            cards.count { isHighValue(it.valueScore, it.relevanceScore, it.valueBand) }
                        } else {
                            cards.size
                        }
                        val lastPage = maxOf(1, (visibleCount + st.pageSize - 1) / st.pageSize)
                        _state.update { cur ->
                            cur.copy(
                                loading = false,
                                error = null,
                                payload = payload,
                                searchCards = cards,
                                elapsedMs = elapsed,
                                history = history,
                                // 页码越界（筛选后条数变少）回到最后一页，不重新请求
                                page = cur.page.coerceAtMost(lastPage),
                                browseCards = emptyList(),
                                browseTotal = 0,
                    browseTotalScope = null,
                    browseHasMore = null,
                                browseUndated = 0,
                            )
                        }
                        persistToHandle(_state.value)
                    },
                    onFailure = { e ->
                        // 失败时清掉上一次的结果，避免「检索失败」下面还挂着旧卡片
                        _state.update {
                            it.copy(
                                loading = false,
                                error = UiCopy.errorText(e, "检索失败，请稍后再试"),
                                payload = null,
                                searchCards = emptyList(),
                                elapsedMs = null,
                                browseCards = emptyList(),
                                browseTotal = 0,
                    browseTotalScope = null,
                    browseHasMore = null,
                                browseUndated = 0,
                            )
                        }
                    },
                )
            } else {
                val result = repo.listArticles(
                    ArticleQuery(
                        category = browse,
                        sources = st.selectedSources,
                        industry = st.selectedIndustry.ifBlank { null },
                        publishedFrom = from.ifBlank { null },
                        publishedTo = to.ifBlank { null },
                        sort = effectiveSort(st),
                        limit = st.pageSize,
                        offset = (st.page - 1) * st.pageSize,
                    ),
                )
                if (seq != requestSeq) return@launch
                result.fold(
                    onSuccess = { pageResult ->
                        val hasMore = pageResult.hasMore ?: pageResult.effectiveHasMore()
                        val baseLast = maxOf(1, (pageResult.total + st.pageSize - 1) / st.pageSize)
                        val exact = normalizeTotalScope(pageResult.totalScope) == PageScopes.EXACT
                        // 非 exact：total 只是下界；已返回条目的当前页不因下界 total 被回退，空页越界才回退
                        val lastPage = when {
                            exact -> baseLast
                            pageResult.items.isEmpty() && st.page > baseLast -> baseLast
                            else -> pageCountForScope(
                                pageResult.total,
                                st.pageSize,
                                pageResult.totalScope,
                                hasMore,
                                st.page,
                            )
                        }
                        if (st.page > lastPage) {
                            // 服务端分页越界：回到最后一页重取
                            _state.update { it.copy(page = lastPage) }
                            run()
                            return@launch
                        }
                        _state.update {
                            it.copy(
                                loading = false,
                                error = null,
                                browseCards = pageResult.items.map { card -> card.toCard() },
                                browseTotal = pageResult.total,
                                browseTotalScope = pageResult.totalScope,
                                browseHasMore = hasMore,
                                browseUndated = pageResult.undatedExcluded,
                                payload = null,
                                searchCards = emptyList(),
                                elapsedMs = null,
                            )
                        }
                    },
                    onFailure = { e ->
                        _state.update {
                            it.copy(
                                loading = false,
                                error = UiCopy.errorText(e, "检索失败，请稍后再试"),
                                payload = null,
                                searchCards = emptyList(),
                                elapsedMs = null,
                                browseCards = emptyList(),
                                browseTotal = 0,
                    browseTotalScope = null,
                    browseHasMore = null,
                                browseUndated = 0,
                            )
                        }
                    },
                )
            }
        }
    }

    // ---------------- 派生状态（纯函数，供界面渲染 / 子代理审核） ----------------

    /** 无关键词且恰好选了一个大类时进入浏览模式（服务端分页）。 */
    fun browseCategory(s: UiState): String =
        if (s.submitted.isEmpty() && s.selectedCategories.size == 1) s.selectedCategories[0] else ""

    fun activeRange(s: UiState): Pair<String, String> = resolveRange(
        CategoryFilter(timeRange = s.timeRange, customFrom = s.customFrom, customTo = s.customTo),
    )

    fun rangeInvalid(s: UiState): Boolean {
        val (from, to) = activeRange(s)
        return isRangeInverted(from, to)
    }

    /** 浏览模式没有「关键词相关度优先」排序，降级为最新发布；展示与实际必须一致。 */
    fun effectiveSort(s: UiState): String =
        if (browseCategory(s).isNotEmpty()) {
            if (s.sort == SORT_PUBLISHED_ASC) SORT_PUBLISHED_ASC else SORT_PUBLISHED_DESC
        } else {
            s.sort
        }

    fun visibleSearchCards(s: UiState): List<SearchCard> =
        if (s.highRelevanceOnly) {
            s.searchCards.filter { isHighValue(it.valueScore, it.relevanceScore, it.valueBand) }
        } else {
            s.searchCards
        }

    /** 当前页要展示的卡片。 */
    fun pageCards(s: UiState): List<SearchCard> {
        if (browseCategory(s).isNotEmpty()) return s.browseCards
        val all = visibleSearchCards(s)
        val start = (s.page - 1) * s.pageSize
        if (start < 0 || start >= all.size) return emptyList()
        return all.subList(start, minOf(start + s.pageSize, all.size))
    }

    fun totalCount(s: UiState): Int =
        if (browseCategory(s).isNotEmpty()) s.browseTotal else (s.payload?.total ?: 0)

    /** 服务端返回的检索模式：keyword / semantic / hybrid（旧响应缺失 mode 时按是否带 semantic 块推断）。 */
    fun searchMode(s: UiState): String {
        val p = s.payload ?: return ""
        val mode = p.mode?.trim()?.lowercase().orEmpty()
        if (mode in SEARCH_MODES) return mode
        return if (p.semantic != null) "semantic" else "keyword"
    }

    fun isSemanticFallback(s: UiState): Boolean {
        val p = s.payload ?: return false
        return p.semanticStatus?.trim()?.lowercase() == "fallback" ||
            !p.fallbackReason.isNullOrBlank() ||
            !p.semantic?.fallbackReason.isNullOrBlank()
    }

    fun modeLabel(s: UiState): String = when (searchMode(s)) {
        "semantic" -> if (isSemanticFallback(s)) "语义检索（已回退关键词）" else "语义检索"
        "hybrid" -> if (isSemanticFallback(s)) "混合检索（已回退关键词）" else "混合检索"
        "keyword" -> if (isSemanticFallback(s)) "关键词检索（语义不可用，已回退）" else "关键词检索"
        else -> ""
    }

    /** 回退是可用结果而非失败：只展示服务端 user-safe 文案，不透出异常类型/堆栈/provider。 */
    fun fallbackNotice(s: UiState): String {
        if (!isSemanticFallback(s)) return ""
        val p = s.payload
        return p?.fallbackMessage?.takeIf { it.isNotBlank() }
            ?: p?.semantic?.fallbackMessage?.takeIf { it.isNotBlank() }
            ?: "语义检索暂不可用，已使用关键词检索"
    }

    /** 语义索引覆盖提示（index_state=updating/empty）；旧服务无 coverage 时不展示。 */
    fun embeddingNotice(s: UiState): String {
        val cov = s.payload?.embeddingCoverage ?: return ""
        return when (cov.indexState?.trim()?.lowercase()) {
            "updating" -> {
                val missing = cov.missing ?: 0
                if (missing > 0) "语义索引更新中（$missing 篇尚无向量）" else "语义索引更新中"
            }
            "empty" -> "语义索引暂不可用（暂无已建立索引的文章）"
            else -> ""
        }
    }

    /** 语义/补集来源提示：补集项标为关键词补集，不当成语义命中。 */
    fun retrievalNotice(s: UiState): String {
        val cards = s.searchCards
        if (cards.isEmpty()) return ""
        val complement = cards.count { it.retrieval == "keyword_complement" }
        if (complement <= 0) return ""
        return "含 $complement 条关键词补集结果（非语义命中）"
    }

    /** 按 mode 的候选上限：keyword 为全局 2000 条候选；semantic/hybrid 为每类候选上限（无全局 2000 截断）。 */
    fun candidateLimit(s: UiState): Int? {
        val p = s.payload ?: return null
        p.candidateLimit?.let { if (it > 0) return it }
        return if (searchMode(s) == "keyword") KEYWORD_CANDIDATE_LIMIT else null
    }

    /** 任一模式截断（或契约 total_scope 非 exact）时 total 只是下界，不能显示无限定“共 N 条”。 */
    fun totalIsLowerBound(s: UiState): Boolean {
        val p = s.payload ?: return false
        val scope = normalizeTotalScope(p.totalScope)
        val truncated = p.truncated ||
            p.semanticCandidatesTruncated == true ||
            p.semantic?.candidatesTruncated == true ||
            p.semantic?.keywordTruncated == true
        if (truncated) return true
        if (scope == PageScopes.EXACT) return false
        // lower_bound/candidate/未知值，以及旧服务缺失 total_scope：新客户端均不得宣称精确总数
        return true
    }

    fun isTruncated(s: UiState): Boolean {
        val p = s.payload ?: return false
        return p.truncated ||
            p.semanticCandidatesTruncated == true ||
            p.semantic?.candidatesTruncated == true ||
            p.semantic?.keywordTruncated == true ||
            p.semantic?.keywordComplementTruncated == true
    }

    /** 服务端本次真正返回的条目数（每类封顶之后），优先用 count 字段，缺失时按 groups 求和。 */
    fun serverReturnedCount(s: UiState): Int {
        val p = s.payload ?: return 0
        p.count?.let { return it }
        p.returned?.let { return it }
        return p.groups.sumOf { it.items.size }
    }

    fun loadedCount(s: UiState): Int =
        if (browseCategory(s).isNotEmpty()) s.browseTotal else visibleSearchCards(s).size

    /** 当前实际可浏览条数（本地分页只能翻这些；服务端 total/count 更大也翻不到）。 */
    fun browsableCount(s: UiState): Int = loadedCount(s)

    /** 分类浏览口径：仅显式 total_scope=exact 宣称精确；lower_bound/candidate/未知/缺失均为保守下界。 */
    fun browseIsLowerBound(s: UiState): Boolean =
        normalizeTotalScope(s.browseTotalScope) != PageScopes.EXACT

    fun browseScopeMissing(s: UiState): Boolean = normalizeTotalScope(s.browseTotalScope) == null

    /** 分类浏览总量用户文案：exact “共 N 篇”；lower_bound “至少 N 篇”；缺失 scope “至少 N 篇（总数未确认）”。 */
    fun browseTotalText(s: UiState): String = when {
        !browseIsLowerBound(s) -> "共 ${s.browseTotal} 篇文章"
        browseScopeMissing(s) -> "至少 ${s.browseTotal} 篇文章（总数未确认）"
        else -> "至少 ${s.browseTotal} 篇文章"
    }

    fun totalPages(s: UiState): Int =
        if (browseCategory(s).isNotEmpty()) {
            pageCountForScope(s.browseTotal, s.pageSize, s.browseTotalScope, s.browseHasMore, s.page)
        } else {
            maxOf(1, (loadedCount(s) + s.pageSize - 1) / s.pageSize)
        }

    fun tagName(s: UiState, id: String): String =
        s.tags.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } ?: id

    fun industryName(s: UiState, id: String): String =
        s.industries.firstOrNull { it.id == id }?.name?.takeIf { it.isNotBlank() } ?: id

    private fun sourceLabel(s: UiState, token: String): String {
        val stat = s.sources.firstOrNull { it.filterValue == token }
        return if (stat != null) SourceNames.name(stat.source) else SourceNames.name(token)
    }

    /** 已生效筛选摘要（拼在状态行里）。 */
    fun filterSummary(s: UiState): String {
        val parts = mutableListOf<String>()
        if (s.timeRange != "all") {
            val (from, to) = activeRange(s)
            when {
                from.isNotEmpty() && to.isNotEmpty() -> parts += "时间 $from 至 $to"
                from.isNotEmpty() -> parts += "时间 $from 起"
                to.isNotEmpty() -> parts += "时间截至 $to"
            }
        }
        if (s.selectedSources.isNotEmpty()) {
            parts += "发布单位 " + s.selectedSources.joinToString("、") { sourceLabel(s, it) }
        }
        if (s.selectedIndustry.isNotEmpty()) {
            parts += "行业 " + industryName(s, s.selectedIndustry)
        }
        if (s.selectedCategories.isNotEmpty()) {
            parts += "分类 " + s.selectedCategories.joinToString("、") { Categories.name(it) }
        }
        return parts.joinToString("，")
    }

    /** 非默认筛选状态个数（折叠态「高级搜索」角标）。 */
    fun activeFilterCount(s: UiState): Int {
        var count = s.selectedCategories.size
        if (s.timeRange != "all") count += 1
        count += s.selectedSources.size
        if (s.selectedIndustry.isNotEmpty()) count += 1
        if (s.highRelevanceOnly && s.submitted.isNotEmpty()) count += 1
        if (effectiveSort(s) != SORT_RELEVANCE) count += 1
        return count
    }

    /** 列表上方主标题：按 total 是否为下界明确说「至少」。 */
    fun headline(s: UiState): String {
        if (s.loading) return "正在检索…"
        if (rangeInvalid(s)) return "时间范围无效"
        if (s.error != null) return "检索失败"
        if (s.submitted.isNotEmpty()) {
            val total = totalCount(s)
            if (total == 0 && browsableCount(s) == 0) return "没有找到相关公告"
            return if (totalIsLowerBound(s)) "至少找到 $total 条结果" else "共找到 $total 条结果"
        }
        val browse = browseCategory(s)
        if (browse.isNotEmpty()) return "「${Categories.name(browse)}」${browseTotalText(s)}"
        return ""
    }

    /** 按 mode 交代候选上限、total 下界/截断与实际可浏览条数（列表副标题）。 */
    fun resultScopeText(s: UiState): String {
        if (s.submitted.isEmpty() || s.payload == null || s.loading || s.error != null || rangeInvalid(s)) return ""
        val p = s.payload
        val mode = modeLabel(s)
        val cap = candidateLimit(s)
        val capText = if (cap != null) {
            "候选上限 $cap 条（每类最多返回 $PER_CATEGORY_LIMIT 条）"
        } else {
            "每类候选上限 $PER_CATEGORY_LIMIT 条（无全局 $KEYWORD_CANDIDATE_LIMIT 条截断）"
        }
        val total = totalCount(s)
        val lowerBound = totalIsLowerBound(s)
        val scopeMissing = normalizeTotalScope(p.totalScope) == null
        val totalText = when {
            lowerBound && scopeMissing -> "服务端未声明精确总数（total=$total）"
            lowerBound -> "服务端 total=$total 为下界"
            else -> "服务端 total=$total"
        }
        val incomplete = if (lowerBound && !isTruncated(s)) "，结果可能不完整" else ""
        val semanticCandidatesTruncated = p.semanticCandidatesTruncated == true || p.semantic?.candidatesTruncated == true
        val keywordCandidatesTruncated = p.semantic?.keywordTruncated == true
        val complementTruncated = p.semantic?.keywordComplementTruncated == true
        val truncated = when {
            !isTruncated(s) -> ""
            searchMode(s) == "keyword" -> "，候选集已截断（结果可能不完整）"
            semanticCandidatesTruncated -> "，语义候选已截断（部分类别仅保留前 $PER_CATEGORY_LIMIT 条）"
            keywordCandidatesTruncated -> "，关键词候选已截断（结果可能不完整）"
            complementTruncated -> "，关键词补集已截断（结果可能不完整）"
            else -> "，候选已截断（部分类别仅保留前 $PER_CATEGORY_LIMIT 条）"
        }
        val returned = serverReturnedCount(s)
        val browsable = browsableCount(s)
        val extras = listOf(fallbackNotice(s), embeddingNotice(s), retrievalNotice(s))
            .filter { it.isNotBlank() }
            .joinToString(" · ")
            .let { if (it.isEmpty()) "" else " · $it" }
        return "$mode · $capText · $totalText$incomplete$truncated · 实际可浏览 $browsable 条（服务端返回 $returned 条）$extras"
    }

    fun statusText(s: UiState): String {
        if (s.loading) return "正在检索…"
        if (rangeInvalid(s)) return "时间范围无效：开始日期不能晚于结束日期，请调整后再检索"
        if (s.error != null) return "本次检索失败：${s.error}"
        val summary = filterSummary(s)
        val filterPart = if (summary.isNotEmpty()) "（$summary）" else ""
        if (s.submitted.isNotEmpty()) {
            val matched = s.payload?.matchedTags ?: emptyList()
            val tagPart = if (matched.isNotEmpty()) {
                "，命中标签：" + matched.joinToString("、") { tagName(s, it) }
            } else {
                ""
            }
            val total = totalCount(s)
            val loaded = browsableCount(s)
            if (total == 0 && loaded == 0) {
                return "没有找到与「${s.submitted}」相关的公告$filterPart$tagPart"
            }
            val scope = resultScopeText(s)
            val partial = if (loaded < total) {
                if (s.highRelevanceOnly) {
                    "，当前可浏览 $loaded 条高价值结果（分页按可浏览条数计算）"
                } else {
                    "，当前可浏览 $loaded 条"
                }
            } else {
                ""
            }
            val undatedExcluded = s.payload?.undatedExcluded ?: 0
            val undated = if (undatedExcluded > 0) "（另有 $undatedExcluded 篇无发布时间未计入）" else ""
            val cost = s.elapsedMs?.let { "，用时 $it 毫秒" } ?: ""
            val resultText = when {
                totalIsLowerBound(s) -> "至少找到 $total 条结果"
                s.highRelevanceOnly && loaded >= total -> "共找到 $total 条高价值结果"
                else -> "共找到 $total 条结果"
            }
            val scopePart = if (scope.isNotEmpty()) "；$scope" else ""
            return "关键词「${s.submitted}」$resultText$filterPart$partial$undated$scopePart$tagPart$cost"
        }
        val browse = browseCategory(s)
        if (browse.isNotEmpty()) {
            val undated = if (s.browseUndated > 0) "（另有 ${s.browseUndated} 篇无发布时间未计入）" else ""
            return "「${Categories.name(browse)}」${browseTotalText(s)}$filterPart$undated"
        }
        return "输入关键词开始检索，或在「分类筛选」里选择一个大类浏览全部文章。"
    }

    /** 输入时的实时建议：历史 + 热词，包含匹配，去重，最多 8 条。 */
    fun suggestionsFor(keyword: String, history: List<String> = _state.value.history): List<String> {
        val q = keyword.trim()
        if (q.isEmpty()) return emptyList()
        val pool = history + HOT_KEYWORDS
        val seen = HashSet<String>()
        val out = ArrayList<String>(MAX_SUGGESTIONS)
        for (item in pool) {
            if (out.size >= MAX_SUGGESTIONS) break
            if (item == q || !item.contains(q) || !seen.add(item)) continue
            out.add(item)
        }
        return out
    }

    private fun browseHint(categoryId: String): String =
        "浏览模式一次只看一个大类，已按「${Categories.name(categoryId)}」筛选；输入关键词后可多选大类检索。"

    companion object {
        const val SORT_RELEVANCE = "relevance"
        const val SORT_PUBLISHED_DESC = "published_desc"
        const val SORT_PUBLISHED_ASC = "published_asc"
        /** 发布单位折叠态展示个数（其余点「展开全部」查看；已选中的始终显示） */
        const val COLLAPSED_SOURCES = 8
        const val KEYWORD_CANDIDATE_LIMIT = 2000
        const val PER_CATEGORY_LIMIT = 100
        private val SEARCH_MODES = setOf("keyword", "semantic", "hybrid")

        val HOT_KEYWORDS = listOf(
            "项目申报",
            "资金补贴",
            "人才政策",
            "企业资质",
            "高新技术企业",
            "专精特新",
            "研发费用",
            "科技成果转化",
        )
        val PAGE_SIZES = listOf(10, 20)
        val SORT_OPTIONS = listOf(
            SORT_RELEVANCE to "关键词相关度优先",
            SORT_PUBLISHED_DESC to "最新发布",
            SORT_PUBLISHED_ASC to "最早发布",
        )
        val TIME_RANGES = listOf(
            "all" to "全部时间",
            "7d" to "近 7 天",
            "30d" to "近 30 天",
            "custom" to "自定义",
        )
        private const val MAX_HISTORY = 10
        private const val MAX_SUGGESTIONS = 8

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SearchViewModel(
                    repo = container.articleRepository,
                    prefs = container.prefs,
                    json = container.json,
                    handle = createSavedStateHandle(),
                )
            }
        }
    }
}
