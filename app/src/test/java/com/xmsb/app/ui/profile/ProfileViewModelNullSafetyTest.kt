package com.xmsb.app.ui.profile

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.PreferencesRequest
import com.xmsb.app.data.model.User
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.repo.AuthRepository
import com.xmsb.app.data.repo.MeRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

/** S-4：ProfileViewModel + MeRepository 在 preferences/clearHistory/savePreferences data:null 下不崩且语义正确 */
class ProfileViewModelNullSafetyTest {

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

    private suspend fun awaitUntil(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(1)
        }
    }

    private fun nullData(): ApiEnvelope<Any> = ApiEnvelope(code = 0, msg = "ok", data = null)

    private suspend fun createVm(
        api: ApiService,
        prefs: Prefs,
        scope: kotlinx.coroutines.CoroutineScope,
    ): ProfileViewModel {
        val auth = AuthRepository(api, prefs, json)
        val me = MeRepository(api, json)
        return ProfileViewModel(me, auth, prefs) { scope }
    }

    @Test
    fun clearHistory_dataNull_isSuccess_clearsLocalList_andNoNpe() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        prefs.saveSession("tok", alice, json)
        val called: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
        val api = apiProxy { name, _ ->
            called.add(name)
            when (name) {
                "me" -> ApiEnvelope(code = 0, msg = "ok", data = alice)
                "favorites", "history" -> ApiEnvelope(
                    code = 0,
                    msg = "ok",
                    data = emptyList<Any>(),
                    meta = buildJsonObject { put("total", JsonPrimitive(0)) },
                )
                "clearHistory" -> nullData()
                else -> error("unexpected $name")
            }
        }
        val vm = createVm(api, prefs, this)
        awaitUntil {
            called.containsAll(listOf("me", "favorites", "history")) &&
                !vm.state.value.favLoading && !vm.state.value.histLoading
        }
        vm.clearHistory()
        awaitUntil {
            !vm.state.value.histBusy && vm.state.value.event?.text?.contains("浏览历史已清空") == true
        }
        val state = vm.state.value
        assertTrue(state.histItems.isEmpty())
        assertEquals(0, state.histTotal)
        assertNull(state.histError)
        assertTrue(state.histItems.isEmpty())
    }

    @Test
    fun preferences_dataNull_isExplicitFailure_notNullDereference() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        prefs.saveSession("tok", alice, json)
        val api = apiProxy { name, _ ->
            when (name) {
                "me" -> ApiEnvelope(code = 0, msg = "ok", data = alice)
                "favorites", "history" -> ApiEnvelope(
                    code = 0,
                    msg = "ok",
                    data = emptyList<Any>(),
                    meta = buildJsonObject { put("total", JsonPrimitive(0)) },
                )
                "preferences" -> nullData()
                "industries" -> nullData()
                else -> error("unexpected $name")
            }
        }
        val vm = createVm(api, prefs, this)
        vm.loadPreferences()
        awaitUntil { vm.state.value.prefError != null }
        val state = vm.state.value
        assertFalse(state.prefLoading)
        assertFalse(state.prefLoaded)
        assertTrue(state.prefError!!.contains("读取设置失败"))
        // 关注领域接口 data:null 安全回退为空列表，不 NPE
        vm.loadIndustries()
        awaitUntil { vm.state.value.industriesLoaded }
        assertTrue(vm.state.value.industries.isEmpty())
        assertNull(vm.state.value.industriesError)
    }

    @Test
    fun savePreferences_dataNull_fallsBackToSubmittedValues_andShowsSaved() = runBlocking {
        val fake = FakeSharedPreferences()
        val prefs = Prefs(fake.prefs)
        prefs.saveSession("tok", alice, json)
        var savedReq: PreferencesRequest? = null
        val api = apiProxy { name, args ->
            when (name) {
                "me" -> ApiEnvelope(code = 0, msg = "ok", data = alice)
                "favorites", "history" -> ApiEnvelope(
                    code = 0,
                    msg = "ok",
                    data = emptyList<Any>(),
                    meta = buildJsonObject { put("total", JsonPrimitive(0)) },
                )
                "savePreferences" -> {
                    savedReq = args!![0] as PreferencesRequest
                    nullData()
                }
                else -> error("unexpected $name")
            }
        }
        val vm = createVm(api, prefs, this)
        vm.setPrefPushEnabled(false)
        vm.setPrefDigestTime("08:30")
        vm.togglePrefIndustry("next_gen_it")
        vm.savePreferences()
        awaitUntil {
            vm.state.value.event?.text?.contains("设置已保存") == true && !vm.state.value.prefSaving
        }
        val state = vm.state.value
        assertNotNull(savedReq)
        assertEquals(listOf("next_gen_it"), savedReq!!.industries)
        assertEquals(false, savedReq!!.pushEnabled)
        assertEquals("08:30", savedReq!!.digestTime)
        assertEquals(listOf("next_gen_it"), state.prefFields)
        assertEquals(false, state.prefPushEnabled)
        assertEquals("08:30", state.prefDigestTime)
        assertEquals("08:30", state.prefDigestTime)
        assertFalse(state.prefDirty)
        assertNull(state.prefError)
    }
}
