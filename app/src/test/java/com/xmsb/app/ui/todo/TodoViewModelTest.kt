package com.xmsb.app.ui.todo

import androidx.lifecycle.SavedStateHandle
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.ui.common.UiPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

/** WP6：TodoViewModel generation/迟到丢弃、stale 保留、safe 错误与 SavedState 恢复。 */
class TodoViewModelTest {

    private val json = TestSupport.json

    private fun item(id: String, daysLeft: Int = 2): TodoItem = TodoItem(
        articleId = id,
        title = "待办 $id",
        deadline = "2027-01-10",
        daysLeft = daysLeft,
    )

    private fun repo(api: ApiService) = ArticleRepository(api, api, json)

    private fun newVm(api: ApiService, scope: CoroutineScope, handle: SavedStateHandle? = null) =
        TodoViewModel(repo(api), handle, json, { scope })

    @Test
    fun failureKeepsOldItemsMarksStale_andUsesSafeCopy() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = false
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("todos", name)
                if (fail) throw RuntimeException("Traceback SQLSTATE provider https://internal.secret/x")
                ok(listOf(item("a1")), 1)
            }
            val vm = newVm(api, scope)
            vm.load()
            awaitUntil { vm.state.value.items.size == 1 && !vm.state.value.loading && !vm.state.value.refreshing }
            assertFalse(vm.state.value.stale)
            assertNotNull(vm.state.value.updatedAt)

            fail = true
            vm.load()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading && !vm.state.value.refreshing }
            var st = vm.state.value
            assertEquals(1, st.items.size)
            assertTrue(st.stale)
            assertTrue(st.error!!.contains("失败"))
            assertEquals(UiPhase.ERROR, st.errorPhase)
            for (token in listOf("Traceback", "SQLSTATE", "provider", "internal.secret")) {
                assertFalse(st.error!!.contains(token))
            }

            fail = false
            vm.load()
            awaitUntil { !vm.state.value.stale && vm.state.value.error == null && !vm.state.value.refreshing }
            st = vm.state.value
            assertEquals(1, st.items.size)
            assertFalse(st.stale)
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
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("todos", name)
                when (calls.incrementAndGet()) {
                    1 -> {
                        runBlocking { gate.await() }
                        ok(listOf(item("old")), 5)
                    }
                    else -> ok(listOf(item("new")), 1)
                }
            }
            val vm = newVm(api, scope)
            vm.load()
            awaitUntil { calls.get() == 1 }
            vm.load()
            awaitUntil { vm.state.value.items.singleOrNull()?.articleId == "new" && !vm.state.value.refreshing && !vm.state.value.loading }
            gate.complete(Unit)
            delay(80)
            val st = vm.state.value
            assertEquals("new", st.items.single().articleId)
            assertEquals(1, st.total)
            assertFalse(st.loading)
            assertFalse(st.refreshing)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun savedStateRestoresItemsTotalUpdatedAtAndScroll_forProcessRecreation() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("todos", name)
                ok(listOf(item("a1"), item("a2")), 2)
            }
            val handle = SavedStateHandle()
            val first = newVm(api, scope, handle)
            first.load()
            awaitUntil { first.state.value.items.size == 2 && !first.state.value.loading }
            first.setScrollPosition(3)
            assertEquals(3, handle.get<Int>("todo_scroll"))
            awaitUntil { !handle.get<String>("todo_items_json").isNullOrBlank() }
            assertNotNull(handle.get<String>("todo_items_json"))
            assertEquals(2, handle.get<Int>("todo_total"))

            val restored = newVm(api, scope, handle)
            val st = restored.state.value
            assertEquals(listOf("a1", "a2"), st.items.map { it.articleId })
            assertEquals(2, st.total)
            assertEquals(3, st.scrollPosition)
            assertNotNull(st.updatedAt)
            assertTrue(st.loadedOnce)
            assertFalse(st.loading)
        } finally {
            scope.cancel()
        }
    }
}
