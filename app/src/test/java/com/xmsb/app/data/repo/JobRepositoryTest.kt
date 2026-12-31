package com.xmsb.app.data.repo

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.remote.ApiService
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.lang.reflect.Proxy
import java.util.UUID

class JobRepositoryTest {

    private val json = TestFixtures.json

    private fun job(name: String): JobInfo =
        run {
            val root = TestFixtures.obj(name)
            val data = root["data"] ?: root["body"]!!.jsonObject["data"]!!
            json.decodeFromString(JobInfo.serializer(), data.toString())
        }

    private fun apiProxy(handler: (String, Array<out Any?>?) -> Any?): ApiService {
        val handlerInvocation = java.lang.reflect.InvocationHandler { proxy, method, args ->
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
            handlerInvocation,
        ) as ApiService
    }

    @Test
    fun submit_202QueuedIsNotComplete_andCarriesIdempotencyKeyAndPayload() = runBlocking {
        var capturedBody: JsonObject? = null
        var capturedKey: String? = null
        val queued = job("jobs-submit-accepted.json")
        val api = apiProxy { name, args ->
            assertEquals("submitJob", name)
            capturedBody = args!![0] as JsonObject
            capturedKey = args[1] as String?
            ApiEnvelope(code = 0, msg = "ok", data = queued)
        }
        val repo = JobRepository(api, json)
        val payload = buildJsonObject {
            put("type", "analyze")
            put("limit", 10)
        }
        val result = repo.submit(payload)
        assertTrue(result.isSuccess)
        val submitted = result.getOrNull()!!
        assertEquals("queued", submitted.status)
        assertFalse(com.xmsb.app.data.job.JobPollingPolicy.isTerminal(submitted))
        assertEquals(payload, capturedBody)
        assertNotNull(capturedKey)
        assertTrue(capturedKey!!.isNotBlank())
        // 默认幂等键是 UUID 形态
        Unit
    }

    @Test
    fun getJob_returnsNormalizedJobAndPropagatesErrors() = runBlocking {
        val running = job("jobs-running-progress.json")
        val okApi = apiProxy { _, _ -> ApiEnvelope(code = 0, msg = "ok", data = running) }
        val ok = JobRepository(okApi, json).get("job-1")
        assertTrue(ok.isSuccess)
        assertEquals(4, ok.getOrNull()!!.attempts?.providerAttempts)

        val notFoundApi = apiProxy { _, _ ->
            throw HttpException(
                Response.error<Any>(
                    404,
                    """{"code":40403,"msg":"作业不存在或已过期","data":null}"""
                        .toResponseBody("application/json".toMediaType()),
                ),
            )
        }
        val missing = JobRepository(notFoundApi, json).get("missing")
        assertTrue(missing.isFailure)
        val error = missing.exceptionOrNull() as ApiException
        assertEquals(404, error.httpStatus)
        assertEquals(40403, error.code)
        assertTrue(error.message!!.contains("作业不存在"))
    }

    @Test
    fun listAndResume_workThroughRepository() = runBlocking {
        val partial = job("jobs-succeeded-partial.json")
        val api = apiProxy { name, _ ->
            when (name) {
                "listJobs" -> ApiEnvelope(code = 0, msg = "ok", data = listOf(partial))
                "resumeJob" -> ApiEnvelope(code = 0, msg = "ok", data = partial)
                else -> error("unexpected method $name")
            }
        }
        val repo = JobRepository(api, json)
        val list = repo.list(limit = 5, offset = 0, status = "succeeded")
        assertTrue(list.isSuccess)
        assertEquals(1, list.getOrNull()!!.size)
        assertTrue(list.getOrNull()!![0].partial)
        val resumed = repo.resume("job-1")
        assertTrue(resumed.isSuccess)
        assertEquals("job-1", resumed.getOrNull()!!.id)
    }

    @Test
    fun list_isSingleAttemptWithoutAutoRetry_consistentWithWeb() = runBlocking {
        var calls = 0
        val api = apiProxy { name, _ ->
            assertEquals("listJobs", name)
            calls += 1
            throw HttpException(
                Response.error<Any>(
                    503,
                    """{"code":50301,"msg":"服务暂停","retry_after_seconds":3}"""
                        .toResponseBody("application/json".toMediaType()),
                ),
            )
        }
        val result = JobRepository(api, json).list(limit = 20)
        assertTrue(result.isFailure)
        assertEquals(1, calls)
        val error = result.exceptionOrNull() as ApiException
        assertEquals(503, error.httpStatus)
        assertEquals(50301, error.code)
    }
}
