package com.xmsb.app.data.local

import com.xmsb.app.TestFixtures
import android.content.SharedPreferences
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.ChangedResponse
import com.xmsb.app.data.model.LoginRequest
import com.xmsb.app.data.model.LoginResponse
import com.xmsb.app.data.model.LogoutResponse
import com.xmsb.app.data.model.User
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.repo.AuthRepository
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.lang.reflect.Proxy

/** 内存版 SharedPreferences（动态代理），纯 JVM 测试不触碰 Android 运行时 */
internal class FakeSharedPreferences {
    val data = mutableMapOf<String, Any?>()
    var editCount: Int = 0
    var commitResult: Boolean = true

    val prefs: SharedPreferences = Proxy.newProxyInstance(
        SharedPreferences::class.java.classLoader,
        arrayOf(SharedPreferences::class.java),
    ) { _, method, args ->
        when (method.name) {
            "getString" -> (data[args!![0] as String] as? String) ?: args[1] as String?
            "getInt" -> (data[args!![0] as String] as? Int) ?: args[1] as Int
            "getLong" -> (data[args!![0] as String] as? Long) ?: args[1] as Long
            "getBoolean" -> (data[args!![0] as String] as? Boolean) ?: args[1] as Boolean
            "contains" -> data.containsKey(args!![0] as String)
            "getAll" -> HashMap(data)
            "edit" -> {
                editCount++
                editor()
            }
            else -> null
        }
    } as SharedPreferences

    private fun editor(): SharedPreferences.Editor {
        val pending = mutableMapOf<String, Any?>()
        val removed = mutableSetOf<String>()
        var clear = false
        fun applyPending() {
            if (clear) data.clear()
            for (key in removed) data.remove(key)
            for ((key, value) in pending) {
                if (value == null) data.remove(key) else data[key] = value
            }
        }
        lateinit var instance: SharedPreferences.Editor
        instance = Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { _, method, args ->
            when (method.name) {
                "putString" -> {
                    val key = args!![0] as String
                    val value = args[1] as String?
                    if (value == null) {
                        pending.remove(key)
                        removed.add(key)
                    } else {
                        removed.remove(key)
                        pending[key] = value
                    }
                    instance
                }
                "putInt" -> {
                    val key = args!![0] as String
                    removed.remove(key)
                    pending[key] = args[1] as Int
                    instance
                }
                "putLong" -> {
                    val key = args!![0] as String
                    removed.remove(key)
                    pending[key] = args[1] as Long
                    instance
                }
                "putBoolean" -> {
                    val key = args!![0] as String
                    removed.remove(key)
                    pending[key] = args[1] as Boolean
                    instance
                }
                "remove" -> {
                    val key = args!![0] as String
                    pending.remove(key)
                    removed.add(key)
                    instance
                }
                "clear" -> {
                    clear = true
                    pending.clear()
                    removed.clear()
                    instance
                }
                "commit" -> {
                    // AOSP SharedPreferences.commit 先更新内存再写盘；磁盘写失败时仍返回 false
                    applyPending()
                    commitResult
                }
                "apply" -> {
                    applyPending()
                    null
                }
                else -> null
            }
        } as SharedPreferences.Editor
        return instance
    }
}

private val json = TestFixtures.json

private val ALICE = User(
    id = 1,
    username = "alice",
    displayName = "Alice",
    department = "政策研究室",
    role = "user",
    status = "active",
)

private val BOB = User(id = 2, username = "bob", displayName = "Bob", role = "user", status = "active")

class PrefsSessionTest {

    @Test
    fun searchHistory_roundTripTruncatesTo10_filtersBlank_andToleratesBadJson() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        prefs.writeSearchHistory(listOf("申报", "", "  ", "补贴"), json)
        assertEquals(listOf("申报", "补贴"), prefs.readSearchHistory(json))
        val many = (1..12).map { "词$it" }
        prefs.writeSearchHistory(many, json)
        val read = prefs.readSearchHistory(json)
        assertEquals(10, read.size)
        assertEquals("词1", read.first())
        assertEquals("词10", read.last())

        fake.data["search.history"] = "{not-json"
        assertTrue(prefs.readSearchHistory(json).isEmpty())
        fake.data["search.history"] = "{\"a\":1}"
        assertTrue(prefs.readSearchHistory(json).isEmpty())

        prefs.clearSearchHistory()
        assertTrue(prefs.readSearchHistory(json).isEmpty())
    }

    @Test
    fun clearSession_removesTokenUserNotificationBaselinesSearchHistoryAndMainTab() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        prefs.saveSession("tok", ALICE, json)
        prefs.writeSearchHistory(listOf("用户A的词"), json)
        prefs.notifyLastUnread = 3
        prefs.notifyLastId = 99L
        prefs.notifyPermissionAsked = true
        prefs.pushEnabled = false
        prefs.mainTab = 2
        prefs.darkMode = 1
        prefs.homeTab = 1
        assertNotNull(prefs.readUser(json))
        assertEquals("tok", prefs.token)

        prefs.clearSession()
        assertNull(prefs.token)
        assertNull(prefs.readUser(json))
        assertTrue(prefs.readSearchHistory(json).isEmpty())
        assertFalse(fake.data.containsKey("notify.last_unread"))
        assertFalse(fake.data.containsKey("notify.last_id"))
        assertFalse(fake.data.containsKey("notify.perm_asked"))
        assertFalse(fake.data.containsKey("notify.push_enabled"))
        assertFalse(fake.data.containsKey("main.tab"))
        // 主题与首页频道属于设备偏好，不随会话清理
        assertEquals(1, prefs.darkMode)
        assertEquals(1, prefs.homeTab)
    }

    @Test
    fun prefsDefaultsAndCoercion_andSaveUserRequiresToken() {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        assertEquals(-1, prefs.darkMode)
        prefs.darkMode = 9
        assertEquals(-1, prefs.darkMode)
        prefs.darkMode = 0
        assertEquals(0, prefs.darkMode)

        prefs.homeTab = 9
        assertEquals(2, prefs.homeTab)
        prefs.homeTab = -3
        assertEquals(0, prefs.homeTab)

        prefs.mainTab = 99
        assertEquals(3, prefs.mainTab)
        prefs.mainTab = -1
        assertEquals(0, prefs.mainTab)

        assertTrue(prefs.pushEnabled)
        prefs.pushEnabled = false
        assertFalse(prefs.pushEnabled)
        assertFalse(prefs.notifyPermissionAsked)
        prefs.notifyPermissionAsked = true
        assertTrue(prefs.notifyPermissionAsked)

        prefs.notifyLastUnread = -5
        assertEquals(0, prefs.notifyLastUnread)
        prefs.notifyLastId = -9L
        assertEquals(-1L, prefs.notifyLastId)
        // getter 原样返回存储值（仅 setter 做下界规范化）
        fake.data["notify.last_id"] = -9L
        assertEquals(-9L, prefs.notifyLastId)

        fake.data["auth.user"] = "bad-json"
        assertNull(prefs.readUser(json))
        // 无 token 时 saveUser 不写入
        fake.data.remove("auth.user")
        prefs.saveUser(BOB, json)
        assertFalse(fake.data.containsKey("auth.user"))
        prefs.saveSession("tok", ALICE, json)
        prefs.saveUser(ALICE.copy(displayName = "Alice2"), json)
        assertEquals("Alice2", prefs.readUser(json)?.displayName)
    }
}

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

/** 可切换加密失败的测试 TokenCipher（前后缀 + Base64，仅 JVM）。 */
private class ToggleFailTokenCipher : TokenCipher {
    var failEncrypt = false
    var failDecrypt = false

    override fun encrypt(plaintext: String): String {
        if (failEncrypt) throw TokenCipherException("encrypt unavailable")
        val body = java.util.Base64.getEncoder().encodeToString(plaintext.toByteArray(Charsets.UTF_8))
        return TokenCipherFormat.PREFIX + body
    }

    override fun decrypt(ciphertext: String): String? {
        if (!TokenCipherFormat.isEncrypted(ciphertext)) return null
        if (failDecrypt) throw TokenCipherException("decrypt temporarily unavailable")
        val body = ciphertext.removePrefix(TokenCipherFormat.PREFIX)
        return runCatching { String(java.util.Base64.getDecoder().decode(body), Charsets.UTF_8) }.getOrNull()
    }
}

class AuthRepositorySessionTest {

    private fun loginEnvelope(token: String, user: User) =
        ApiEnvelope(code = 0, msg = "ok", data = LoginResponse(token = token, expiresAt = null, user = user))

    @Test
    fun login_clearsPreviousDeviceSearchHistory_andTrimsUsername() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        prefs.writeSearchHistory(listOf("上一位用户的搜索"), json)
        var captured: LoginRequest? = null
        val api = apiProxy { name, args ->
            when (name) {
                "login" -> {
                    captured = args!![0] as LoginRequest
                    loginEnvelope("tokA", ALICE)
                }
                else -> error("unexpected $name")
            }
        }
        val repo = AuthRepository(api, prefs, json)
        val result = repo.login("  alice  ", "secret123")
        assertTrue(result.isSuccess)
        assertEquals("alice", captured!!.username)
        assertEquals("tokA", prefs.token)
        assertEquals(1, prefs.readUser(json)?.id)
        assertTrue(prefs.readSearchHistory(json).isEmpty())
        assertEquals(1L, repo.sessionSnapshot().epoch)
    }

    @Test
    fun invalidateSession_onlyClearsMatchingTokenAndEpoch_andClearsSearchHistory() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        val api = apiProxy { name, _ ->
            when (name) {
                "login" -> loginEnvelope("tokA", ALICE)
                else -> error("unexpected $name")
            }
        }
        val repo = AuthRepository(api, prefs, json)
        repo.login("alice", "pw")
        prefs.writeSearchHistory(listOf("A的历史"), json)

        // 旧 token / 旧会话代的迟到 401 不清新会话与历史
        assertFalse(repo.invalidateSession("old-token", 1L))
        assertEquals("tokA", prefs.token)
        assertEquals(listOf("A的历史"), prefs.readSearchHistory(json))
        assertFalse(repo.invalidateSession("tokA", 0L))
        assertEquals(listOf("A的历史"), prefs.readSearchHistory(json))

        // 匹配当前 token+epoch（401）才清会话，并清搜索历史
        assertTrue(repo.invalidateSession("tokA", 1L))
        assertNull(prefs.token)
        assertNull(prefs.readUser(json))
        assertTrue(prefs.readSearchHistory(json).isEmpty())
        assertFalse(repo.isLoggedIn)
    }

    @Test
    fun logout_clearsSessionAndSearchHistory() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        val api = apiProxy { name, _ ->
            when (name) {
                "login" -> loginEnvelope("tokA", ALICE)
                "logout" -> ApiEnvelope(code = 0, msg = "ok", data = LogoutResponse(loggedOut = true))
                else -> error("unexpected $name")
            }
        }
        val repo = AuthRepository(api, prefs, json)
        repo.login("alice", "pw")
        prefs.writeSearchHistory(listOf("A的历史"), json)
        val result = repo.logout()
        assertTrue(result.isSuccess)
        assertNull(prefs.token)
        assertTrue(prefs.readSearchHistory(json).isEmpty())
    }

    @Test
    fun resumeSession_401ClearsSessionAndHistory_networkErrorKeepsSession() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        var behavior: () -> Any? = { error("unset") }
        val api = apiProxy { name, _ ->
            assertEquals("me", name)
            behavior()
        }
        val repo = AuthRepository(api, prefs, json)
        prefs.saveSession("tok", ALICE, json)
        prefs.writeSearchHistory(listOf("历史"), json)

        // 网络错误：不清会话、不清历史
        behavior = { throw IOException("offline") }
        val network = repo.resumeSession()
        assertTrue(network.isFailure)
        assertEquals("tok", prefs.token)
        assertEquals(listOf("历史"), prefs.readSearchHistory(json))

        // 401：解析旧信封/当前信封后清会话与历史
        behavior = {
            throw retrofit2.HttpException(
                retrofit2.Response.error<Any>(
                    401,
                    """{"code":40101,"msg":"登录状态已失效，请重新登录","data":null}"""
                        .toResponseBody("application/json".toMediaType()),
                ),
            )
        }
        val expired = repo.resumeSession()
        assertTrue(expired.isFailure)
        assertNull(prefs.token)
        assertTrue(prefs.readSearchHistory(json).isEmpty())
    }

    @Test
    fun login_dataNullOrMissingTokenOrUser_isFailureWithoutSessionOrNpe() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        var mode = "nullData"
        val api = apiProxy { name, _ ->
            assertEquals("login", name)
            when (mode) {
                "nullData" -> ApiEnvelope<LoginResponse>(code = 0, msg = "ok", data = null)
                "blankToken" -> ApiEnvelope(
                    code = 0,
                    msg = "ok",
                    data = LoginResponse(token = "   ", expiresAt = null, user = ALICE),
                )
                "missingUser" -> ApiEnvelope(
                    code = 0,
                    msg = "ok",
                    data = LoginResponse(token = "tok", expiresAt = null, user = User()),
                )
                else -> error("unexpected mode")
            }
        }
        val repo = AuthRepository(api, prefs, json)
        for (nextMode in listOf("nullData", "blankToken", "missingUser")) {
            mode = nextMode
            val result = repo.login("alice", "secret123")
            assertTrue("mode=$nextMode should fail", result.isFailure)
            val error = result.exceptionOrNull() as ApiException
            assertTrue(error.message!!.contains("登录响应缺少会话信息"))
            assertNull(prefs.token)
            assertNull(prefs.readUser(json))
            assertFalse(repo.isLoggedIn)
            assertEquals(0L, repo.sessionSnapshot().epoch)
        }
    }

    @Test
    fun resumeSession_dataNull_isFailureAndClearsSessionAndHistoryWithoutNpe() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        prefs.saveSession("tok", ALICE, json)
        prefs.writeSearchHistory(listOf("历史"), json)
        val api = apiProxy { name, _ ->
            assertEquals("me", name)
            ApiEnvelope<User>(code = 0, msg = "ok", data = null)
        }
        val repo = AuthRepository(api, prefs, json)
        val result = repo.resumeSession()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as ApiException
        assertEquals(BizCode.UNAUTHORIZED, error.code)
        assertTrue(error.message!!.contains("登录状态已失效"))
        assertNull(prefs.token)
        assertNull(prefs.readUser(json))
        assertTrue(prefs.readSearchHistory(json).isEmpty())
        assertFalse(repo.isLoggedIn)
    }

    @Test
    fun changePasswordAndCachedUserAndClearSession() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        val api = apiProxy { name, _ ->
            when (name) {
                "login" -> loginEnvelope("tokA", ALICE)
                "changePassword" -> ApiEnvelope(code = 0, msg = "ok", data = ChangedResponse(true))
                else -> error("unexpected $name")
            }
        }
        val repo = AuthRepository(api, prefs, json)
        repo.login("alice", "pw")
        val changed = repo.changePassword("old", "new")
        assertTrue(changed.isSuccess)
        repo.updateCachedUser(ALICE.copy(mustChangePassword = false, displayName = "AliceNew"))
        assertEquals("AliceNew", prefs.readUser(json)?.displayName)
        repo.clearSession()
        assertFalse(repo.isLoggedIn)
        assertNull(prefs.token)
    }
    @Test
    fun login_whenTokenStorageFails_returnsFailureAndLeavesNoSessionOrPlaintext() = runBlocking {
        val fake = FakeSharedPreferences()
        val cipher = ToggleFailTokenCipher()
        val prefs = Prefs(fake.prefs, cipher)
        assertTrue(prefs.saveSession("old-token", BOB, json))
        prefs.writeSearchHistory(listOf("旧历史"), json)
        prefs.notifyLastUnread = 3
        cipher.failEncrypt = true
        val api = apiProxy { name, _ ->
            when (name) {
                "login" -> loginEnvelope("tok-new", ALICE)
                else -> error("unexpected $name")
            }
        }
        val repo = AuthRepository(api, prefs, json)
        val result = repo.login("alice", "secret123")
        assertTrue("存储失败时登录不能返回成功", result.isFailure)
        val error = result.exceptionOrNull() as ApiException
        assertEquals(BizCode.SERVER_ERROR, error.code)
        assertTrue(error.message!!.contains("设备安全存储初始化失败"))
        assertNull(prefs.token)
        assertNull(prefs.readUser(json))
        assertFalse(repo.isLoggedIn)
        assertFalse(fake.data.containsKey("auth.token"))
        assertFalse(fake.data.containsKey("auth.user"))
        assertTrue(prefs.readSearchHistory(json).isEmpty())
        assertFalse(fake.data.containsKey("notify.last_unread"))
        assertFalse(fake.data.values.any { it is String && (it.contains("tok-new") || it.contains("old-token")) })
    }

    @Test
    fun resumeSession_whenTokenStorageFails_returnsFailureAndClearsSession() = runBlocking {
        val fake = FakeSharedPreferences()
        val cipher = ToggleFailTokenCipher()
        val prefs = Prefs(fake.prefs, cipher)
        assertTrue(prefs.saveSession("tok-existing", ALICE, json))
        prefs.writeSearchHistory(listOf("历史"), json)
        prefs.notifyLastId = 99L
        cipher.failEncrypt = true
        val api = apiProxy { name, _ ->
            assertEquals("me", name)
            ApiEnvelope(code = 0, msg = "ok", data = ALICE.copy(displayName = "Alice2"))
        }
        val repo = AuthRepository(api, prefs, json)
        val result = repo.resumeSession()
        assertTrue("刷新会话存储失败不能返回成功", result.isFailure)
        val error = result.exceptionOrNull() as ApiException
        assertEquals(BizCode.SERVER_ERROR, error.code)
        assertTrue(error.message!!.contains("设备安全存储初始化失败"))
        assertNull(prefs.token)
        assertNull(prefs.readUser(json))
        assertFalse(repo.isLoggedIn)
        assertFalse(fake.data.containsKey("auth.token"))
        assertFalse(fake.data.containsKey("auth.user"))
        assertTrue(prefs.readSearchHistory(json).isEmpty())
        assertFalse(fake.data.containsKey("notify.last_id"))
        assertFalse(fake.data.values.any { it is String && it.contains("tok-existing") })
    }

}
