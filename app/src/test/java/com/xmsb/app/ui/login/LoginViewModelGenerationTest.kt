package com.xmsb.app.ui.login

import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.LoginResponse
import com.xmsb.app.data.repo.AuthRepository
import com.xmsb.app.ui.common.UiPhase
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.util.concurrent.atomic.AtomicInteger

/** WP6：LoginViewModel 请求 generation/取消、迟到响应丢弃与 user-safe 错误文案。 */
class LoginViewModelGenerationTest {

    @Test
    fun staleLoginResponseAfterResumeIsDiscarded_andNeverOverwritesNewerState() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val gate = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val prefs = Prefs(FakeSharedPreferences().prefs)
            prefs.saveSession("tok", TestSupport.user(username = "cached"), TestSupport.json)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "login" -> {
                        calls.incrementAndGet()
                        runBlocking { gate.await() }
                        ok(
                            LoginResponse(
                                token = "late-token",
                                expiresAt = null,
                                user = TestSupport.user(username = "late", role = "admin").copy(mustChangePassword = true),
                            ),
                        )
                    }
                    else -> error("unexpected $name")
                }
            }
            val repo = AuthRepository(api, prefs, TestSupport.json)
            val vm = LoginViewModel(repo) { scope }

            vm.login("late", "pw", adminMode = false)
            awaitUntil { calls.get() == 1 && vm.state.value.loading }
            // 恢复会话（有缓存快照）使上一次登录请求的 generation 失效并取消其 job
            vm.resume()
            assertTrue(vm.state.value.success)
            assertFalse(vm.state.value.loading)

            gate.complete(Unit)
            delay(80)
            val st = vm.state.value
            assertTrue(st.success)
            assertFalse("迟到响应不得改写 mustChangePassword", st.mustChangePassword)
            assertFalse("迟到管理员响应不得切换入口", st.adminLogin)
            assertNull(st.error)
            assertFalse(st.loading)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun duplicateLoginWhileLoading_isSingleFlight() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val gate = CompletableDeferred<Unit>()
            val calls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("login", name)
                calls.incrementAndGet()
                runBlocking { gate.await() }
                ok(LoginResponse(token = "tok", expiresAt = null, user = TestSupport.user(username = "alice")))
            }
            val repo = AuthRepository(api, Prefs(FakeSharedPreferences().prefs), TestSupport.json)
            val vm = LoginViewModel(repo) { scope }
            vm.login("alice", "pw", adminMode = false)
            awaitUntil { calls.get() == 1 && vm.state.value.loading }
            vm.login("alice", "pw", adminMode = false)
            delay(30)
            assertEquals(1, calls.get())
            gate.complete(Unit)
            awaitUntil { vm.state.value.success && !vm.state.value.loading }
            assertEquals(1, calls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun loginDuringSessionCheck_isIgnored_andCheckingSessionRecoversAfterFailure() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val checkGate = CompletableDeferred<Unit>()
            val loginCalls = AtomicInteger(0)
            val prefs = Prefs(FakeSharedPreferences().prefs)
            prefs.token = "tok" // 有 token 无用户快照：resume() 进入阻塞会话校验
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "me" -> {
                        runBlocking { checkGate.await() }
                        throw RuntimeException("network down")
                    }
                    "login" -> {
                        loginCalls.incrementAndGet()
                        ok(LoginResponse(token = "fresh", expiresAt = null, user = TestSupport.user(username = "alice")))
                    }
                    else -> error("unexpected $name")
                }
            }
            val repo = AuthRepository(api, prefs, TestSupport.json)
            val vm = LoginViewModel(repo) { scope }
            vm.resume()
            awaitUntil { vm.state.value.checkingSession }
            // 会话检查期间提交登录必须被忽略，不能递增 authSeq 使恢复结果失效
            vm.login("alice", "pw", adminMode = false)
            delay(40)
            assertEquals(0, loginCalls.get())
            assertTrue(vm.state.value.checkingSession)
            assertFalse(vm.state.value.loading)

            checkGate.complete(Unit)
            awaitUntil { !vm.state.value.checkingSession }
            assertFalse(vm.state.value.loading)
            // 会话检查结束后登录入口恢复可用
            vm.login("alice", "pw", adminMode = false)
            awaitUntil { vm.state.value.success && !vm.state.value.loading }
            assertEquals(1, loginCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun loginErrorsAreUserSafeAndCarryTypedPhase() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var mode = "raw"
            val api = TestSupport.apiProxy { _, _ ->
                when (mode) {
                    "raw" -> throw RuntimeException("Traceback SQLSTATE provider https://internal.secret/x")
                    else -> throw HttpException(
                        Response.error<Any>(
                            401,
                            """{"code":40101,"msg":"SQLSTATE raw internal detail","data":null}"""
                                .toResponseBody("application/json".toMediaType()),
                        ),
                    )
                }
            }
            val repo = AuthRepository(api, Prefs(FakeSharedPreferences().prefs), TestSupport.json)
            val vm = LoginViewModel(repo) { scope }
            vm.login("alice", "pw", adminMode = false)
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading }
            var st = vm.state.value
            assertEquals("数据解析失败，请稍后重试", st.error)
            assertEquals(UiPhase.ERROR, st.errorPhase)
            for (token in listOf("Traceback", "SQLSTATE", "provider", "internal.secret")) {
                assertFalse(st.error!!.contains(token))
            }

            mode = "401"
            vm.login("alice", "pw", adminMode = false)
            awaitUntil { vm.state.value.error != null && !vm.state.value.loading && vm.state.value.error != "数据解析失败，请稍后重试" }
            st = vm.state.value
            assertEquals(UiPhase.SESSION_EXPIRED, st.errorPhase)
            assertTrue(st.error!!, st.error!!.contains("登录状态已失效"))
            assertFalse(st.error!!.contains("raw internal"))
            assertFalse(st.error!!.contains("SQLSTATE"))
        } finally {
            scope.cancel()
        }
    }
}
