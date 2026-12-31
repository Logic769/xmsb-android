package com.xmsb.app.ui.search

import androidx.lifecycle.SavedStateHandle
import com.xmsb.app.TestFixtures
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.constants.Categories
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.SearchGroup
import com.xmsb.app.data.model.SearchItem
import com.xmsb.app.data.model.SearchPayload
import com.xmsb.app.data.model.SearchRelevance
import com.xmsb.app.data.model.SearchSemanticInfo
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.data.remote.ApiService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP8：按 keyword/semantic mode 展示候选上限、total 下界/truncated 与实际可浏览条数，并验证状态重建。 */
class SearchViewModelTest {

    private val json = TestSupport.json

    private fun item(id: String, category: String = "project_application"): SearchItem = SearchItem(
        articleId = id,
        title = "公告 $id",
        category = category,
        source = "src",
        relevance = SearchRelevance(score = 0.9, matchedTerms = listOf("项目")),
        valueScore = 0.85,
        valueBand = "high",
    )

    private fun payload(
        mode: String,
        total: Int,
        groups: List<SearchGroup>,
        count: Int? = groups.sumOf { it.items.size },
        truncated: Boolean = false,
        semanticTruncated: Boolean = false,
        semantic: SearchSemanticInfo? = null,
        totalScope: String? = null,
        hasMore: Boolean? = null,
        returned: Int? = null,
    ): SearchPayload = SearchPayload(
        query = "项目",
        mode = mode,
        total = total,
        count = count,
        returned = returned,
        totalScope = totalScope,
        hasMore = hasMore,
        truncated = truncated,
        semanticCandidatesTruncated = if (semanticTruncated) true else null,
        semantic = semantic,
        groups = groups,
    )

    private fun article(id: String, category: String = "industry_policy"): ArticleSummary = ArticleSummary(
        articleId = id,
        title = "公告 $id",
        source = "src",
        category = category,
    )

    private fun browsePage(
        items: List<ArticleSummary>,
        total: Int,
        count: Int = items.size,
        limit: Int = 10,
        offset: Int = 0,
        hasMore: Boolean? = null,
        scope: String? = null,
    ): ApiEnvelope<List<ArticleSummary>> = ApiEnvelope(
        code = 0,
        msg = "ok",
        data = items,
        meta = buildJsonObject {
            put("total", JsonPrimitive(total))
            put("count", JsonPrimitive(count))
            put("limit", JsonPrimitive(limit))
            put("offset", JsonPrimitive(offset))
            if (hasMore != null) put("has_more", JsonPrimitive(hasMore))
            if (scope != null) put("total_scope", JsonPrimitive(scope))
        },
    )

    private fun browseVm(api: ApiService, scope: CoroutineScope): SearchViewModel {
        val prefs = Prefs(FakeSharedPreferences().prefs)
        val repo = ArticleRepository(api, api, json)
        return SearchViewModel(repo, prefs, json, SavedStateHandle(), { scope }, { 0L })
    }

    private fun newVm(
        api: ApiService,
        scope: CoroutineScope,
        handle: SavedStateHandle? = SavedStateHandle(),
    ): SearchViewModel {
        val prefs = Prefs(FakeSharedPreferences().prefs)
        val repo = ArticleRepository(api, api, json)
        return SearchViewModel(repo, prefs, json, handle, { scope }, { 0L })
    }

    private fun baseApi(payload: SearchPayload): ApiService = TestSupport.apiProxy { name, _ ->
        when (name) {
            "tags", "sources", "industries" -> ok(emptyList<Any>())
            "search" -> ok(payload)
            else -> error("unexpected $name")
        }
    }

    @Test
    fun keyword_truncated_showsCandidateCapLowerBoundAndBrowsableCount() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val p = payload(
                mode = "keyword",
                total = 2000,
                count = 2,
                truncated = true,
                totalScope = "candidate",
                hasMore = true,
                groups = listOf(SearchGroup("project_application", 1998, listOf(item("a1"), item("a2")))),
            )
            val vm = newVm(baseApi(p), scope)
            vm.submit("项目")
            awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
            val s = vm.state.value
            assertEquals("keyword", vm.searchMode(s))
            assertEquals(2000, vm.totalCount(s))
            assertEquals(2, vm.loadedCount(s))
            assertEquals(2, vm.browsableCount(s))
            assertEquals(2, vm.serverReturnedCount(s))
            assertEquals(2000, vm.candidateLimit(s))
            assertTrue(vm.totalIsLowerBound(s))
            assertTrue(vm.isTruncated(s))
            assertEquals(1, vm.totalPages(s))
            assertEquals("至少找到 2000 条结果", vm.headline(s))
            val text = vm.statusText(s)
            assertTrue(text, text.contains("至少找到 2000 条结果"))
            assertTrue(text, text.contains("候选上限 2000 条"))
            assertTrue(text, text.contains("每类最多返回 100 条"))
            assertTrue(text, text.contains("实际可浏览 2 条"))
            assertTrue(text, text.contains("截断"))
            // 实际只能翻 2 条（1 页），不能翻到服务端 total 声明的更多页
            vm.changePage(2)
            assertEquals(1, vm.state.value.page)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun keyword_notTruncated_isExact_andSemanticFallbackIsLabeled() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val p = payload(
                mode = "keyword",
                total = 5,
                count = 5,
                totalScope = "exact",
                groups = listOf(SearchGroup("project_application", 5, (1..5).map { item("a$it") })),
                semantic = SearchSemanticInfo(fallbackReason = "本地模型不可用"),
            )
            val vm = newVm(baseApi(p), scope)
            vm.submit("项目")
            awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
            val s = vm.state.value
            assertFalse(vm.totalIsLowerBound(s))
            assertFalse(vm.isTruncated(s))
            assertEquals("共找到 5 条结果", vm.headline(s))
            assertTrue(vm.modeLabel(s).contains("关键词检索"))
            assertTrue(vm.modeLabel(s).contains("已回退"))
            val text = vm.statusText(s)
            assertFalse(text, text.contains("至少找到"))
            assertTrue(text, text.contains("候选上限 2000 条"))
            assertTrue(text, text.contains("实际可浏览 5 条"))
            assertEquals(5, vm.browsableCount(s))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun semantic_truncated_isLowerBound_withPerCategoryCap_andNoKeyword2000Cap() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val groups = listOf(
                SearchGroup("project_application", 130, (1..100).map { item("p$it", "project_application") }),
                SearchGroup("industry_policy", 20, (1..20).map { item("i$it", "industry_policy") }),
            )
            val p = payload(
                mode = "semantic",
                total = 150,
                count = 120,
                truncated = true,
                semanticTruncated = true,
                totalScope = "lower_bound",
                hasMore = true,
                semantic = SearchSemanticInfo(
                    embeddingModel = "bge-small-zh-v1.5",
                    reranked = true,
                    candidates = 150,
                ),
                groups = groups,
            )
            val vm = newVm(baseApi(p), scope)
            vm.submit("项目")
            awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
            val s = vm.state.value
            assertEquals("semantic", vm.searchMode(s))
            assertEquals("语义检索", vm.modeLabel(s))
            assertNull(vm.candidateLimit(s))
            assertTrue(vm.totalIsLowerBound(s))
            assertTrue(vm.isTruncated(s))
            assertEquals(150, vm.totalCount(s))
            assertEquals(120, vm.browsableCount(s))
            assertEquals(120, vm.serverReturnedCount(s))
            assertEquals(12, vm.totalPages(s))
            assertEquals("至少找到 150 条结果", vm.headline(s))
            val text = vm.statusText(s)
            assertTrue(text, text.contains("语义检索"))
            assertTrue(text, text.contains("每类候选上限 100 条"))
            assertTrue(text, text.contains("无全局 2000 条截断"))
            assertTrue(text, text.contains("服务端 total=150 为下界"))
            assertTrue(text, text.contains("实际可浏览 120 条"))
            assertTrue(text, text.contains("已截断"))
            assertTrue(text, text.contains("至少找到 150 条结果"))
            assertFalse(text, text.contains("共找到 150 条结果"))
            val scopeText = vm.resultScopeText(s)
            assertTrue(scopeText, scopeText.contains("实际可浏览 120 条"))
            assertTrue(scopeText, scopeText.contains("服务端 total=150 为下界"))
            assertTrue(scopeText, scopeText.contains("已截断"))
            assertEquals(100, vm.pageCards(s.copy(page = 1, pageSize = 100)).size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun hybrid_truncated_isLowerBound_withModeLabel() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val groups = listOf(
                SearchGroup("project_application", 140, (1..100).map { item("p$it", "project_application") }),
                SearchGroup("funding_subsidy", 60, (1..50).map { item("f$it", "funding_subsidy") }),
            )
            val p = payload(
                mode = "hybrid",
                total = 210,
                count = 150,
                truncated = true,
                semanticTruncated = true,
                totalScope = "lower_bound",
                hasMore = true,
                semantic = SearchSemanticInfo(embeddingModel = "m", candidates = 140, keywordCandidates = 70),
                groups = groups,
            )
            val vm = newVm(baseApi(p), scope)
            vm.submit("项目")
            awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
            val s = vm.state.value
            assertEquals("hybrid", vm.searchMode(s))
            assertEquals("混合检索", vm.modeLabel(s))
            assertTrue(vm.totalIsLowerBound(s))
            assertTrue(vm.isTruncated(s))
            assertEquals("至少找到 210 条结果", vm.headline(s))
            val text = vm.statusText(s)
            assertTrue(text, text.contains("混合检索"))
            assertTrue(text, text.contains("至少找到 210 条结果"))
            assertTrue(text, text.contains("服务端 total=210 为下界"))
            assertTrue(text, text.contains("每类候选上限 100 条"))
            assertTrue(text, text.contains("无全局 2000 条截断"))
            assertTrue(text, text.contains("实际可浏览 150 条"))
            assertFalse(text, text.contains("共找到 210 条结果"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun keyword_totalScopeLowerBound_withoutTruncatedFlag_stillShowsLowerBound() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val p = payload(
                mode = "keyword",
                total = 500,
                count = 10,
                truncated = false,
                totalScope = "lower_bound",
                groups = listOf(SearchGroup("project_application", 500, (1..10).map { item("k$it") })),
            )
            val vm = newVm(baseApi(p), scope)
            vm.submit("项目")
            awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
            val s = vm.state.value
            assertTrue(vm.totalIsLowerBound(s))
            assertFalse(vm.isTruncated(s))
            assertEquals("至少找到 500 条结果", vm.headline(s))
            val text = vm.statusText(s)
            assertTrue(text, text.contains("至少找到 500 条结果"))
            assertFalse(text, text.contains("共找到 500 条结果"))
            assertTrue(text, text.contains("服务端 total=500 为下界"))
            assertTrue(text, text.contains("结果可能不完整"))
            assertTrue(vm.resultScopeText(s).contains("结果可能不完整"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sharedSemanticTruncatedFixture_parsesAndDisplaysLowerBound() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val data = TestFixtures.obj("search-semantic-truncated.json")["data"]!!
            val parsed = json.decodeFromString(SearchPayload.serializer(), data.toString())
            assertEquals("semantic", parsed.mode)
            assertEquals(150, parsed.total)
            assertEquals(120, parsed.count)
            assertEquals("lower_bound", parsed.totalScope)
            assertEquals(true, parsed.hasMore)
            assertEquals(true, parsed.truncated)
            assertEquals(true, parsed.semanticCandidatesTruncated)
            assertEquals(150, parsed.semantic?.candidates)

            val vm = newVm(baseApi(parsed), scope)
            vm.submit("项目")
            awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
            val s = vm.state.value
            assertEquals("semantic", vm.searchMode(s))
            assertTrue(vm.totalIsLowerBound(s))
            assertTrue(vm.isTruncated(s))
            assertEquals(2, vm.browsableCount(s))
            assertEquals(120, vm.serverReturnedCount(s))
            assertEquals("至少找到 150 条结果", vm.headline(s))
            val text = vm.statusText(s)
            assertTrue(text, text.contains("语义检索"))
            assertTrue(text, text.contains("至少找到 150 条结果"))
            assertTrue(text, text.contains("实际可浏览 2 条"))
            assertTrue(text, text.contains("服务端返回 120 条"))
            assertFalse(text, text.contains("共找到 150 条结果"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun semantic_notTruncated_isLabeledExact_andHybridModeIsDistinct() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val p = payload(
                mode = "semantic",
                total = 30,
                count = 30,
                truncated = false,
                totalScope = "exact",
                semantic = SearchSemanticInfo(embeddingModel = "m", reranked = false, candidates = 30),
                groups = listOf(SearchGroup("industry_policy", 30, (1..30).map { item("s$it", "industry_policy") })),
            )
            val vm = newVm(baseApi(p), scope)
            vm.submit("项目")
            awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
            val s = vm.state.value
            assertFalse(vm.isTruncated(s))
            assertFalse(vm.totalIsLowerBound(s))
            assertEquals("共找到 30 条结果", vm.headline(s))
            val text = vm.statusText(s)
            assertTrue(text, text.contains("语义检索"))
            assertTrue(text, text.contains("实际可浏览 30 条"))
            assertFalse(text, text.contains("已截断"))
            assertTrue(text, text.contains("无全局 2000 条截断"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sharedFixture_parsesCountTotalScopeHasMore_andFallbackReturnedField() = runBlocking {
        val data = TestFixtures.obj("search-keyword-truncated.json")["data"]!!
        val parsed = json.decodeFromString(SearchPayload.serializer(), data.toString())
        assertEquals(2, parsed.count)
        assertEquals(2000, parsed.total)
        assertEquals("candidate", parsed.totalScope)
        assertEquals(true, parsed.hasMore)
        assertEquals(true, parsed.truncated)
        // 兼容旧响应只返回 returned 字段、没有 count 的情况
        val legacy = json.decodeFromString(
            SearchPayload.serializer(),
            "{\"total\":3,\"count\":null,\"returned\":1,\"groups\":[]}",
        )
        val scope = TestSupport.newScope()
        try {
            val vm = newVm(baseApi(SearchPayload(mode = "keyword", total = 3)), scope)
            // 纯派生：serverReturnedCount 优先 count，其次 returned，最后 groups 求和
            val stateWithLegacy = SearchViewModel.UiState(submitted = "x", payload = legacy, searchCards = emptyList())
            assertEquals(1, vm.serverReturnedCount(stateWithLegacy))
            assertEquals(1, parsed.groups.sumOf { it.items.size })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun browseExact_showsExactTotal_andIgnoresHasMoreForPages() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val category = "industry_policy"
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "tags", "sources", "industries" -> ok(emptyList<Any>())
                    "listArticles" -> browsePage(
                        listOf(article("e1", category), article("e2", category)),
                        total = 5, count = 2, limit = 10, offset = 0, hasMore = true, scope = "exact",
                    )
                    else -> error("unexpected $name")
                }
            }
            val vm = browseVm(api, scope)
            vm.applyFilters(
                listOf(category), false, emptyList(), "", "all", "", "",
                SearchViewModel.SORT_PUBLISHED_DESC, false,
            )
            awaitUntil { !vm.state.value.loading && vm.state.value.browseCards.size == 2 }
            val s = vm.state.value
            assertFalse(vm.browseIsLowerBound(s))
            assertEquals("exact", s.browseTotalScope)
            assertEquals(5, vm.totalCount(s))
            assertEquals("「${Categories.name(category)}」共 5 篇文章", vm.headline(s))
            assertTrue(vm.statusText(s), vm.statusText(s).contains("共 5 篇文章"))
            // explicit exact 按 total 计算页数（忽略 has_more 额外页）
            assertEquals(1, vm.totalPages(s))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun browseLowerBound_showsAtLeast_usesHasMoreExtraPage_andRefreshesTotal() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val category = "industry_policy"
            val requestedOffsets = mutableListOf<Int>()
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "tags", "sources", "industries" -> ok(emptyList<Any>())
                    "listArticles" -> {
                        val offset = args!![9] as Int
                        requestedOffsets += offset
                        if (offset == 0) {
                            browsePage(
                                (1..10).map { article("l$it", category) },
                                total = 10, count = 10, limit = 10, offset = 0,
                                hasMore = true, scope = "lower_bound",
                            )
                        } else {
                            browsePage(
                                listOf(article("l11", category)),
                                total = 11, count = 1, limit = 10, offset = offset,
                                hasMore = false, scope = "lower_bound",
                            )
                        }
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = browseVm(api, scope)
            vm.applyFilters(
                listOf(category), false, emptyList(), "", "all", "", "",
                SearchViewModel.SORT_PUBLISHED_DESC, false,
            )
            awaitUntil { !vm.state.value.loading && vm.state.value.browseCards.size == 10 }
            var s = vm.state.value
            assertTrue(vm.browseIsLowerBound(s))
            assertFalse(vm.browseScopeMissing(s))
            assertEquals("「${Categories.name(category)}」至少 10 篇文章", vm.headline(s))
            assertTrue(vm.statusText(s), vm.statusText(s).contains("至少 10 篇文章"))
            assertFalse(vm.statusText(s), vm.statusText(s).contains("「${Categories.name(category)}」共 10 篇文章"))
            // lower_bound + has_more=true：至少允许多翻一页
            assertEquals(2, vm.totalPages(s))
            vm.changePage(2)
            awaitUntil {
                vm.state.value.page == 2 && vm.state.value.browseCards.size == 1 && !vm.state.value.loading
            }
            s = vm.state.value
            assertEquals(listOf(0, 10), requestedOffsets)
            assertEquals("「${Categories.name(category)}」至少 11 篇文章", vm.headline(s))
            assertTrue(vm.statusText(s), vm.statusText(s).contains("至少 11 篇文章"))
            assertFalse(vm.statusText(s), vm.statusText(s).contains("共 11 篇文章"))
            assertEquals(2, vm.totalPages(s))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun browseMissingScope_isConservative_andNeverClaimsExactTotal() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val category = "industry_policy"
            val requestedOffsets = mutableListOf<Int>()
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "tags", "sources", "industries" -> ok(emptyList<Any>())
                    "listArticles" -> {
                        val offset = args!![9] as Int
                        requestedOffsets += offset
                        if (offset == 0) {
                            browsePage(
                                (1..10).map { article("m$it", category) },
                                total = 10, count = 10, limit = 10, offset = 0,
                                hasMore = true, scope = null,
                            )
                        } else {
                            browsePage(
                                listOf(article("m11", category)),
                                total = 10, count = 1, limit = 10, offset = offset,
                                hasMore = false, scope = null,
                            )
                        }
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = browseVm(api, scope)
            vm.applyFilters(
                listOf(category), false, emptyList(), "", "all", "", "",
                SearchViewModel.SORT_PUBLISHED_DESC, false,
            )
            awaitUntil { !vm.state.value.loading && vm.state.value.browseCards.size == 10 }
            var s = vm.state.value
            assertTrue(vm.browseIsLowerBound(s))
            assertTrue(vm.browseScopeMissing(s))
            assertEquals("「${Categories.name(category)}」至少 10 篇文章（总数未确认）", vm.headline(s))
            val status = vm.statusText(s)
            assertTrue(status, status.contains("至少 10 篇文章（总数未确认）"))
            assertFalse(status, status.contains("共 10 篇文章"))
            assertEquals(2, vm.totalPages(s)) // 缺失 scope + has_more 保守多一页
            vm.changePage(2)
            awaitUntil {
                vm.state.value.page == 2 && vm.state.value.browseCards.size == 1 && !vm.state.value.loading
            }
            s = vm.state.value
            assertEquals(listOf(0, 10), requestedOffsets)
            assertEquals("「${Categories.name(category)}」至少 10 篇文章（总数未确认）", vm.headline(s))
            assertFalse(vm.statusText(s), vm.statusText(s).contains("共 10 篇文章"))
            // 已显示第 2 页不因 total 只是下界而收缩；从第 1 页看 has_more=false 时按 total 1 页
            assertEquals(2, vm.totalPages(s))
            assertEquals(1, com.xmsb.app.data.model.pageCountForScope(10, 10, null, false, 1))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun missingTotalScope_isConservativeLowerBound_neverClaimsExactTotal() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val p = payload(
                mode = "keyword",
                total = 5,
                count = 5,
                truncated = false,
                totalScope = null,
                groups = listOf(SearchGroup("project_application", 5, (1..5).map { item("a$it") })),
            )
            val vm = newVm(baseApi(p), scope)
            vm.submit("项目")
            awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
            val s = vm.state.value
            assertTrue(vm.totalIsLowerBound(s))
            assertEquals("至少找到 5 条结果", vm.headline(s))
            val text = vm.statusText(s)
            assertTrue(text, text.contains("至少找到 5 条结果"))
            assertTrue(text, text.contains("未声明精确总数"))
            assertFalse(text, text.contains("共找到 5 条结果"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun candidateAliasAndUnknownScopeAreConservativeLowerBound() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val groups = listOf(SearchGroup("project_application", 3, (1..3).map { item("a$it") }))
            for (rawScope in listOf("candidate", "something_unknown")) {
                val p = payload(
                    mode = "keyword",
                    total = 3,
                    count = 3,
                    truncated = false,
                    totalScope = rawScope,
                    groups = groups,
                )
                val vm = newVm(baseApi(p), scope)
                vm.submit("项目")
                awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
                val s = vm.state.value
                assertTrue(rawScope, vm.totalIsLowerBound(s))
                assertFalse(rawScope, vm.headline(s).contains("共找到"))
                assertTrue(rawScope + " headline=" + vm.headline(s), vm.headline(s).startsWith("至少找到"))
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun savedState_recreation_restoresQueryPageAndRerunsVisibleResult() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val p = payload(
                mode = "keyword",
                total = 30,
                count = 30,
                totalScope = "exact",
                groups = listOf(SearchGroup("project_application", 30, (1..30).map { item("a$it") })),
            )
            val api = baseApi(p)
            val handle = SavedStateHandle()
            val first = newVm(api, scope, handle)
            first.submit("项目")
            awaitUntil { !first.state.value.loading && first.state.value.payload != null }
            first.changePage(2)
            assertEquals(2, first.state.value.page)
            assertEquals("2", handle.get<Int>("s_page").toString())
            assertEquals("项目", handle.get<String>("s_submitted"))

            val second = newVm(api, scope, handle)
            awaitUntil { !second.state.value.loading && second.state.value.payload != null }
            val restored = second.state.value
            assertEquals("项目", restored.keyword)
            assertEquals("项目", restored.submitted)
            assertEquals(2, restored.page)
            assertEquals(10, second.pageCards(restored).size)
            assertEquals("a11", second.pageCards(restored).first().articleId)
        } finally {
            scope.cancel()
        }
    }
}
