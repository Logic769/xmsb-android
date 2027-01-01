package com.xmsb.app.ui.category

import androidx.lifecycle.SavedStateHandle
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.SourceStat
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.ui.common.UiPhase
import com.xmsb.app.ui.common.UiCopy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** WP6：CategoryViewModel safe 错误/旧数据标记、generation 迟到丢弃、SavedState 筛选/页大小恢复。 */
class CategoryViewModelTest {

    private val json = TestSupport.json

    private fun summary(id: String): ArticleSummary = ArticleSummary(articleId = id, title = "公告 $id")

    private fun repo(api: ApiService) = ArticleRepository(api, api, json)

    private fun newVm(
        api: ApiService,
        scope: CoroutineScope,
        handle: SavedStateHandle? = null,
    ) = CategoryViewModel(repo(api), handle, { scope })

    @Test
    fun refreshFailureKeepsOldItemsMarksStale_andUsesSafeCopy() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = false
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "listArticles" -> {
                        if (fail) throw RuntimeException("Traceback SQLSTATE provider https://internal.secret/x")
                        ok(listOf(summary("a1")), 1)
                    }
                    "sources" -> ok(emptyList<SourceStat>())
                    "industries" -> ok(emptyList<IndustryDef>())
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            vm.ensureInitialized(null)
            awaitUntil { vm.state.value.items.size == 1 && !vm.state.value.loading }
            assertFalse(vm.state.value.stale)

            fail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading && !vm.state.value.refreshing }
            var st = vm.state.value
            assertEquals(1, st.items.size)
            assertTrue(st.stale)
            assertTrue(st.error!!.contains("失败"))
            assertEquals(UiPhase.ERROR, st.errorPhase)
            assertTrue(st.updatedAt != null)
            for (token in listOf("Traceback", "SQLSTATE", "provider", "internal.secret")) {
                assertFalse(st.error!!.contains(token))
            }

            fail = false
            vm.refresh()
            awaitUntil { !vm.state.value.stale && vm.state.value.error == null && !vm.state.value.refreshing }
            st = vm.state.value
            assertEquals(1, st.items.size)
            assertFalse(st.stale)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun savedStateRestoresFilterAndPageSize_andIgnoresNewInitialCategory() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val calls = Collections.synchronizedList(mutableListOf<Array<out Any?>>())
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "listArticles" -> {
                        calls += args!!.copyOf()
                        ok(listOf(summary("a1")), 1)
                    }
                    "sources" -> ok(emptyList<SourceStat>())
                    "industries" -> ok(emptyList<IndustryDef>())
                    else -> error("unexpected $name")
                }
            }
            val handle = SavedStateHandle()
            val first = newVm(api, scope, handle)
            first.ensureInitialized(null)
            awaitUntil { first.state.value.items.size == 1 && !first.state.value.loading }
            val filter = CategoryFilter(
                category = "project_application",
                timeRange = "7d",
                sources = listOf("src-a"),
                industry = "new_materials",
                sort = "value_score_desc",
                pageSize = 20,
            )
            first.applyFilter(filter)
            awaitUntil { !first.state.value.loading && first.state.value.filter == filter }
            assertEquals("project_application", handle.get<String>("category_filter_category"))
            assertEquals(20, handle.get<Int>("category_filter_page_size"))
            assertEquals(listOf("src-a"), handle.get<ArrayList<String>>("category_filter_sources")?.toList())

            val restored = newVm(api, scope, handle)
            assertEquals(filter, restored.state.value.filter)
            restored.ensureInitialized("industry_policy")
            awaitUntil { calls.size >= 2 && restored.state.value.loadedOnce && !restored.state.value.loading }
            assertEquals(filter, restored.state.value.filter)
            val last = calls.last()
            assertEquals("project_application", last[0])
            assertEquals(listOf("src-a"), last[2])
            assertEquals("new_materials", last[3])
            assertEquals("value_score_desc", last[7])
            assertEquals(20, last[8])
            // 过滤条件类目未被初始参数覆盖
            assertTrue(restored.state.value.filter.category != "industry_policy")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun lateOlderResponseIsDiscardedByGeneration() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val gate = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "listArticles" -> {
                        when (calls.incrementAndGet()) {
                            1 -> {
                                runBlocking { gate.await() }
                                ok(listOf(summary("old")), 1)
                            }
                            else -> {
                                assertEquals("project_application", args!![0])
                                ok(listOf(summary("new")), 1)
                            }
                        }
                    }
                    "sources" -> ok(emptyList<SourceStat>())
                    "industries" -> ok(emptyList<IndustryDef>())
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            vm.reload()
            awaitUntil { calls.get() == 1 }
            vm.applyFilter(CategoryFilter(category = "project_application"))
            awaitUntil { vm.state.value.items.singleOrNull()?.articleId == "new" && !vm.state.value.loading }
            gate.complete(Unit)
            delay(80)
            val st = vm.state.value
            assertEquals("new", st.items.single().articleId)
            assertFalse(st.loading)
            assertFalse(st.stale)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun forbiddenAndExpiredEmptyErrorsKeepRetryLabelMatchingRetryAction() {
        // 分类空态错误按钮动作固定为 viewModel.retry()，因此 401/403 也统一显示“重试”
        assertEquals("重试", CATEGORY_ERROR_RETRY_LABEL)
        val forbidden = UiCopy.present(
            loading = false,
            hasContent = false,
            error = null,
            errorMessage = "加载公告失败",
            errorPhase = UiPhase.FORBIDDEN,
        )
        val expired = UiCopy.present(
            loading = false,
            hasContent = false,
            error = null,
            errorMessage = "登录状态已失效，请重新登录",
            errorPhase = UiPhase.SESSION_EXPIRED,
        )
        assertEquals(UiPhase.FORBIDDEN, forbidden.phase)
        assertEquals(UiPhase.SESSION_EXPIRED, expired.phase)
        val appDir = listOf(File("."), File("app"), File("androidapp/app"))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "src/main/java/com/xmsb/app/ui/category/CategoryFragment.kt").isFile }
            ?: error("cannot locate app module")
        val source = File(appDir, "src/main/java/com/xmsb/app/ui/category/CategoryFragment.kt").readText()
        assertTrue(source.contains("setEmptyAction(CATEGORY_ERROR_RETRY_LABEL) { viewModel.retry() }"))
        assertFalse(source.contains("presentation.retryLabel ?: \"重试\""))
    }
}
