package com.xmsb.app.ui.admin

import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.TestSupport.okWithMeta
import com.xmsb.app.data.model.AdminSite
import com.xmsb.app.data.model.AdminCreatedUser
import com.xmsb.app.data.model.AdminDeletedSite
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.User
import com.xmsb.app.data.repo.AdminRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** WP6：管理台列表 stale 期间阻止写操作/引导先刷新，错误文案 user-safe；刷新成功后恢复。 */
class AdminStaleGuardTest {

    private val json = TestSupport.json

    private fun site(): AdminSite = AdminSite(
        name = "site-a",
        listUrl = "https://example.com/list",
        category = "industry_policy",
        region = "全国",
        timezone = "Asia/Shanghai",
        itemXpath = "//li",
        titleXpath = ".//a",
        urlXpath = ".//a/@href",
        enabled = true,
    )

    @Test
    fun usersEmptyFailureIsStale_andBlocksAllWrites() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = true
            val createCalls = AtomicInteger(0)
            val updateCalls = AtomicInteger(0)
            val resetCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminUsers" -> {
                        if (fail) throw RuntimeException("backend down")
                        okWithMeta(emptyList<User>(), 0, 0)
                    }
                    "adminCreateUser" -> {
                        createCalls.incrementAndGet()
                        error("stale 期间不应创建账号")
                    }
                    "adminUpdateUser" -> {
                        updateCalls.incrementAndGet()
                        error("stale 期间不应更新账号")
                    }
                    "adminResetPassword" -> {
                        resetCalls.incrementAndGet()
                        error("stale 期间不应重置密码")
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminUsersViewModel(AdminRepository(api, json), selfUserId = 1, scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminUsersEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            var st = vm.state.value
            assertTrue("空列表首次加载失败也必须 stale", st.stale)
            assertTrue(st.items.isEmpty())
            val form = AdminUserForm(username = "synthetic-user", role = "user")
            assertEquals(AdminUsersViewModel.STALE_WRITE_MESSAGE, vm.submitCreateUser(form))
            val user = TestSupport.user(id = 2, username = "alice")
            vm.changeRole(user, "admin")
            vm.toggleStatus(user)
            vm.resetPassword(user)
            awaitUntil { events.count { it is AdminUsersEvent.ActionError } == 3 }
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, resetCalls.get())

            // 成功空列表后再次失败：仍必须 stale=true
            fail = false
            vm.refresh()
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            assertTrue(vm.state.value.items.isEmpty())
            fail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            st = vm.state.value
            assertTrue("成功空列表后刷新失败也必须 stale", st.stale)
            assertEquals(AdminUsersViewModel.STALE_WRITE_MESSAGE, vm.submitCreateUser(form))
            vm.toggleStatus(user)
            awaitUntil { events.count { it is AdminUsersEvent.ActionError } == 4 }
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, resetCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sitesEmptyFailureIsStale_andBlocksAllWrites() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = true
            val createCalls = AtomicInteger(0)
            val updateCalls = AtomicInteger(0)
            val deleteCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminSites" -> {
                        if (fail) throw RuntimeException("backend down")
                        okWithMeta(emptyList<AdminSite>(), 0, 0)
                    }
                    "adminCreateSite" -> {
                        createCalls.incrementAndGet()
                        error("stale 期间不应新增站点")
                    }
                    "adminUpdateSite" -> {
                        updateCalls.incrementAndGet()
                        error("stale 期间不应更新站点")
                    }
                    "adminDeleteSite" -> {
                        deleteCalls.incrementAndGet()
                        error("stale 期间不应删除站点")
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminSitesViewModel(AdminRepository(api, json), scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminSitesEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            var st = vm.state.value
            assertTrue("空列表首次加载失败也必须 stale", st.stale)
            assertTrue(st.sites.isEmpty())
            val form = AdminSiteForm(name = "demo", listUrl = "https://example.com/list")
            assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, vm.submitSite(form, null))
            assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, vm.submitSite(form, site()))
            vm.toggleSite(site())
            vm.deleteSite(site())
            awaitUntil { events.count { it is AdminSitesEvent.ActionError } == 2 }
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, deleteCalls.get())

            // 成功空列表后再次失败：仍必须 stale=true
            fail = false
            vm.refresh()
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            assertTrue(vm.state.value.sites.isEmpty())
            fail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            st = vm.state.value
            assertTrue("成功空列表后刷新失败也必须 stale", st.stale)
            assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, vm.submitSite(form, null))
            vm.toggleSite(site())
            awaitUntil { events.count { it is AdminSitesEvent.ActionError } == 3 }
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, deleteCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sitesStaleRefreshBlocksWrites_andSanitizesError() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = false
            val createCalls = AtomicInteger(0)
            val updateCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminSites" -> {
                        if (fail) throw RuntimeException("Traceback SQLSTATE provider https://internal.secret/x")
                        okWithMeta(listOf(site()), 1, 0)
                    }
                    "adminCreateSite" -> {
                        createCalls.incrementAndGet()
                        ok(site())
                    }
                    "adminUpdateSite" -> {
                        updateCalls.incrementAndGet()
                        ok(site())
                    }
                    else -> error("stale 期间不应请求 $name")
                }
            }
            val vm = AdminSitesViewModel(AdminRepository(api, json), scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminSitesEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            vm.refresh()
            awaitUntil { vm.state.value.sites.size == 1 && !vm.state.value.loading }
            assertFalse(vm.state.value.stale)

            fail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            var st = vm.state.value
            assertTrue(st.stale)
            assertEquals(1, st.sites.size)
            assertTrue(st.error!!.contains("失败"))
            for (token in listOf("Traceback", "SQLSTATE", "provider", "internal.secret")) {
                assertFalse(st.error!!.contains(token))
            }

            val form = AdminSiteForm(name = "demo", listUrl = "https://example.com/list")
            assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, vm.submitSite(form, null))
            vm.toggleSite(site())
            vm.deleteSite(site())
            awaitUntil { events.count { it is AdminSitesEvent.ActionError } == 2 }
            assertTrue(events.filterIsInstance<AdminSitesEvent.ActionError>().all { it.message.contains("刷新") })
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())

            fail = false
            vm.refresh()
            awaitUntil { !vm.state.value.stale && vm.state.value.error == null && !vm.state.value.loading }
            assertNull(vm.submitSite(form, null))
            awaitUntil { createCalls.get() == 1 }
            awaitUntil { vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale }
            assertNull(vm.submitSite(form, site()))
            awaitUntil { updateCalls.get() == 1 && vm.state.value.inFlight.isEmpty() && !vm.state.value.loading }
            assertEquals(1, createCalls.get())
            assertEquals(1, updateCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun usersStaleRefreshBlocksWrites_andRecoversAfterRefresh() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = false
            val updateCalls = AtomicInteger(0)
            val createCalls = AtomicInteger(0)
            val user = TestSupport.user(id = 2, username = "alice")
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminUsers" -> {
                        if (fail) throw RuntimeException("Traceback SQLSTATE provider https://internal.secret/x")
                        okWithMeta(listOf(user), 1, 0)
                    }
                    "adminUpdateUser" -> {
                        updateCalls.incrementAndGet()
                        ok(user.copy(role = "admin"))
                    }
                    "adminCreateUser" -> {
                        createCalls.incrementAndGet()
                        ok(AdminCreatedUser(id = 9, username = "bob", role = "user", status = "active"))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminUsersViewModel(AdminRepository(api, json), selfUserId = 1, scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminUsersEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            vm.refresh()
            awaitUntil { vm.state.value.items.size == 1 && !vm.state.value.loading }
            assertFalse(vm.state.value.stale)

            fail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            var st = vm.state.value
            assertTrue(st.stale)
            assertEquals(1, st.items.size)
            assertTrue(st.error!!.contains("失败"))
            assertFalse(st.error!!.contains("SQLSTATE"))

            assertEquals(
                AdminUsersViewModel.STALE_WRITE_MESSAGE,
                vm.submitCreateUser(AdminUserForm(username = "bob", role = "user")),
            )
            vm.changeRole(user, "admin")
            vm.toggleStatus(user)
            vm.resetPassword(user)
            awaitUntil { events.count { it is AdminUsersEvent.ActionError } == 3 }
            assertTrue(events.filterIsInstance<AdminUsersEvent.ActionError>().all { it.message.contains("刷新") })
            assertEquals(0, updateCalls.get())
            assertEquals(0, createCalls.get())

            fail = false
            vm.refresh()
            awaitUntil { !vm.state.value.stale && vm.state.value.error == null && !vm.state.value.loading }
            vm.toggleStatus(user)
            awaitUntil {
                updateCalls.get() == 1 &&
                    vm.state.value.inFlight.isEmpty() &&
                    !vm.state.value.loading &&
                    events.any { it is AdminUsersEvent.Toast }
            }
            assertEquals(1, updateCalls.get())
            val toast = events.filterIsInstance<AdminUsersEvent.Toast>().single()
            assertTrue(toast.message.contains("已禁用账号"))
            assertTrue(vm.state.value.inFlight.isEmpty())
            assertNull(vm.submitCreateUser(AdminUserForm(username = "bob", role = "user")))
            awaitUntil { createCalls.get() == 1 }
            awaitUntil { vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale }
            assertEquals(1, createCalls.get())
            assertTrue(events.any { it is AdminUsersEvent.Created })
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sitesRetryKeepsStaleTrueWhileLoadingUntilRefreshSucceeds() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = false
            var gate: CompletableDeferred<Unit>? = null
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("adminSites", name)
                gate?.let { runBlocking { it.await() } }
                if (fail) throw RuntimeException("Traceback SQLSTATE provider https://internal.secret/x")
                okWithMeta(listOf(site()), 1, 0)
            }
            val vm = AdminSitesViewModel(AdminRepository(api, json), scopeProvider = { scope })
            vm.refresh()
            awaitUntil { vm.state.value.sites.size == 1 && !vm.state.value.loading }
            assertFalse(vm.state.value.stale)

            fail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            assertTrue(vm.state.value.stale)

            // 重试加载期间 error 清空但 stale 保留：新增入口必须继续禁用
            fail = false
            gate = CompletableDeferred()
            vm.refresh()
            awaitUntil { vm.state.value.loading }
            val retrying = vm.state.value
            assertTrue("刷新成功前 stale 必须保持", retrying.stale)
            assertNull(retrying.error)

            gate.complete(Unit)
            awaitUntil { !vm.state.value.loading && !vm.state.value.stale }
            assertNull(vm.state.value.error)
            assertEquals(1, vm.state.value.sites.size)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun usersLoadingBlocksAllWrites_untilSuccessfulRefresh() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var gate: CompletableDeferred<Unit>? = null
            val readCalls = AtomicInteger(0)
            val createCalls = AtomicInteger(0)
            val updateCalls = AtomicInteger(0)
            val resetCalls = AtomicInteger(0)
            val user = TestSupport.user(id = 2, username = "alice")
            val form = AdminUserForm(username = "synthetic-user", role = "user")
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminUsers" -> {
                        readCalls.incrementAndGet()
                        val g = gate
                        if (g != null) runBlocking { g.await() }
                        okWithMeta(emptyList<User>(), 0, 0)
                    }
                    "adminCreateUser" -> {
                        createCalls.incrementAndGet()
                        ok(AdminCreatedUser(id = 9, username = "synthetic-user", role = "user", status = "active"))
                    }
                    "adminUpdateUser" -> {
                        updateCalls.incrementAndGet()
                        ok(user.copy(role = "admin"))
                    }
                    "adminResetPassword" -> {
                        resetCalls.incrementAndGet()
                        ok(com.xmsb.app.data.model.AdminResetPasswordResponse(userId = 2, temporaryPassword = "x"))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminUsersViewModel(AdminRepository(api, json), selfUserId = 1, scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminUsersEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            // 初始 loading=true：新增/行内写全部由 VM 独立拦截
            assertTrue(vm.state.value.loading)
            assertEquals(AdminUsersViewModel.STALE_WRITE_MESSAGE, vm.submitCreateUser(form))
            vm.changeRole(user, "admin")
            vm.toggleStatus(user)
            vm.resetPassword(user)
            awaitUntil { events.count { it is AdminUsersEvent.ActionError } == 3 }
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, resetCalls.get())

            val firstGate = CompletableDeferred<Unit>()
            gate = firstGate
            vm.refresh()
            awaitUntil { readCalls.get() == 1 }
            assertTrue(vm.state.value.loading)
            assertEquals(AdminUsersViewModel.STALE_WRITE_MESSAGE, vm.submitCreateUser(form))
            gate = null
            firstGate.complete(Unit)
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            assertTrue(vm.state.value.items.isEmpty())
            assertNull(vm.submitCreateUser(form))
            awaitUntil { createCalls.get() == 1 }
            awaitUntil { vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale }
            assertEquals(1, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, resetCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sitesLoadingBlocksAllWrites_untilSuccessfulRefresh() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var gate: CompletableDeferred<Unit>? = null
            val readCalls = AtomicInteger(0)
            val createCalls = AtomicInteger(0)
            val updateCalls = AtomicInteger(0)
            val deleteCalls = AtomicInteger(0)
            val form = AdminSiteForm(name = "demo", listUrl = "https://example.com/list")
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminSites" -> {
                        readCalls.incrementAndGet()
                        val g = gate
                        if (g != null) runBlocking { g.await() }
                        okWithMeta(emptyList<AdminSite>(), 0, 0)
                    }
                    "adminCreateSite" -> {
                        createCalls.incrementAndGet()
                        ok(site())
                    }
                    "adminUpdateSite" -> {
                        updateCalls.incrementAndGet()
                        ok(site())
                    }
                    "adminDeleteSite" -> {
                        deleteCalls.incrementAndGet()
                        ok(AdminDeletedSite(name = "site-a", deleted = true))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminSitesViewModel(AdminRepository(api, json), scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminSitesEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            assertTrue(vm.state.value.loading)
            assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, vm.submitSite(form, null))
            vm.toggleSite(site())
            vm.deleteSite(site())
            awaitUntil { events.count { it is AdminSitesEvent.ActionError } == 2 }
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, deleteCalls.get())

            val firstGate = CompletableDeferred<Unit>()
            gate = firstGate
            vm.refresh()
            awaitUntil { readCalls.get() == 1 }
            assertTrue(vm.state.value.loading)
            assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, vm.submitSite(form, null))
            gate = null
            firstGate.complete(Unit)
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            assertTrue(vm.state.value.sites.isEmpty())
            assertNull(vm.submitSite(form, null))
            awaitUntil { createCalls.get() == 1 }
            awaitUntil { vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale }
            assertEquals(1, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, deleteCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun usersRetryFailureKeepsStale_andBlocksWrites() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = false
            var gate: CompletableDeferred<Unit>? = null
            val readCalls = AtomicInteger(0)
            val createCalls = AtomicInteger(0)
            val updateCalls = AtomicInteger(0)
            val user = TestSupport.user(id = 2, username = "alice")
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminUsers" -> {
                        readCalls.incrementAndGet()
                        val g = gate
                        if (g != null) runBlocking { g.await() }
                        if (fail) throw RuntimeException("backend down")
                        okWithMeta(listOf(user), 1, 0)
                    }
                    "adminCreateUser" -> {
                        createCalls.incrementAndGet()
                        ok(AdminCreatedUser(id = 9, username = "bob", role = "user", status = "active"))
                    }
                    "adminUpdateUser" -> {
                        updateCalls.incrementAndGet()
                        ok(user.copy(status = "disabled"))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminUsersViewModel(AdminRepository(api, json), selfUserId = 1, scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminUsersEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            vm.refresh()
            awaitUntil { vm.state.value.items.size == 1 && !vm.state.value.loading && !vm.state.value.stale }

            fail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            assertTrue(vm.state.value.stale)

            fail = false
            val retryGate = CompletableDeferred<Unit>()
            gate = retryGate
            vm.retry()
            awaitUntil { readCalls.get() == 3 }
            val retrying = vm.state.value
            assertTrue("重试中 loading=true", retrying.loading)
            assertTrue("重试中 stale 必须保留", retrying.stale)
            assertNull("重试清空 error", retrying.error)
            val form = AdminUserForm(username = "bob", role = "user")
            assertEquals(AdminUsersViewModel.STALE_WRITE_MESSAGE, vm.submitCreateUser(form))
            vm.toggleStatus(user)
            awaitUntil { events.count { it is AdminUsersEvent.ActionError } == 1 }
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())

            fail = true
            gate = null
            retryGate.complete(Unit)
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            val failedAgain = vm.state.value
            assertTrue("重试再次失败仍 stale", failedAgain.stale)
            assertTrue(failedAgain.error != null)
            assertEquals(AdminUsersViewModel.STALE_WRITE_MESSAGE, vm.submitCreateUser(form))
            assertEquals(0, createCalls.get())

            fail = false
            vm.refresh()
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            assertNull(vm.submitCreateUser(form))
            awaitUntil { createCalls.get() == 1 }
            awaitUntil { vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale }
            assertEquals(1, createCalls.get())
            assertEquals(0, updateCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sitesRetryFailureKeepsStale_andBlocksWrites() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = false
            var gate: CompletableDeferred<Unit>? = null
            val readCalls = AtomicInteger(0)
            val createCalls = AtomicInteger(0)
            val updateCalls = AtomicInteger(0)
            val deleteCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminSites" -> {
                        readCalls.incrementAndGet()
                        val g = gate
                        if (g != null) runBlocking { g.await() }
                        if (fail) throw RuntimeException("backend down")
                        okWithMeta(listOf(site()), 1, 0)
                    }
                    "adminCreateSite" -> {
                        createCalls.incrementAndGet()
                        ok(site())
                    }
                    "adminUpdateSite" -> {
                        updateCalls.incrementAndGet()
                        ok(site())
                    }
                    "adminDeleteSite" -> {
                        deleteCalls.incrementAndGet()
                        ok(AdminDeletedSite(name = "site-a", deleted = true))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminSitesViewModel(AdminRepository(api, json), scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminSitesEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            vm.refresh()
            awaitUntil { vm.state.value.sites.size == 1 && !vm.state.value.loading && !vm.state.value.stale }

            fail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            assertTrue(vm.state.value.stale)

            fail = false
            val retryGate = CompletableDeferred<Unit>()
            gate = retryGate
            vm.refresh()
            awaitUntil { readCalls.get() == 3 }
            val retrying = vm.state.value
            assertTrue(retrying.loading)
            assertTrue("重试中 stale 必须保留", retrying.stale)
            assertNull(retrying.error)
            val form = AdminSiteForm(name = "demo", listUrl = "https://example.com/list")
            assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, vm.submitSite(form, null))
            vm.toggleSite(site())
            awaitUntil { events.count { it is AdminSitesEvent.ActionError } == 1 }
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, deleteCalls.get())

            fail = true
            gate = null
            retryGate.complete(Unit)
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            val failedAgain = vm.state.value
            assertTrue("重试再次失败仍 stale", failedAgain.stale)
            assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, vm.submitSite(form, null))
            assertEquals(0, createCalls.get())

            fail = false
            vm.refresh()
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            assertNull(vm.submitSite(form, null))
            awaitUntil { createCalls.get() == 1 }
            awaitUntil { vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale }
            assertEquals(1, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, deleteCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    private suspend fun assertUsersAccessBlockedPriority(accessCode: Int, expected: AdminAccess) {
        val scope = TestSupport.newScope()
        try {
            var mode = 0
            val readCalls = AtomicInteger(0)
            val createCalls = AtomicInteger(0)
            val updateCalls = AtomicInteger(0)
            val resetCalls = AtomicInteger(0)
            val user = TestSupport.user(id = 2, username = "alice")
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminUsers" -> {
                        readCalls.incrementAndGet()
                        when (mode) {
                            0 -> okWithMeta(listOf(user), 1, 0)
                            1 -> throw RuntimeException("backend down")
                            else -> ApiEnvelope<Any>(code = accessCode, msg = "blocked", data = null)
                        }
                    }
                    "adminCreateUser" -> {
                        createCalls.incrementAndGet()
                        ok(AdminCreatedUser(id = 9, username = "bob", role = "user", status = "active"))
                    }
                    "adminUpdateUser" -> {
                        updateCalls.incrementAndGet()
                        ok(user.copy(role = "admin"))
                    }
                    "adminResetPassword" -> {
                        resetCalls.incrementAndGet()
                        ok(com.xmsb.app.data.model.AdminResetPasswordResponse())
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminUsersViewModel(AdminRepository(api, json), selfUserId = 1, scopeProvider = { scope })
            vm.refresh()
            awaitUntil { vm.state.value.items.size == 1 && !vm.state.value.loading && !vm.state.value.stale }
            mode = 1
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            assertTrue(vm.state.value.stale)
            mode = 2
            vm.refresh()
            awaitUntil { vm.state.value.accessBlocked == expected && !vm.state.value.loading }
            val st = vm.state.value
            assertEquals(expected, st.accessBlocked)
            assertNull("accessBlocked 优先：不保留普通错误", st.error)
            assertFalse("accessBlocked 优先于 stale", st.stale)
            assertEquals(
                expected.message(),
                vm.submitCreateUser(AdminUserForm(username = "bob", role = "user")),
            )
            vm.changeRole(user, "admin")
            vm.toggleStatus(user)
            vm.resetPassword(user)
            vm.refresh()
            delay(50)
            assertEquals(3, readCalls.get())
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, resetCalls.get())
        } finally {
            scope.cancel()
        }
    }

    private suspend fun assertSitesAccessBlockedPriority(accessCode: Int, expected: AdminAccess) {
        val scope = TestSupport.newScope()
        try {
            var mode = 0
            val readCalls = AtomicInteger(0)
            val createCalls = AtomicInteger(0)
            val updateCalls = AtomicInteger(0)
            val deleteCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminSites" -> {
                        readCalls.incrementAndGet()
                        when (mode) {
                            0 -> okWithMeta(listOf(site()), 1, 0)
                            1 -> throw RuntimeException("backend down")
                            else -> ApiEnvelope<Any>(code = accessCode, msg = "blocked", data = null)
                        }
                    }
                    "adminCreateSite" -> {
                        createCalls.incrementAndGet()
                        ok(site())
                    }
                    "adminUpdateSite" -> {
                        updateCalls.incrementAndGet()
                        ok(site())
                    }
                    "adminDeleteSite" -> {
                        deleteCalls.incrementAndGet()
                        ok(AdminDeletedSite(name = "site-a", deleted = true))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminSitesViewModel(AdminRepository(api, json), scopeProvider = { scope })
            vm.refresh()
            awaitUntil { vm.state.value.sites.size == 1 && !vm.state.value.loading && !vm.state.value.stale }
            mode = 1
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            assertTrue(vm.state.value.stale)
            mode = 2
            vm.refresh()
            awaitUntil { vm.state.value.accessBlocked == expected && !vm.state.value.loading }
            val st = vm.state.value
            assertEquals(expected, st.accessBlocked)
            assertNull("accessBlocked 优先：不保留普通错误", st.error)
            assertFalse("accessBlocked 优先于 stale", st.stale)
            assertEquals(
                expected.message(),
                vm.submitSite(AdminSiteForm(name = "demo", listUrl = "https://example.com/list"), null),
            )
            vm.toggleSite(site())
            vm.deleteSite(site())
            vm.refresh()
            delay(50)
            assertEquals(3, readCalls.get())
            assertEquals(0, createCalls.get())
            assertEquals(0, updateCalls.get())
            assertEquals(0, deleteCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun users401And403_keepAccessBlockedPriorityOverStale() = runBlocking {
        assertUsersAccessBlockedPriority(40101, AdminAccess.SESSION_INVALID)
        assertUsersAccessBlockedPriority(40301, AdminAccess.PERMISSION_DENIED)
    }

    @Test
    fun sites401And403_keepAccessBlockedPriorityOverStale() = runBlocking {
        assertSitesAccessBlockedPriority(40101, AdminAccess.SESSION_INVALID)
        assertSitesAccessBlockedPriority(40301, AdminAccess.PERMISSION_DENIED)
    }

    @Test
    fun usersInFlightWriteSurvivesRefreshFailure() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var readFail = false
            val gate = CompletableDeferred<Unit>()
            val createCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminUsers" -> {
                        if (readFail) throw RuntimeException("backend down")
                        okWithMeta(emptyList<User>(), 0, 0)
                    }
                    "adminCreateUser" -> {
                        createCalls.incrementAndGet()
                        runBlocking { gate.await() }
                        ok(AdminCreatedUser(id = 9, username = "synthetic-user", role = "user", status = "active"))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminUsersViewModel(AdminRepository(api, json), selfUserId = 1, scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminUsersEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            vm.refresh()
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            val form = AdminUserForm(username = "synthetic-user", role = "user")
            assertNull(vm.submitCreateUser(form))
            awaitUntil { createCalls.get() == 1 && vm.state.value.inFlight.contains(AdminUsersViewModel.KEY_CREATE) }

            readFail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            assertTrue(vm.state.value.stale)
            assertTrue("刷新失败不得取消在途写任务", vm.state.value.inFlight.contains(AdminUsersViewModel.KEY_CREATE))
            assertEquals(AdminUsersViewModel.STALE_WRITE_MESSAGE, vm.submitCreateUser(form))
            assertEquals(1, createCalls.get())

            readFail = false
            gate.complete(Unit)
            awaitUntil {
                vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale &&
                    events.any { it is AdminUsersEvent.Created }
            }
            assertEquals(1, createCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun sitesInFlightWriteSurvivesRefreshFailure() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var readFail = false
            val gate = CompletableDeferred<Unit>()
            val createCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminSites" -> {
                        if (readFail) throw RuntimeException("backend down")
                        okWithMeta(emptyList<AdminSite>(), 0, 0)
                    }
                    "adminCreateSite" -> {
                        createCalls.incrementAndGet()
                        runBlocking { gate.await() }
                        ok(site())
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminSitesViewModel(AdminRepository(api, json), scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminSitesEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            vm.refresh()
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            val form = AdminSiteForm(name = "demo", listUrl = "https://example.com/list")
            assertNull(vm.submitSite(form, null))
            awaitUntil { createCalls.get() == 1 && vm.state.value.inFlight.contains(AdminSitesViewModel.KEY_CREATE) }

            readFail = true
            vm.refresh()
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            assertTrue(vm.state.value.stale)
            assertTrue("刷新失败不得取消在途写任务", vm.state.value.inFlight.contains(AdminSitesViewModel.KEY_CREATE))
            assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, vm.submitSite(form, null))
            assertEquals(1, createCalls.get())

            readFail = false
            gate.complete(Unit)
            awaitUntil {
                vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale &&
                    events.any { it is AdminSitesEvent.Saved }
            }
            assertEquals(1, createCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun siteCreateIsSingleFlight_noDuplicateWrite() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val gate = CompletableDeferred<Unit>()
            val createCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminSites" -> okWithMeta(emptyList<AdminSite>(), 0, 0)
                    "adminCreateSite" -> {
                        createCalls.incrementAndGet()
                        runBlocking { gate.await() }
                        ok(site())
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminSitesViewModel(AdminRepository(api, json), scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminSitesEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            delay(20)
            vm.refresh()
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            val form = AdminSiteForm(name = "demo", listUrl = "https://example.com/list")
            assertNull(vm.submitSite(form, null))
            awaitUntil { createCalls.get() == 1 && vm.state.value.inFlight.contains(AdminSitesViewModel.KEY_CREATE) }
            assertNull(vm.submitSite(form, null))
            assertEquals(1, createCalls.get())
            gate.complete(Unit)
            awaitUntil {
                vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale &&
                    events.any { it is AdminSitesEvent.Saved }
            }
            assertEquals(1, createCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }


    @Test
    fun adminAddEntriesUseViewModelStaleInsteadOfLocallyDerivedFlag() {
        val appDir = listOf(File("."), File("app"), File("androidapp/app"))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "src/main/java/com/xmsb/app/ui/admin/AdminSitesFragment.kt").isFile }
            ?: error("cannot locate app module")
        val cases = listOf(
            "src/main/java/com/xmsb/app/ui/admin/AdminSitesFragment.kt" to "b.btnAddSite",
            "src/main/java/com/xmsb/app/ui/admin/AdminUsersFragment.kt" to "b.btnAddUser",
        )
        for ((relative, button) in cases) {
            val source = File(appDir, relative).readText()
            assertTrue(
                "$relative 新增入口必须使用统一写条件",
                source.contains("val canWrite = !state.loading && !state.stale && !state.accessBlocked.blocked") &&
                    source.contains("$button.isEnabled = canWrite") &&
                    source.contains("$button.alpha = if (canWrite) 1f else 0.4f"),
            )
            assertFalse(
                "$relative 不得用局部推导的 stale 提前恢复新增入口",
                source.contains("$button.isEnabled = !stale") || source.contains("$button.alpha = if (stale) 0.4f else 1f"),
            )
            assertTrue(
                "$relative 错误/失败空态必须隐藏新增入口",
                source.contains("showRetry = true, showAdd = false"),
            )
        }
    }

    @Test
    fun adminGateError_isUserSafe_andAdminActivityNeverShowsRawMessage() {
        val canary = ApiException(
            code = 50001,
            message = "Traceback SQLSTATE provider https://internal.secret/x",
            httpStatus = 500,
        )
        val safe = adminGateErrorText(canary)
        assertEquals("服务暂时不可用，请稍后重试", safe)
        for (token in listOf("Traceback", "SQLSTATE", "provider", "internal.secret")) {
            assertFalse(safe.contains(token))
        }
        val appDir = listOf(File("."), File("app"), File("androidapp/app"))
            .map { it.absoluteFile }
            .firstOrNull { File(it, "src/main/java/com/xmsb/app/ui/admin/AdminActivity.kt").isFile }
            ?: error("cannot locate app module")
        val source = File(appDir, "src/main/java/com/xmsb/app/ui/admin/AdminActivity.kt").readText()
        assertFalse("AdminActivity 不得直出原始 e.message", source.contains("e.message"))
        assertTrue(source.contains("showGateError(adminGateErrorText(e))"))
    }
}
