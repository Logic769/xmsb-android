package com.xmsb.app.ui.notification

import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.data.model.ReadAllResponse
import com.xmsb.app.data.repo.MeRepository
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.UiPhase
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
import java.util.concurrent.atomic.AtomicInteger

/** WP8：通知乐观已读按 repository Result 对账/回滚，逐条重试且不重复扣未读。 */
class NotificationsViewModelTest {

    private val json = TestSupport.json

    private fun item(id: Long, read: Boolean = false): NotificationItem = NotificationItem(
        id = id,
        articleId = "a$id",
        title = "消息 $id",
        message = "内容 $id",
        createdAt = "2026-12-31 10:00:00",
        read = read,
    )

    private fun newVm(api: ApiService, scope: CoroutineScope): Pair<NotificationsViewModel, Prefs> {
        val prefs = Prefs(FakeSharedPreferences().prefs)
        val repo = MeRepository(api, json)
        return NotificationsViewModel(repo, prefs, { scope }) to prefs
    }

    @Test
    fun markRead_success_reconcilesFromServerAndDeduplicatesWhilePending() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val gate = CompletableDeferred<Unit>()
            val markCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "notifications" -> TestSupport.okWithMeta(listOf(item(1), item(2)), 2, 2)
                    "markNotificationRead" -> {
                        markCalls.incrementAndGet()
                        runBlocking { gate.await() }
                        ok(item(1, read = true).copy(readAt = "2026-12-31 10:01:00"))
                    }
                    else -> error("unexpected $name")
                }
            }
            val (vm, prefs) = newVm(api, scope)
            awaitUntil { vm.state.value.items.size == 2 && !vm.state.value.loading }
            assertEquals(2, vm.state.value.unread)
            val first = vm.state.value.items.first()

            vm.markRead(first)
            // 乐观：立即已读、未读 -1、进入 pending
            var st = vm.state.value
            assertTrue(st.items.first { it.id == 1L }.read)
            assertEquals(1, st.unread)
            assertEquals(setOf(1L), st.pendingReadIds)
            assertEquals(1, prefs.notifyLastUnread)
            // 在途重复点击不重复发请求/不重复扣未读
            awaitUntil { markCalls.get() == 1 }
            vm.markRead(first)
            vm.markRead(vm.state.value.items.first { it.id == 1L })
            delay(20)
            assertEquals(1, markCalls.get())
            assertEquals(1, vm.state.value.unread)

            gate.complete(Unit)
            awaitUntil { vm.state.value.pendingReadIds.isEmpty() }
            st = vm.state.value
            assertEquals(1, markCalls.get())
            assertTrue(st.items.first { it.id == 1L }.read)
            assertNotNull(st.items.first { it.id == 1L }.readAt)
            assertEquals(1, st.unread)
            assertTrue(st.readFailures.isEmpty())
            assertEquals(1, prefs.notifyLastUnread)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun markRead_failure_rollsBackUnreadAndItem_thenPerItemRetrySucceeds() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = true
            val markCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "notifications" -> TestSupport.okWithMeta(listOf(item(1), item(2)), 2, 2)
                    "markNotificationRead" -> {
                        markCalls.incrementAndGet()
                        if (fail) throw RuntimeException("network")
                        ok(item(1, read = true))
                    }
                    else -> error("unexpected $name")
                }
            }
            val (vm, prefs) = newVm(api, scope)
            awaitUntil { vm.state.value.items.size == 2 && !vm.state.value.loading }
            vm.markRead(vm.state.value.items.first())
            awaitUntil { vm.state.value.readFailures.containsKey(1L) && vm.state.value.pendingReadIds.isEmpty() }
            var st = vm.state.value
            assertFalse(st.items.first { it.id == 1L }.read) // 回滚乐观已读
            assertEquals(2, st.unread) // 恢复未读数
            assertEquals(2, prefs.notifyLastUnread)
            assertNull(st.items.first { it.id == 1L }.readAt)
            assertNotNull(st.readFailures[1L])
            assertEquals(1, markCalls.get())
            // 失败项重试前不自动重发
            assertEquals(1, markCalls.get())

            fail = false
            vm.retryMarkRead(1L)
            // 重试再次乐观 -1（2→1），成功后保持 1，不重复扣
            awaitUntil { vm.state.value.items.first { it.id == 1L }.read && vm.state.value.pendingReadIds.isEmpty() }
            st = vm.state.value
            assertEquals(2, markCalls.get())
            assertTrue(st.readFailures.isEmpty())
            assertEquals(1, st.unread)
            assertEquals(1, prefs.notifyLastUnread)
            assertTrue(st.items.first { it.id == 2L }.read.not())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun markRead_serverSaysStillUnread_rollsBackOptimisticState() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "notifications" -> TestSupport.okWithMeta(listOf(item(1), item(2)), 2, 2)
                    // repository 成功但服务端实际 read=false（未生效）
                    "markNotificationRead" -> ok(item(1, read = false))
                    else -> error("unexpected $name")
                }
            }
            val (vm, prefs) = newVm(api, scope)
            awaitUntil { vm.state.value.items.size == 2 && !vm.state.value.loading }
            vm.markRead(vm.state.value.items.first())
            awaitUntil { vm.state.value.pendingReadIds.isEmpty() }
            val st = vm.state.value
            assertFalse(st.items.first { it.id == 1L }.read)
            assertEquals(2, st.unread)
            assertEquals(2, prefs.notifyLastUnread)
            assertFalse(st.items.first { it.id == 2L }.read)
            // S8：结果成功但服务端未确认已读时，也必须有逐条失败/重试提示
            assertNotNull(st.readFailures[1L])
            assertTrue(st.readFailures[1L]!!.contains("未确认"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun markAllRead_failureKeepsUnread_andSuccessClearsAll() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = true
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "notifications" -> TestSupport.okWithMeta(listOf(item(1), item(2)), 2, 2)
                    "markAllNotificationsRead" -> {
                        if (fail) throw RuntimeException("network")
                        ok(ReadAllResponse(updated = 2, unread = 0))
                    }
                    else -> error("unexpected $name")
                }
            }
            val (vm, prefs) = newVm(api, scope)
            awaitUntil { vm.state.value.items.size == 2 && !vm.state.value.loading }
            vm.markAllRead()
            awaitUntil { !vm.state.value.readAllBusy && vm.state.value.event != null }
            var st = vm.state.value
            assertEquals(2, st.unread)
            assertTrue(st.items.all { !it.read })
            assertTrue(st.event!!.text.contains("操作失败"))

            fail = false
            vm.markAllRead()
            awaitUntil { vm.state.value.unread == 0 && !vm.state.value.readAllBusy }
            st = vm.state.value
            assertTrue(st.items.all { it.read })
            assertEquals(0, prefs.notifyLastUnread)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun load401_savesTypedErrorPhase_forPermissionSessionUI() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val api = TestSupport.apiProxy { _, _ ->
                com.xmsb.app.data.model.ApiEnvelope<Any>(code = 40101, msg = "登录状态已失效", data = null)
            }
            val (vm, _) = newVm(api, scope)
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            val st = vm.state.value
            assertEquals(UiPhase.SESSION_EXPIRED, st.errorPhase)
            val presentation = UiCopy.present(
                loading = false,
                hasContent = false,
                error = null,
                errorMessage = st.error,
                errorPhase = st.errorPhase,
            )
            assertEquals(UiPhase.SESSION_EXPIRED, presentation.phase)
            assertEquals("重新登录", presentation.retryLabel)
        } finally {
            scope.cancel()
        }
    }
}
