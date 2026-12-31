package com.xmsb.app.data.repo

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.ArticleChecklist
import com.xmsb.app.data.remote.ApiService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.lang.reflect.Proxy

class ArticleRepositoryChecklistTest {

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

    private fun httpError(status: Int, body: String): HttpException =
        HttpException(Response.error<Any>(status, body.toResponseBody("application/json".toMediaType())))

    private fun repo(api: ApiService) = ArticleRepository(api, api, json)

    @Test
    fun checklist_40402ChecklistNotFound_returnsSuccessNull() = runBlocking {
        val fixture = TestFixtures.fixtureError("error-404-checklist.json")
        val api = apiProxy { name, _ ->
            assertEquals("checklist", name)
            throw httpError(fixture.status, fixture.body)
        }
        val result = repo(api).checklist("a1")
        assertTrue(result.isSuccess)
        assertNull(result.getOrNull())
    }

    @Test
    fun checklist_40401ArticleNotFound_isNotSwallowed() = runBlocking {
        val fixture = TestFixtures.fixtureError("error-404-article.json")
        val api = apiProxy { _, _ -> throw httpError(fixture.status, fixture.body) }
        val result = repo(api).checklist("missing")
        assertTrue(result.isFailure)
        val error = result.exceptionOrNull() as ApiException
        assertEquals(404, error.httpStatus)
        assertEquals(40401, error.code)
        assertEquals("文章不存在", error.message)
    }

    @Test
    fun checklist_bare404AndServerError_areNotTreatedAsMissing() = runBlocking {
        val bare = apiProxy { _, _ -> throw httpError(404, "<html>not found</html>") }
        val bareResult = repo(bare).checklist("a1")
        assertTrue(bareResult.isFailure)
        assertEquals(404, (bareResult.exceptionOrNull() as ApiException).httpStatus)
        assertEquals(40400, (bareResult.exceptionOrNull() as ApiException).code)

        val server = apiProxy { _, _ -> throw httpError(500, """{"code":50001,"msg":"内部错误"}""") }
        val serverResult = repo(server).checklist("a1")
        assertTrue(serverResult.isFailure)
        assertEquals(50001, (serverResult.exceptionOrNull() as ApiException).code)
    }

    @Test
    fun checklist_successReturnsData() = runBlocking {
        val checklist = ArticleChecklist(
            articleId = "a1",
            title = "通知",
            url = "https://example.com/a1",
            engine = "llm",
            generatedAt = "2026-11-13 10:00:00",
            items = emptyList(),
        )
        val api = apiProxy { name, args ->
            assertEquals("checklist", name)
            assertEquals("a1", args!![0])
            ApiEnvelope(code = 0, msg = "ok", data = checklist)
        }
        val result = repo(api).checklist("a1")
        assertTrue(result.isSuccess)
        assertEquals("a1", result.getOrNull()!!.articleId)
    }

    @Test
    fun listArticles_mapsMetaFromEnvelope() = runBlocking {
        var calls = 0
        val api = apiProxy { name, _ ->
            assertEquals("listArticles", name)
            calls += 1
            ApiEnvelope(
                code = 0,
                msg = "ok",
                data = emptyList<com.xmsb.app.data.model.ArticleSummary>(),
                meta = buildJsonObject {
                    put("total", JsonPrimitive(3))
                    put("limit", JsonPrimitive(10))
                    put("offset", JsonPrimitive(0))
                    put("undated_excluded", JsonPrimitive(1))
                },
            )
        }
        val page = repo(api).listArticles(ArticleQuery(limit = 10))
        assertTrue(page.isSuccess)
        assertEquals(1, calls)
        assertEquals(3, page.getOrNull()!!.total)
        assertEquals(1, page.getOrNull()!!.undatedExcluded)
    }
}
