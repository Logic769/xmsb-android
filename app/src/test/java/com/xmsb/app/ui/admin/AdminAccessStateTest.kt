package com.xmsb.app.ui.admin

import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.model.AdminCreatedUser
import com.xmsb.app.data.model.AdminSite
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.User
import com.xmsb.app.data.repo.AdminRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** WP8：管理写 401/403 统一 session invalid/permission UI；禁止 no-op 后按钮恢复；创建账号防重复提交。 */
class AdminAccessStateTest {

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
    fun createUser_isSingleFlight_andSuccessEmitsOneTempPassword() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val gate = CompletableDeferred<Unit>()
            val createCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminUsers" -> TestSupport.okWithMeta(emptyList<User>(), 1, 0)
                    "adminCreateUser" -> {
                        createCalls.incrementAndGet()
                        runBlocking { gate.await() }
                        ok(AdminCreatedUser(id = 5, username = "bob", role = "user", status = "active", temporaryPassword = "Temp#1234"))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminUsersViewModel(AdminRepository(api, json), selfUserId = 1, scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminUsersEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            vm.refresh()
            awaitUntil { !vm.state.value.loading && vm.state.value.error == null && !vm.state.value.stale }
            val form = AdminUserForm(
                username = "bob",
                displayName = "Bob",
                department = "政策室",
                role = AdminWriteRules.ROLE_USER,
                password = "Strong#123",
            )
            assertEquals(null, vm.submitCreateUser(form))
            awaitUntil { vm.state.value.inFlight.contains(AdminUsersViewModel.KEY_CREATE) && createCalls.get() == 1 }
            // 保存中再次提交：同一 key 在途，不再发第二次 POST
            assertEquals(null, vm.submitCreateUser(form))
            assertEquals(1, createCalls.get())
            assertTrue(vm.state.value.inFlight.contains(AdminUsersViewModel.KEY_CREATE))

            gate.complete(Unit)
            awaitUntil { vm.state.value.inFlight.isEmpty() }
            awaitUntil { events.any { it is AdminUsersEvent.TempPassword } }
            assertEquals(1, createCalls.get())
            assertEquals(1, events.count { it is AdminUsersEvent.TempPassword })
            val temp = events.filterIsInstance<AdminUsersEvent.TempPassword>().single()
            assertEquals("bob", temp.username)
            assertEquals("Temp#1234", temp.password)
            assertTrue(temp.fromCreate)
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun userWrite_403_keepsPermissionDeniedState_blocksFurtherWritesAndForm() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val user = TestSupport.user(id = 2, username = "alice")
            val updateCalls = AtomicInteger(0)
            val createCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminUsers" -> TestSupport.okWithMeta(listOf(user), 1, 0)
                    "adminUpdateUser" -> {
                        updateCalls.incrementAndGet()
                        ApiEnvelope<Any>(code = 40301, msg = "无权限执行该操作", data = null)
                    }
                    "adminCreateUser" -> {
                        createCalls.incrementAndGet()
                        error("被权限状态拦截后不应再发写入请求")
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminUsersViewModel(AdminRepository(api, json), selfUserId = 1, scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminUsersEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            vm.refresh()
            awaitUntil { vm.state.value.items.size == 1 && !vm.state.value.loading }
            assertEquals(AdminAccess.NONE, vm.state.value.accessBlocked)

            vm.toggleStatus(user)
            awaitUntil { vm.state.value.accessBlocked == AdminAccess.PERMISSION_DENIED }
            awaitUntil { vm.state.value.inFlight.isEmpty() }
            awaitUntil { events.any { it is AdminUsersEvent.AccessBlocked } }
            val blocked = events.filterIsInstance<AdminUsersEvent.AccessBlocked>().single()
            assertEquals(AdminAccess.PERMISSION_DENIED, blocked.access)
            assertEquals(1, updateCalls.get())
            // 按钮/列表状态不再恢复为可重试假象：权限状态保持，后续写请求被同步拦截
            vm.toggleStatus(user)
            delay(30)
            assertEquals(1, updateCalls.get())
            assertEquals(AdminAccess.PERMISSION_DENIED, vm.state.value.accessBlocked)
            val formError = vm.submitCreateUser(AdminUserForm(username = "bob", role = "user"))
            assertNotNull(formError)
            assertTrue(formError!!.contains("权限"))
            assertEquals(0, createCalls.get())
            vm.changeRole(user, "admin")
            delay(30)
            assertEquals(1, updateCalls.get())
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun siteWrite_401_keepsSessionInvalidState_andBlocksFurtherWrites() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val deleteCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "adminSites" -> TestSupport.okWithMeta(listOf(site()), 1, 0)
                    "adminDeleteSite" -> {
                        deleteCalls.incrementAndGet()
                        ApiEnvelope<Any>(code = 40101, msg = "登录状态已失效，请重新登录", data = null)
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = AdminSitesViewModel(AdminRepository(api, json), scopeProvider = { scope })
            val events = Collections.synchronizedList(mutableListOf<AdminSitesEvent>())
            val collectJob = scope.launch { vm.events.collect { events += it } }
            vm.refresh()
            awaitUntil { vm.state.value.sites.size == 1 && !vm.state.value.loading }

            vm.deleteSite(site())
            awaitUntil { vm.state.value.accessBlocked == AdminAccess.SESSION_INVALID }
            awaitUntil { events.any { it is AdminSitesEvent.AccessBlocked } }
            val blocked = events.filterIsInstance<AdminSitesEvent.AccessBlocked>().single()
            assertEquals(AdminAccess.SESSION_INVALID, blocked.access)
            assertEquals("登录状态已失效", blocked.access.title())
            assertTrue(blocked.access.message().contains("重新登录"))
            assertTrue(vm.state.value.accessBlocked.blocked)
            vm.deleteSite(site())
            vm.toggleSite(site())
            delay(30)
            assertEquals(1, deleteCalls.get())
            val formError = vm.submitSite(AdminWriteRules.newSiteForm(), null)
            assertNotNull(formError)
            assertTrue(formError!!.contains("重新登录") || formError.contains("登录"))
            assertFalse(vm.state.value.accessBlocked == AdminAccess.NONE)
            collectJob.cancel()
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun readFailure401_keepsSessionInvalidState_insteadOfSilentLoadingNoOp() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("adminUsers", name)
                ApiEnvelope<Any>(code = 40101, msg = "登录状态已失效", data = null)
            }
            val vm = AdminUsersViewModel(AdminRepository(api, json), selfUserId = 1, scopeProvider = { scope })
            vm.refresh()
            awaitUntil { vm.state.value.accessBlocked == AdminAccess.SESSION_INVALID }
            assertFalse(vm.state.value.loading)
            assertEquals(AdminAccess.SESSION_INVALID, vm.state.value.accessBlocked)
            // 拒绝后不进入空列表/加载中假象，也不再发后续请求
            vm.refresh()
            delay(30)
            assertEquals(AdminAccess.SESSION_INVALID, vm.state.value.accessBlocked)
        } finally {
            scope.cancel()
        }
    }
}
