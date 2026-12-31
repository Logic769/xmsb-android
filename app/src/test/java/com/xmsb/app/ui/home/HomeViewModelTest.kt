package com.xmsb.app.ui.home

import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.CategoryDef
import com.xmsb.app.data.model.CategoryStat
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.data.repo.ArticleRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.joda.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** WP8：首页四区块独立发布（公告先显示、慢推荐/待办不阻塞）、失败保旧+更新时间、区块级重试。 */
class HomeViewModelTest {

    private val json = TestSupport.json
    private val today get() = LocalDate.now().toString()

    private fun article(id: String): ArticleSummary = ArticleSummary(
        articleId = id,
        title = "公告 $id",
        source = "src",
        publishedAt = "$today 09:00:00",
        publishedAtUtc = "$today 01:00:00",
        category = "industry_policy",
        valueScore = 0.9,
        valueBand = "high",
    )

    private fun todo(id: String): TodoItem = TodoItem(
        articleId = id,
        title = "待办 $id",
        deadline = "$today 18:00:00",
        daysLeft = 1,
    )

    private fun newVm(api: com.xmsb.app.data.remote.ApiService, scope: CoroutineScope): HomeViewModel {
        val clock = AtomicInteger(0)
        return HomeViewModel(
            repo = ArticleRepository(api, api, json),
            scopeProvider = { scope },
            elapsedMs = { 0L },
            clockText = { "12:0${clock.getAndIncrement()}" },
        )
    }

    @Test
    fun articleListPublishesBeforeSlowRecommendationsTodosAndDistribution() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val recGate = CompletableDeferred<Unit>()
            val todoGate = CompletableDeferred<Unit>()
            val distGate = CompletableDeferred<Unit>()
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "listArticles" -> TestSupport.ok(listOf(article("L1")), 1)
                    "recommendations" -> {
                        runBlocking { recGate.await() }
                        ok(listOf(article("R1")))
                    }
                    "todos" -> {
                        runBlocking { todoGate.await() }
                        TestSupport.ok(listOf(todo("T1")), 1)
                    }
                    "categoryStats" -> {
                        runBlocking { distGate.await() }
                        ok(listOf(CategoryStat(category = "industry_policy", count = 1)))
                    }
                    "categories" -> {
                        runBlocking { distGate.await() }
                        ok(listOf(CategoryDef(id = "industry_policy", name = "产业政策")))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            assertTrue(vm.load(force = true))
            awaitUntil { vm.state.value.latest.isNotEmpty() && !vm.state.value.latestLoading }
            var st = vm.state.value
            // 公告区块先可用；慢区块仍各自 loading，不阻塞首屏，也不被当成空
            assertEquals("L1", st.latest.first().articleId)
            assertEquals(1, st.todayCount)
            assertEquals(1, st.highRelevanceCount)
            assertTrue(st.recommendationsLoading)
            assertTrue(st.todosLoading)
            assertTrue(st.distributionLoading)
            assertTrue(st.recommendations.isEmpty())
            assertTrue(st.todos.isEmpty())
            assertTrue(st.loading)
            assertTrue(st.initialLoaded)
            assertTrue(st.latestUpdatedAt != null)
            assertNull(st.latestError)

            recGate.complete(Unit)
            awaitUntil { vm.state.value.recommendations.isNotEmpty() && !vm.state.value.recommendationsLoading }
            st = vm.state.value
            assertTrue(st.todosLoading)
            assertTrue(st.distributionLoading)

            todoGate.complete(Unit)
            distGate.complete(Unit)
            awaitUntil { !vm.state.value.loading && vm.state.value.todosLoaded && vm.state.value.distributionLoaded }
            st = vm.state.value
            assertFalse(st.loading)
            assertEquals("T1", st.todos.first().articleId)
            assertEquals(1, st.pendingCount)
            assertEquals(1, st.distribution.single().count)
            assertEquals("产业政策", st.distribution.single().name)
            assertNull(st.error)
            assertNotNull(st.refreshedAt)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun repeatedForceLoads_concurrentBlocks_neverExposeLoadingFalseWithoutRefreshedAt() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "listArticles" -> TestSupport.ok(listOf(article("L1")), 1)
                    "recommendations" -> ok(listOf(article("R1")))
                    "todos" -> TestSupport.ok(listOf(todo("T1")), 1)
                    "categoryStats" -> ok(listOf(CategoryStat(category = "industry_policy", count = 1)))
                    "categories" -> ok(listOf(CategoryDef(id = "industry_policy", name = "产业政策")))
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            repeat(60) { round ->
                assertTrue("round $round load", vm.load(force = true))
                awaitUntil {
                    val s = vm.state.value
                    !s.loading && s.latestLoaded && s.recommendationsLoaded &&
                        s.todosLoaded && s.distributionLoaded
                }
                val st = vm.state.value
                assertFalse("round $round still loading", st.loading)
                // 并发区块完成时不允许出现 loading=false 但 refreshedAt 仍为空
                assertNotNull("round $round loading=false must have refreshedAt", st.refreshedAt)
                assertNull("round $round error", st.error)
            }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedBlockKeepsOldContentAndUpdatedAt_retryOnlyRefetchesThatBlock() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var failRec = false
            val calls = ConcurrentHashMap<String, AtomicInteger>()
            fun count(name: String) = calls.computeIfAbsent(name) { AtomicInteger(0) }.incrementAndGet()
            val api = TestSupport.apiProxy { name, _ ->
                count(name)
                when (name) {
                    "listArticles" -> TestSupport.ok(listOf(article("L1")), 1)
                    "recommendations" -> if (failRec) throw RuntimeException("boom") else ok(listOf(article("R1")))
                    "todos" -> TestSupport.ok(listOf(todo("T1")), 1)
                    "categoryStats" -> ok(listOf(CategoryStat(category = "industry_policy", count = 1)))
                    "categories" -> ok(listOf(CategoryDef(id = "industry_policy", name = "产业政策")))
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            vm.load(force = true)
            awaitUntil { !vm.state.value.loading && vm.state.value.recommendations.isNotEmpty() }
            val updatedBefore = vm.state.value.recommendationsUpdatedAt
            assertNotNull(updatedBefore)
            val callsBefore = calls.mapValues { it.value.get() }

            failRec = true
            assertTrue(vm.retryBlock(HomeViewModel.Block.RECOMMENDATIONS))
            awaitUntil {
                vm.state.value.recommendationsFailed && !vm.state.value.recommendationsLoading &&
                    vm.state.value.error != null
            }
            var st = vm.state.value
            // 失败保留旧推荐与旧更新时间，并给出错误说明
            assertEquals("R1", st.recommendations.single().articleId)
            assertEquals(updatedBefore, st.recommendationsUpdatedAt)
            assertNotNull(st.recommendationsError)
            assertTrue(st.error!!.contains("部分数据加载失败"))
            assertTrue(st.error!!.contains("推荐"))
            assertEquals(callsBefore["listArticles"], calls["listArticles"]!!.get())
            assertEquals(callsBefore["todos"], calls["todos"]!!.get())
            assertEquals(callsBefore["categoryStats"], calls["categoryStats"]!!.get())
            assertEquals(callsBefore["recommendations"]!! + 1, calls["recommendations"]!!.get())

            failRec = false
            assertTrue(vm.retryBlock(HomeViewModel.Block.RECOMMENDATIONS))
            awaitUntil {
                !vm.state.value.recommendationsFailed && !vm.state.value.recommendationsLoading &&
                    !vm.state.value.loading && vm.state.value.error == null
            }
            st = vm.state.value
            assertNull(st.error)
            assertNotNull(st.recommendationsUpdatedAt)
            assertTrue(st.recommendationsUpdatedAt != updatedBefore)
            assertEquals(callsBefore["recommendations"]!! + 2, calls["recommendations"]!!.get())
            assertEquals(callsBefore["listArticles"], calls["listArticles"]!!.get())
        } finally {
            scope.cancel()
        }
    }
}
