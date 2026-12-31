package com.xmsb.app.data.repo

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.Preferences
import com.xmsb.app.data.model.PreferencesRequest
import com.xmsb.app.data.remote.ApiService
import kotlinx.coroutines.runBlocking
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

/**
 * S-4 空安全修复：覆盖 JSON data:null（code=0）和空信封（模拟 204/空 body）在真实
 * Repository 调用链中的语义，确保不会向调用方泄漏 null 而触发 NPE。
 */
class NullSafetyRepositoryTest {

    private val json = TestFixtures.json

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

    private fun nullData(): ApiEnvelope<Any> = ApiEnvelope(code = 0, msg = "ok", data = null)

    @Test
    fun meRepository_clearHistory_dataNullAndNullEnvelope_areSuccessWithoutNpe() = runBlocking {
        val api = apiProxy { name, _ ->
            assertEquals("clearHistory", name)
            nullData()
        }
        val repo = MeRepository(api, json)
        val result = repo.clearHistory()
        assertTrue(result.isSuccess)
        assertEquals(0, result.getOrNull())

        // 模拟 Retrofit 204/空 body：suspend 调用直接返回 null（ApiCall 可空 block 兜底为空信封）
        val nullEnvelopeApi = apiProxy { name, _ ->
            assertEquals("clearHistory", name)
            null
        }
        val nullResult = MeRepository(nullEnvelopeApi, json).clearHistory()
        assertTrue(nullResult.isSuccess)
        assertEquals(0, nullResult.getOrNull())
    }

    @Test
    fun meRepository_preferences_nullData_isExplicitFailure_notNullSuccess() = runBlocking {
        val api = apiProxy { name, _ ->
            assertEquals("preferences", name)
            nullData()
        }
        val result = MeRepository(api, json).preferences()
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull()
        assertTrue(error is ApiException)
        assertEquals(BizCode.SERVER_ERROR, (error as ApiException).code)
        assertTrue(error.message!!.contains("个性化设置"))
        assertNull(result.getOrNull())
    }

    @Test
    fun meRepository_preferencesAndIndustries_dataAndEmpty_semantics() = runBlocking {
        val prefs = Preferences(
            industries = listOf("next_gen_it"),
            pushEnabled = false,
            digestTime = "08:30",
        )
        val api = apiProxy { name, _ ->
            when (name) {
                "preferences" -> ApiEnvelope(code = 0, msg = "ok", data = prefs)
                "industries" -> ApiEnvelope(code = 0, msg = "ok", data = null)
                else -> error("unexpected $name")
            }
        }
        val repo = MeRepository(api, json)
        val prefsResult = repo.preferences()
        assertTrue(prefsResult.isSuccess)
        assertEquals(prefs, prefsResult.getOrNull())
        val industries = repo.industries()
        assertTrue(industries.isSuccess)
        assertEquals(emptyList<Any>(), industries.getOrNull())
    }

    @Test
    fun meRepository_writeEndpoints_dataNull_treatedAsSuccessWithSafeFallbacks() = runBlocking {
        var savedReq: PreferencesRequest? = null
        val api = apiProxy { name, args ->
            when (name) {
                "savePreferences" -> {
                    savedReq = args!![0] as PreferencesRequest
                    nullData()
                }
                "removeFavorite", "recordHistory", "markNotificationRead", "markAllNotificationsRead" -> nullData()
                "favorites" -> ApiEnvelope(
                    code = 0,
                    msg = "ok",
                    data = null,
                    meta = buildJsonObject { put("total", JsonPrimitive(0)) },
                )
                else -> error("unexpected $name")
            }
        }
        val repo = MeRepository(api, json)
        assertTrue(repo.removeFavorite("a1").isSuccess)
        assertTrue(repo.recordHistory("a1").isSuccess)
        assertTrue(repo.markAllRead().isSuccess)
        assertEquals(0, repo.markAllRead().getOrNull()?.updated)
        val marked = repo.markRead(7L)
        assertTrue(marked.isSuccess)
        assertEquals(7L, marked.getOrNull()?.id)
        assertTrue(marked.getOrNull()?.read == true)

        val saved = repo.savePreferences(
            industries = listOf("next_gen_it"),
            pushEnabled = false,
            digestTime = "08:30",
        )
        assertTrue(saved.isSuccess)
        assertEquals(listOf("next_gen_it"), saved.getOrNull()?.industries)
        assertEquals(false, saved.getOrNull()?.pushEnabled)
        assertEquals("08:30", saved.getOrNull()?.digestTime)
        assertNotNull(savedReq)

        val page = repo.favorites(limit = 10, offset = 0)
        assertTrue(page.isSuccess)
        assertTrue(page.getOrNull()!!.items.isEmpty())
        assertEquals(0, page.getOrNull()!!.total)
    }

    @Test
    fun articleRepository_listNullData_emptyList_andRequiredObjectsExplicitFailure() = runBlocking {
        val api = apiProxy { name, _ ->
            when (name) {
                "categories", "categoryStats", "sources", "industries", "tags" -> nullData()
                "search", "articleDetail", "generateChecklist" -> nullData()
                else -> error("unexpected $name")
            }
        }
        val repo = ArticleRepository(api, api, json)
        assertTrue(repo.categories().isSuccess)
        assertTrue(repo.categories().getOrNull()!!.isEmpty())
        assertTrue(repo.categoryStats().getOrNull()!!.isEmpty())
        assertTrue(repo.sources().getOrNull()!!.isEmpty())
        assertTrue(repo.industries().getOrNull()!!.isEmpty())
        assertTrue(repo.tags().getOrNull()!!.isEmpty())

        val search = repo.search(SearchQuery(q = "申报"))
        assertTrue(search.isFailure)
        assertTrue(search.exceptionOrNull()!!.message!!.contains("检索结果"))
        val detail = repo.articleDetail("a1")
        assertTrue(detail.isFailure)
        assertTrue(detail.exceptionOrNull()!!.message!!.contains("文章详情"))
        val checklist = repo.generateChecklist("a1", false)
        assertTrue(checklist.isFailure)
        assertTrue(checklist.exceptionOrNull()!!.message!!.contains("申报清单"))
    }

    @Test
    fun articleRepository_favoriteWritesNullData_fallbackSuccessUsedByViewModel() = runBlocking {
        val api = apiProxy { name, _ ->
            when (name) {
                "addFavorite", "removeFavorite" -> nullData()
                else -> error("unexpected $name")
            }
        }
        val repo = ArticleRepository(api, api, json)
        val added = repo.addFavorite("a1")
        assertTrue(added.isSuccess)
        assertEquals("a1", added.getOrNull()?.articleId)
        assertEquals(true, added.getOrNull()?.favorite)
        val removed = repo.removeFavorite("a1")
        assertTrue(removed.isSuccess)
        assertEquals(false, removed.getOrNull()?.favorite)
    }

    @Test
    fun jobRepository_nullData_failsExplicitly_andListEmpty() = runBlocking {
        val api = apiProxy { name, _ ->
            when (name) {
                "submitJob", "getJob", "resumeJob" -> nullData()
                "listJobs" -> nullData()
                else -> error("unexpected $name")
            }
        }
        val repo = JobRepository(api, json)
        val submitted = repo.submit()
        assertTrue(submitted.isFailure)
        assertTrue(submitted.exceptionOrNull()!!.message!!.contains("作业信息"))
        val fetched = repo.get("job-1")
        assertTrue(fetched.isFailure)
        val resumed = repo.resume("job-1")
        assertTrue(resumed.isFailure)
        val list = repo.list()
        assertTrue(list.isSuccess)
        assertTrue(list.getOrNull()!!.isEmpty())
    }
}
