package com.xmsb.app.ui.profile

import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.favorite
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.TestSupport.user
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.BatchDeleteItem
import com.xmsb.app.data.model.BatchDeleteRequest
import com.xmsb.app.data.model.BatchDeleteResponse
import com.xmsb.app.data.model.FavoriteResponse
import com.xmsb.app.data.repo.AuthRepository
import com.xmsb.app.data.repo.MeRepository
import com.xmsb.app.data.remote.ApiService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** WP6：收藏旧页数据期间禁止单条/批量/选择 mutation，引导刷新；刷新成功后恢复。 */
class ProfileViewModelStaleMutationTest {

    private val json = TestSupport.json

    private fun newVm(api: ApiService, scope: CoroutineScope): ProfileViewModel {
        val prefs = Prefs(FakeSharedPreferences().prefs)
        prefs.saveSession("tok", user(), json)
        val auth = AuthRepository(api, prefs, json)
        val me = MeRepository(api, json)
        return ProfileViewModel(me, auth, prefs, scopeProvider = { scope })
    }

    @Test
    fun staleFavoritesBlockSelectionAndRemoval_untilRefreshSucceeds() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = false
            val favCalls = AtomicInteger(0)
            val batchCalls = AtomicInteger(0)
            val removeCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        if (fail) throw RuntimeException("Traceback SQLSTATE provider https://internal.secret/x")
                        when (favCalls.incrementAndGet()) {
                            1 -> ok(listOf(favorite("a1"), favorite("a2")), 2)
                            2 -> ok(listOf(favorite("a2")), 1)
                            else -> ok(emptyList(), 0)
                        }
                    }
                    "batchDeleteFavorites" -> {
                        batchCalls.incrementAndGet()
                        val request = args!![0] as BatchDeleteRequest
                        ok(
                            BatchDeleteResponse(
                                favoriteTotal = 0,
                                results = request.articleIds.map {
                                    BatchDeleteItem(articleId = it, status = "removed", removed = true)
                                },
                            ),
                        )
                    }
                    "removeFavorite" -> {
                        removeCalls.incrementAndGet()
                        val id = args!![0] as String
                        ok(FavoriteResponse(articleId = id, favorite = false, removed = true))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 2 && !vm.state.value.favLoading }

            fail = true
            vm.loadFavorites()
            awaitUntil { vm.state.value.favStale && !vm.state.value.favLoading }
            var st = vm.state.value
            assertEquals(2, st.items().size)
            assertNull(st.event) // 加载失败本身不弹操作引导
            assertTrue(st.favError!!.contains("失败"))
            for (token in listOf("Traceback", "SQLSTATE", "provider", "internal.secret")) {
                assertFalse(st.favError!!.contains(token))
            }

            // 选择单选/全选被拒绝并引导刷新
            vm.toggleFavSelect("a1")
            assertTrue(vm.state.value.favSelected.isEmpty())
            assertTrue(vm.state.value.event!!.text.contains("刷新"))
            vm.toggleFavSelectAll()
            assertTrue(vm.state.value.favSelected.isEmpty())

            // 单条/批量取消被拦截：不发任何写请求，不进入在途态
            vm.removeFavorite("a1")
            assertTrue(vm.state.value.event!!.text.contains("刷新"))
            vm.removeSelectedFavorites()
            vm.retryFailedFavorites()
            assertTrue(vm.state.value.favRemoving.isEmpty())
            assertFalse(vm.state.value.favBusy)
            assertEquals(0, batchCalls.get())
            assertEquals(0, removeCalls.get())
            st = vm.state.value
            assertEquals(2, st.favItems.size)
            assertEquals(2, st.favTotal)

            // 刷新成功清除旧数据标记后恢复操作
            fail = false
            vm.loadFavorites()
            awaitUntil { !vm.state.value.favStale && !vm.state.value.favLoading && vm.state.value.favError == null }
            assertEquals(listOf("a2"), vm.state.value.favItems.map { it.articleId })
            vm.toggleFavSelect("a2")
            assertTrue(vm.state.value.favSelected.contains("a2"))
            vm.removeSelectedFavorites()
            awaitUntil {
                !vm.state.value.favBusy && !vm.state.value.favLoading &&
                    vm.state.value.favItems.isEmpty()
            }
            assertEquals(1, batchCalls.get())
            assertEquals(0, removeCalls.get())
            assertFalse(vm.state.value.favStale)
            assertEquals(0, vm.state.value.favTotal)
        } finally {
            scope.cancel()
        }
    }

    private fun ProfileViewModel.UiState.items() = favItems
}
