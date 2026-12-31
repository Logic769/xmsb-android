package com.xmsb.app.ui.article

import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.model.ArticleDetail
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.DetailTag
import com.xmsb.app.data.model.FavoriteResponse
import com.xmsb.app.data.repo.ArticleRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections

/** WP8：详情历史单写 owner（客户端不再 POST）、收藏以服务端结果为准、正文渲染缓存只构建一次。 */
class ArticleViewModelWp8Test {

    private val json = TestSupport.json

    private fun detail(bodySize: Int = 1200): ArticleDetail = ArticleDetail(
        articleId = "a1",
        source = "src",
        url = "https://example.com/a1.html",
        title = "长公告标题",
        publishedAt = "2026-12-31 09:00:00",
        body = "x".repeat(bodySize),
        bodyHtml = "<p>" + "正".repeat(bodySize) + "</p>",
        isFavorite = false,
        category = "industry_policy",
        tags = listOf(DetailTag(tag = "t1", confidence = 0.9, evidence = "证据")),
    )

    @Test
    fun loadDetail_doesNotPostRecordHistory_clientLeavesSingleOwnerToBackendGet() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val methods = Collections.synchronizedList(mutableListOf<String>())
            val api = TestSupport.apiProxy { name, _ ->
                methods += name
                when (name) {
                    "articleDetail" -> ok(detail())
                    "tags" -> ok(emptyList<Any>())
                    "listArticles" -> TestSupport.ok(emptyList<ArticleSummary>(), 0)
                    "recordHistory" -> error("客户端不得再 POST recordHistory：历史应由后端详情 GET 单写")
                    else -> error("unexpected $name")
                }
            }
            val repo = ArticleRepository(api, api, json)
            val vm = ArticleViewModel(repo, "a1", isAdmin = false, scopeProvider = { scope })
            awaitUntil { !vm.state.value.loading && vm.state.value.article != null }
            // 等次要请求也跑完（tags/listArticles）
            awaitUntil { methods.contains("tags") && methods.contains("listArticles") }
            assertFalse(methods.contains("recordHistory"))
            assertEquals("a1", vm.state.value.article?.articleId)
            assertEquals(1, methods.count { it == "articleDetail" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun toggleFavorite_usesServerFavoriteResult_withoutReloadingDetail() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val methods = Collections.synchronizedList(mutableListOf<String>())
            val api = TestSupport.apiProxy { name, _ ->
                methods += name
                when (name) {
                    "articleDetail" -> ok(detail())
                    "tags" -> ok(emptyList<Any>())
                    "listArticles" -> TestSupport.ok(emptyList<ArticleSummary>(), 0)
                    "addFavorite" -> ok(FavoriteResponse(articleId = "a1", favorite = true, created = true))
                    "removeFavorite" -> ok(FavoriteResponse(articleId = "a1", favorite = true, removed = false))
                    else -> error("unexpected $name")
                }
            }
            val repo = ArticleRepository(api, api, json)
            val vm = ArticleViewModel(repo, "a1", isAdmin = false, scopeProvider = { scope })
            awaitUntil { !vm.state.value.loading && vm.state.value.article != null }
            vm.toggleFavorite()
            awaitUntil { vm.state.value.favorited && !vm.state.value.favoriteBusy }
            assertEquals(1, methods.count { it == "addFavorite" })
            assertEquals(1, methods.count { it == "articleDetail" }) // 收藏切换不重载正文
            assertNull(vm.state.value.favoriteError)

            // 取消收藏但服务端返回 favorite=true（未生效）：按服务端事实保持已收藏，不乐观翻转
            vm.toggleFavorite()
            awaitUntil { !vm.state.value.favoriteBusy && methods.count { it == "removeFavorite" } == 1 }
            awaitUntil { !vm.state.value.favoriteBusy }
            assertTrue(vm.state.value.favorited)
            assertNull(vm.state.value.favoriteError)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun renderCache_longBody_buildsAndEncodesOnce_acrossFavoriteChange_andDiffsSecondary() {
        val cache = ArticleRenderCache(json)
        val d = detail(bodySize = 400_000)
        val tagDefs = emptyList<com.xmsb.app.data.model.TagDef>()
        val related = listOf(ArticleSummary(articleId = "r1", title = "相关", source = "src", category = "industry_policy"))
        val checklist = buildChecklistPayload(null, applicable = false, canGenerate = false, fetching = false, loading = false, error = null, isAdmin = false)
        val initial = buildArticlePayload(d, tagDefs, related, checklist, favorited = false)
        val payload1 = cache.mainPayload(d) { initial }
        val json1 = cache.mainJson(payload1)
        assertTrue(json1.length > 400_000)
        assertEquals(1, cache.mainBuildCount)
        assertEquals(1, cache.mainEncodeCount)

        // 收藏切换：detail 引用不变 → 不重建、不重新编码大正文
        val favoriteState = buildArticlePayload(d, tagDefs, related, checklist, favorited = true)
        val payload2 = cache.mainPayload(d) { favoriteState }
        assertSame(payload1, payload2)
        assertEquals(json1, cache.mainJson(payload2))
        assertEquals(1, cache.mainBuildCount)
        assertEquals(1, cache.mainEncodeCount)
        assertFalse(payload2.favorited) // 主载荷保持首次构建内容，收藏由原生按钮增量更新

        // 次要区域增量：内容不变不重发，变化才发一次
        val tags = buildTagPayloads(d.tags, tagDefs)
        val checklistJson1 = cache.checklistUpdate(checklist)
        assertNotNull(checklistJson1)
        assertNull(cache.checklistUpdate(checklist))
        val tagsJson1 = cache.tagsUpdate(tags)
        assertNotNull(tagsJson1)
        assertNull(cache.tagsUpdate(tags))
        val rel1 = cache.relatedUpdate(buildRelatedPayloads(related))
        assertNotNull(rel1)
        assertNull(cache.relatedUpdate(buildRelatedPayloads(related)))
        val rel2 = cache.relatedUpdate(buildRelatedPayloads(emptyList()))
        assertNotNull(rel2)
        assertTrue(rel2 != rel1)
        // 页面重载仅重置增量缓存，主载荷仍复用
        cache.onPageStarted()
        assertNotNull(cache.tagsUpdate(tags))
        assertNull(cache.tagsUpdate(tags))
        assertEquals(1, cache.mainBuildCount)
        assertEquals(1, cache.mainEncodeCount)
        // 新 detail 实例才重新构建
        val d2 = d.copy(title = "更新后的标题")
        val payload3 = cache.mainPayload(d2) { buildArticlePayload(d2, tagDefs, related, checklist, favorited = false) }
        assertEquals(2, cache.mainBuildCount)
        // S7：detail 变化会推进 mainBuildCount 代次并失效主 JSON，Activity 以其判断是否必须重新 render
        assertTrue(payload3 !== payload1)
        val json3 = cache.mainJson(payload3)
        assertTrue(json3.contains("更新后的标题"))
        assertEquals(2, cache.mainEncodeCount)
        assertEquals(2, cache.mainBuildCount)
    }
}
