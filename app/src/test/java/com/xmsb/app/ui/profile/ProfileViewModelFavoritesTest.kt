package com.xmsb.app.ui.profile

import androidx.lifecycle.SavedStateHandle
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.favorite
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.TestSupport.user
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.FavoriteItem
import com.xmsb.app.data.model.FavoriteResponse
import com.xmsb.app.data.model.Preferences
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.repo.AuthRepository
import com.xmsb.app.data.repo.MeRepository
import com.xmsb.app.data.remote.ApiService
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** WP8：收藏翻页 pending page、失败保留旧页数据、removed 对账、有效页刷新、限并发去重与失败重试。 */
class ProfileViewModelFavoritesTest {

    private val json = TestSupport.json

    private fun newVm(
        api: ApiService,
        scope: CoroutineScope,
        handle: SavedStateHandle? = null,
    ): ProfileViewModel {
        val prefs = Prefs(FakeSharedPreferences().prefs)
        prefs.saveSession("tok", user(), json)
        val auth = AuthRepository(api, prefs, json)
        val me = MeRepository(api, json)
        return ProfileViewModel(me, auth, prefs, handle = handle, scopeProvider = { scope })
    }

    private fun favoritesPage(ids: List<String>, total: Int): ApiEnvelope<List<FavoriteItem>> =
        ok(ids.map { favorite(it) }, total)

    @Test
    fun pendingPage_doesNotChangeDisplayedPageUntilSuccess() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val page2Gate = CompletableDeferred<Unit>()
            val pageCalls = mutableListOf<Pair<Int, Int>>()
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        val limit = args!![0] as Int
                        val offset = args[1] as Int
                        pageCalls += limit to offset
                        if (offset >= 20) {
                            runBlocking { page2Gate.await() }
                            favoritesPage((1..10).map { "p2-$it" }, 30)
                        } else {
                            favoritesPage((1..20).map { "p1-$it" }, 30)
                        }
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 20 && !vm.state.value.favLoading }
            assertEquals(1, vm.state.value.favPage)
            assertEquals(30, vm.state.value.favTotal)

            vm.changeFavPage(2)
            awaitUntil { vm.state.value.favPendingPage == 2 && vm.state.value.favLoading }
            // 请求未成功前：显示页、旧列表、总数都不变
            assertEquals(1, vm.state.value.favPage)
            assertEquals("p1-1", vm.state.value.favItems.first().articleId)
            assertEquals(20, vm.state.value.favItems.size)
            assertEquals(30, vm.state.value.favTotal)
            awaitUntil { pageCalls.size == 2 }
            assertEquals(listOf(20 to 20), pageCalls.drop(1))

            page2Gate.complete(Unit)
            awaitUntil { vm.state.value.favPage == 2 && vm.state.value.favItems.size == 10 && !vm.state.value.favLoading }
            assertEquals("p2-1", vm.state.value.favItems.first().articleId)
            assertNull(vm.state.value.favPendingPage)
            assertFalse(vm.state.value.favStale)
            assertNull(vm.state.value.favError)
            assertNotNull(vm.state.value.favUpdatedAt)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedPageChange_keepsOldListPageAndMarksStale_thenRetrySucceeds() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var failPage2 = true
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        val offset = args!![1] as Int
                        if (offset >= 20) {
                            if (failPage2) throw RuntimeException("offline")
                            favoritesPage((1..10).map { "p2-$it" }, 30)
                        } else {
                            favoritesPage((1..20).map { "p1-$it" }, 30)
                        }
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 20 && !vm.state.value.favLoading }
            vm.changeFavPage(2)
            awaitUntil { vm.state.value.favError != null && !vm.state.value.favLoading }
            var st = vm.state.value
            assertEquals(1, st.favPage) // 旧显示页不变
            assertEquals(20, st.favItems.size)
            assertEquals("p1-1", st.favItems.first().articleId)
            assertEquals(2, st.favPendingPage) // 保留失败目标供重试
            assertTrue(st.favStale)
            assertTrue(st.favError!!.contains("失败") || st.favError!!.contains("数据解析"))

            failPage2 = false
            vm.loadFavorites()
            awaitUntil { vm.state.value.favPage == 2 && vm.state.value.favItems.size == 10 && !vm.state.value.favLoading }
            st = vm.state.value
            assertFalse(st.favStale)
            assertNull(st.favError)
            assertNull(st.favPendingPage)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun removeFavorites_usesServerRemovedFlag_andRefreshesValidPage() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val refreshGate = CompletableDeferred<Unit>()
            val favCalls = AtomicInteger(0)
            val removals = ConcurrentHashMap<String, Boolean>()
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        val call = favCalls.incrementAndGet()
                        if (call == 1) {
                            favoritesPage((1..20).map { "a$it" }, 30)
                        } else {
                            runBlocking { refreshGate.await() }
                            // 服务端实际：a1 已删；a2 仍在（removed=false 不扣数）；总 29
                            val ids = (2..21).map { "a$it" }
                            favoritesPage(ids, 29)
                        }
                    }
                    "removeFavorite" -> {
                        val id = args!![0] as String
                        val removed = if (id == "a1") true else false
                        removals[id] = removed
                        ok(FavoriteResponse(articleId = id, favorite = false, removed = removed))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 20 && !vm.state.value.favLoading }
            vm.removeFavorites(listOf("a1", "a2"))
            awaitUntil { vm.state.value.favRemoving.isEmpty() && vm.state.value.favLoading }
            // 刷新尚未返回：只按 removed=true 扣 1；a2(removed=false) 不扣、不移除
            var st = vm.state.value
            assertEquals(29, st.favTotal)
            assertTrue(st.favItems.none { it.articleId == "a1" })
            assertTrue(st.favItems.any { it.articleId == "a2" })
            refreshGate.complete(Unit)
            awaitUntil { !vm.state.value.favLoading && vm.state.value.favTotal == 29 && vm.state.value.favItems.size == 20 }
            st = vm.state.value
            assertEquals((2..21).toList(), st.favItems.map { it.articleId.removePrefix("a").toInt() })
            assertFalse(st.favStale)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun removingLastItemOnLastPage_refreshesBackToValidPage() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val favCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        val call = favCalls.incrementAndGet()
                        val offset = args!![1] as Int
                        when {
                            call == 1 -> favoritesPage((1..20).map { "a$it" }, 21)
                            call == 2 -> favoritesPage(listOf("a21"), 21)
                            else -> favoritesPage((1..20).map { "a$it" }, 20)
                        }
                    }
                    "removeFavorite" -> ok(FavoriteResponse(args!![0] as String, favorite = false, removed = true))
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 20 && !vm.state.value.favLoading }
            vm.changeFavPage(2)
            awaitUntil { vm.state.value.favPage == 2 && vm.state.value.favItems.size == 1 && !vm.state.value.favLoading }
            vm.removeFavorite("a21")
            awaitUntil { vm.state.value.favPage == 1 && vm.state.value.favItems.size == 20 && vm.state.value.favTotal == 20 && !vm.state.value.favLoading }
            assertTrue(vm.state.value.favStale.not())
            assertEquals(3, favCalls.get())
            assertEquals("a1", vm.state.value.favItems.first().articleId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun batchRemove_boundsConcurrencyAndDeduplicatesIds() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val favCalls = AtomicInteger(0)
            val active = AtomicInteger(0)
            val maxActive = AtomicInteger(0)
            val calls = ConcurrentHashMap<String, AtomicInteger>()
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        if (favCalls.incrementAndGet() == 1) favoritesPage((1..6).map { "r$it" }, 6)
                        else favoritesPage(emptyList(), 0)
                    }
                    "removeFavorite" -> {
                        val id = args!![0] as String
                        calls.computeIfAbsent(id) { AtomicInteger(0) }.incrementAndGet()
                        val now = active.incrementAndGet()
                        maxActive.updateAndGet { maxOf(it, now) }
                        try {
                            runBlocking { delay(40) }
                        } finally {
                            active.decrementAndGet()
                        }
                        ok(FavoriteResponse(id, favorite = false, removed = true))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 6 && !vm.state.value.favLoading }
            vm.removeFavorites(listOf("r1", "r1", "r2", "r3", "r4", "r5", "r6"))
            // 在途去重：重复点击同一个 ID 不再发第二次请求
            vm.removeFavorite("r2")
            awaitUntil { vm.state.value.favTotal == 0 && vm.state.value.favItems.isEmpty() && !vm.state.value.favLoading && vm.state.value.favRemoving.isEmpty() }
            assertTrue("并发应受限，实际 ${maxActive.get()}", maxActive.get() <= ProfileViewModel.MAX_REMOVE_CONCURRENCY)
            assertTrue("应有并发，实际 ${maxActive.get()}", maxActive.get() >= 2)
            assertEquals(1, calls["r1"]!!.get())
            assertEquals(1, calls["r2"]!!.get())
            assertEquals(6, calls.size)
            assertTrue(vm.state.value.favRemoveFailed.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedRemoval_keepsItemAndTotal_thenPerItemRetrySucceeds() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var failA1 = true
            val removals = AtomicInteger(0)
            val favCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        if (favCalls.incrementAndGet() == 1) favoritesPage((1..20).map { "a$it" }, 20)
                        else favoritesPage((2..20).map { "a$it" }, 19)
                    }
                    "removeFavorite" -> {
                        val id = args!![0] as String
                        removals.incrementAndGet()
                        if (id == "a1" && failA1) throw RuntimeException("network down")
                        ok(FavoriteResponse(id, favorite = false, removed = true))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 20 && !vm.state.value.favLoading }
            vm.removeFavorite("a1")
            awaitUntil { vm.state.value.favRemoveFailed.containsKey("a1") && !vm.state.value.favBusy }
            var st = vm.state.value
            assertEquals(20, st.favTotal)
            assertEquals(20, st.favItems.size)
            assertTrue(st.favItems.any { it.articleId == "a1" })
            assertEquals(1, removals.get()) // 失败不自动刷新、不重复发送

            failA1 = false
            vm.retryFailedFavorites()
            awaitUntil { vm.state.value.favTotal == 19 && vm.state.value.favItems.none { it.articleId == "a1" } && !vm.state.value.favLoading }
            st = vm.state.value
            assertTrue(st.favRemoveFailed.isEmpty())
            assertEquals(2, removals.get())
            assertFalse(st.favStale)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun savedState_restoresTabPageAndSize_forProcessRecreation() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val favRequests = mutableListOf<Pair<Int, Int>>()
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "favorites" -> {
                        val limit = args!![0] as Int
                        val offset = args[1] as Int
                        favRequests += limit to offset
                        favoritesPage(listOf("p2-1"), 30)
                    }
                    "history" -> ok(emptyList<Any>(), 0)
                    "preferences" -> ok(Preferences(industries = listOf("it"), pushEnabled = true, digestTime = "09:00"))
                    "industries" -> ok(emptyList<IndustryDef>())
                    else -> error("unexpected $name")
                }
            }
            val handle = SavedStateHandle(
                mapOf(
                    "profile_tab" to ProfileViewModel.TAB_SETTINGS,
                    "profile_panel_open" to true,
                    "profile_fav_page" to 2,
                    "profile_fav_page_size" to 10,
                    "profile_hist_page" to 1,
                    "profile_hist_page_size" to 10,
                ),
            )
            val vm = newVm(api, scope, handle)
            awaitUntil { vm.state.value.favItems.isNotEmpty() && !vm.state.value.favLoading && vm.state.value.prefLoaded }
            val st = vm.state.value
            assertEquals(ProfileViewModel.TAB_SETTINGS, st.tab)
            assertTrue(st.panelOpen)
            assertEquals(2, st.favPage)
            assertEquals(10, st.favPageSize)
            assertEquals(10, st.histPageSize)
            assertEquals(listOf(10 to 10), favRequests)
            // 后续翻页/切 tab 会写回 SavedStateHandle
            vm.selectTab(ProfileViewModel.TAB_FAVORITES, fromParent = true)
            assertEquals(ProfileViewModel.TAB_FAVORITES, handle.get<Int>("profile_tab"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun removalCancelsPendingPage_andIfAllFail_pendingIsClearedNotStuck() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val page2Gate = CompletableDeferred<Unit>()
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        val offset = args!![1] as Int
                        if (offset >= 20) {
                            runBlocking { page2Gate.await() }
                            favoritesPage((1..10).map { "p2-$it" }, 30)
                        } else {
                            favoritesPage((1..20).map { "p1-$it" }, 30)
                        }
                    }
                    "removeFavorite" -> throw RuntimeException("network down")
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 20 && !vm.state.value.favLoading }
            vm.changeFavPage(2)
            awaitUntil { vm.state.value.favPendingPage == 2 && vm.state.value.favLoading }

            // 删除开始会取消在途翻页；即使删除全部失败，也不能留下 pending 卡住翻页
            vm.removeFavorite("p1-1")
            awaitUntil {
                vm.state.value.favRemoveFailed.containsKey("p1-1") &&
                    !vm.state.value.favLoading && !vm.state.value.favBusy
            }
            var st = vm.state.value
            assertNull(st.favPendingPage)
            assertNull(st.favPendingPageSize)
            assertEquals(1, st.favPage)
            assertEquals(20, st.favItems.size)

            page2Gate.complete(Unit)
            delay(40)
            assertEquals(1, vm.state.value.favPage) // 迟到旧页响应被 seq 丢弃
            assertNull(vm.state.value.favPendingPage)

            // 现在可以正常继续翻页（未被卡死）
            vm.changeFavPage(2)
            awaitUntil { vm.state.value.favPage == 2 && vm.state.value.favItems.size == 10 && !vm.state.value.favLoading }
            assertEquals("p2-1", vm.state.value.favItems.first().articleId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun failedPageSize_canBeAbandonedByReselectingCurrentDisplayedSize() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        val limit = args!![0] as Int
                        val offset = args[1] as Int
                        if (limit == 10) {
                            throw RuntimeException("size change failed")
                        } else if (offset == 0) {
                            favoritesPage((1..20).map { "p1-$it" }, 30)
                        } else {
                            favoritesPage((1..10).map { "p2-$it" }, 30)
                        }
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 20 && !vm.state.value.favLoading }
            vm.changeFavPageSize(10)
            awaitUntil { vm.state.value.favError != null && !vm.state.value.favLoading }
            var st = vm.state.value
            assertEquals(10, st.favPendingPageSize)
            assertEquals(20, st.favPageSize) // 失败不改显示尺寸
            assertEquals(20, st.favItems.size)

            // 再点当前显示尺寸 20：放弃失败目标，恢复可翻页状态
            vm.changeFavPageSize(20)
            st = vm.state.value
            assertNull(st.favPendingPageSize)
            assertNull(st.favPendingPage)
            assertNull(st.favError)
            assertEquals(20, st.favPageSize)
            assertFalse(st.favLoading)

            vm.changeFavPage(2)
            awaitUntil { vm.state.value.favPage == 2 && vm.state.value.favItems.size == 10 && !vm.state.value.favLoading }
            assertEquals("p2-1", vm.state.value.favItems.first().articleId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun closePanel_backStackBranch_persistsRestoredTab() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "me" -> ok(user())
                    "favorites" -> favoritesPage(emptyList(), 0)
                    "history" -> ok(emptyList<Any>(), 0)
                    "preferences" -> ok(Preferences(industries = listOf("it"), pushEnabled = true, digestTime = "09:00"))
                    "industries" -> ok(emptyList<IndustryDef>())
                    else -> error("unexpected $name")
                }
            }
            val handle = SavedStateHandle()
            val vm = newVm(api, scope, handle)
            awaitUntil { !vm.state.value.favLoading && !vm.state.value.histLoading }
            vm.selectTab(ProfileViewModel.TAB_SOFTWARE)
            vm.selectTab(ProfileViewModel.TAB_SETTINGS, fromParent = true)
            assertEquals(ProfileViewModel.TAB_SETTINGS, handle.get<Int>("profile_tab"))

            vm.closePanel() // backStack 回到软件设置
            assertEquals(ProfileViewModel.TAB_SOFTWARE, vm.state.value.tab)
            assertTrue(vm.state.value.panelOpen)
            assertEquals(ProfileViewModel.TAB_SOFTWARE, handle.get<Int>("profile_tab"))
            assertEquals(true, handle.get<Boolean>("profile_panel_open"))
        } finally {
            scope.cancel()
        }
    }
}
