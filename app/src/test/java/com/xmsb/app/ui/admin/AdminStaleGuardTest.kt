package com.xmsb.app.ui.admin

import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.TestSupport.okWithMeta
import com.xmsb.app.data.model.AdminSite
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
                        error("stale 期间不应创建账号")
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
                    events.any { it is AdminUsersEvent.Toast }
            }
            assertEquals(1, updateCalls.get())
            val toast = events.filterIsInstance<AdminUsersEvent.Toast>().single()
            assertTrue(toast.message.contains("已禁用账号"))
            assertTrue(vm.state.value.inFlight.isEmpty())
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
                "$relative 新增入口必须直接使用 state.stale",
                source.contains("$button.isEnabled = !state.stale") &&
                    source.contains("$button.alpha = if (state.stale) 0.4f else 1f"),
            )
            assertFalse(
                "$relative 不得用局部推导的 stale 提前恢复新增入口",
                source.contains("$button.isEnabled = !stale") || source.contains("$button.alpha = if (stale) 0.4f else 1f"),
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
