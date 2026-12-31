package com.xmsb.app.ui.login

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.LoginResponse
import com.xmsb.app.data.model.User
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.repo.AuthRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** S-4：LoginViewModel + AuthRepository 在 data:null/空 envelope 下不崩且状态正确（不进入已登录） */
class LoginViewModelNullSafetyTest {

    private val json = TestFixtures.json

    private val alice = User(
        id = 1,
        username = "alice",
        displayName = "Alice",
        department = "政策研究室",
        role = "user",
        status = "active",
    )

    private fun apiProxy(handler: (String, Array<out Any?>?) -> Any?): ApiService {
        val invocation = java.lang.reflect.InvocationHandler { proxy, method, args ->
            when (method.name) {
                "toString" -> "FakeApiService"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> handler(method.name, args)
            }
        }
        return Proxy.newProxyInstance(
            ApiService::class.java.classLoader,
            arrayOf(ApiService::class.java),
            invocation,
        ) as ApiService
    }

    private suspend fun awaitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(1)
        }
    }

    @Test
    fun resume_dataNullMe_isFailureNotLoggedIn_andNoNpe() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        prefs.token = "tok" // 有 token 无用户快照 → 登录页走阻塞校验 /me
        val api = apiProxy { name, _ ->
            assertEquals("me", name)
            ApiEnvelope<User>(code = 0, msg = "ok", data = null)
        }
        val repo = AuthRepository(api, prefs, json)
        val scope = this
        val vm = LoginViewModel(repo) { scope }
        vm.resume()
        awaitUntil { !repo.isLoggedIn && prefs.token == null && !vm.state.value.checkingSession }
        val state = vm.state.value
        assertFalse(state.checkingSession)
        assertFalse(state.success)
        assertFalse(state.mustChangePassword)
        assertNull(prefs.token)
        assertNull(prefs.readUser(json))
    }

    @Test
    fun login_dataNull_isFailureWithMessage_notLoggedIn_andNoNpe() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        val api = apiProxy { name, _ ->
            assertEquals("login", name)
            ApiEnvelope<LoginResponse>(code = 0, msg = "ok", data = null)
        }
        val repo = AuthRepository(api, prefs, json)
        val scope = this
        val vm = LoginViewModel(repo) { scope }
        vm.login("alice", "secret123", adminMode = false)
        awaitUntil { vm.state.value.error != null }
        val state = vm.state.value
        assertFalse(state.loading)
        assertFalse(state.success)
        assertTrue(state.error!!, state.error!!.contains("登录响应缺少会话信息"))
        assertFalse(repo.isLoggedIn)
        assertNull(prefs.token)
    }

    @Test
    fun login_missingTokenOrUser_isFailure_notLoggedIn_andNoNpe() = runBlocking {
        var mode = "blankToken"
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        val api = apiProxy { name, _ ->
            assertEquals("login", name)
            when (mode) {
                "blankToken" -> ApiEnvelope(
                    code = 0,
                    msg = "ok",
                    data = LoginResponse(token = "  ", expiresAt = null, user = alice),
                )
                else -> ApiEnvelope(
                    code = 0,
                    msg = "ok",
                    data = LoginResponse(token = "tok", expiresAt = null, user = User()),
                )
            }
        }
        val repo = AuthRepository(api, prefs, json)
        for (nextMode in listOf("blankToken", "missingUser")) {
            mode = nextMode
            val scope = this
            val vm = LoginViewModel(repo) { scope }
            vm.login("alice", "secret123", adminMode = false)
            awaitUntil { vm.state.value.error != null }
            val state = vm.state.value
            assertFalse("mode=$nextMode", state.loading)
            assertFalse("mode=$nextMode", state.success)
            assertTrue(state.error!!, state.error!!.contains("登录响应缺少会话信息"))
            assertFalse(repo.isLoggedIn)
            assertNull(prefs.token)
            assertNull(prefs.readUser(json))
        }
    }
}
