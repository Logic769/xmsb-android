package com.xmsb.app.data.remote

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Headers
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException

class ApiCallContractTest {

    private val json = TestFixtures.json

    private fun httpException(status: Int, body: String, headers: Headers = Headers.headersOf()): HttpException {
        val media = "application/json".toMediaType()
        val raw = okhttp3.Response.Builder()
            .code(status)
            .message("ERROR")
            .protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url("https://api.example.com/v1/test").build())
            .headers(headers)
            .body(body.toResponseBody(media))
            .build()
        // Retrofit Response.error(body, rawResponse) 会携带 rawResponse 的真实 headers（含 Retry-After）
        val response = Response.error<Any>(body.toResponseBody(media), raw)
        return HttpException(response)
    }

    private fun fixtureHttpException(file: String): HttpException {
        val fixture = TestFixtures.fixtureError(file)
        return httpException(fixture.status, fixture.body, fixture.headers)
    }

    @Test
    fun parseApiError_contractFixtures_preserveStatusBusinessCodeDetailsRetryAfter() {
        val cases = listOf(
            Case("error-401.json", 40101, "", null, "未登录或登录已过期"),
            Case("error-403.json", 40301, "", null, "无权执行"),
            Case("error-404-article.json", 40401, "", null, "文章不存在"),
            Case("error-404-checklist.json", 40402, "checklist_not_found", null, "没有申报准备清单"),
            Case("error-409-lock.json", 40901, "", null, "正在生成"),
            Case("error-409-not-applicable.json", 40902, "", null, "不是项目申报类"),
            Case("error-409-job-not-resumable.json", 40903, "job_not_resumable", null, "不可恢复"),
            Case("error-422-details.json", 42201, "", null, "参数校验失败"),
            Case("error-429-retry-after.json", 42901, "too_many_jobs", 2L, "作业过多"),
            Case("error-429-no-retry-after.json", 42901, "", null, "过于频繁"),
            Case("error-503-retry-after.json", 50301, "", 3L, "LLM 服务暂停"),
            Case("error-503-not-retryable.json", 50301, "llm_paused", null, "服务暂停"),
            Case("error-msg-priority.json", 40001, "bad_request", null, "顶层 msg 优先"),
            Case("error-500.json", 50001, "", null, "服务器内部错误"),
        )
        val now = 1_800_000_000_000L
        for (case in cases) {
            val fixture = TestFixtures.fixtureError(case.file)
            val ex = parseApiError(json, fixture.status, fixture.headers, fixture.body, now)
            assertEquals(case.file, fixture.status, ex.httpStatus)
            assertEquals(case.file, case.code, ex.code)
            assertEquals(case.file, case.machineCode, ex.machineCode ?: "")
            assertEquals(case.file, case.retryAfter, ex.retryAfterSeconds)
            assertTrue(case.file + " message=" + ex.message, ex.message!!.contains(case.messagePart))
        }
    }

    @Test
    fun parseApiError_preserves422DetailsAndLegacyErrorObject() {
        val fixture = TestFixtures.fixtureError("error-422-details.json")
        val ex = parseApiError(json, fixture.status, fixture.headers, fixture.body)
        val details = ex.details?.jsonArray
        assertNotNull(details)
        assertEquals(2, details!!.size)
        assertEquals("query", details[0].jsonObject["loc"]!!.jsonArray[0].toString().trim('"'))
        assertFalse(ex.retryable == true)

        val legacy = TestFixtures.fixtureError("error-422-legacy-error-object.json")
        val legacyEx = parseApiError(json, legacy.status, legacy.headers, legacy.body)
        assertEquals(422, legacyEx.httpStatus)
        assertEquals(42201, legacyEx.code)
        assertEquals("validation_error", legacyEx.machineCode)
        assertTrue(legacyEx.message!!.contains("参数校验失败"))
        assertEquals(1, legacyEx.details?.jsonArray?.size)
        assertEquals(false, legacyEx.retryable)
    }

    @Test
    fun parseApiError_unifiesMessagePriorityAndFastApiDetailArray() {
        val priority = TestFixtures.fixtureError("error-msg-priority.json")
        val priorityEx = parseApiError(json, priority.status, priority.headers, priority.body)
        assertEquals("顶层 msg 优先", priorityEx.message)
        assertFalse(priorityEx.message!!.contains("内层"))

        val onlyErrorMsg = parseApiError(json, 400, null, """{"error":{"message":"仅内层消息"}}""")
        assertEquals("仅内层消息", onlyErrorMsg.message)
        val onlyDetail = parseApiError(json, 400, null, """{"detail":"仅 detail 文本"}""")
        assertEquals("仅 detail 文本", onlyDetail.message)

        val fastapi = TestFixtures.fixtureError("error-422-fastapi-detail.json")
        val fastapiEx = parseApiError(json, fastapi.status, fastapi.headers, fastapi.body)
        assertEquals(42201, fastapiEx.code)
        assertEquals("请求参数校验失败", fastapiEx.message)
        assertEquals(false, fastapiEx.retryable)
        val details = fastapiEx.details?.jsonArray
        assertNotNull(details)
        assertEquals(2, details!!.size)
        assertEquals("field required", details[0].jsonObject["msg"].toString().trim('"'))
    }

    @Test
    fun parseApiError_bareStatusMappingAlignedWithWire() {
        val expected = mapOf(
            400 to 40001,
            401 to 40101,
            403 to 40301,
            404 to 40400,
            405 to 40501,
            408 to 40801,
            409 to 40901,
            413 to 41301,
            422 to 42201,
            423 to 42301,
            429 to 42901,
            500 to 50001,
            502 to 50201,
            503 to 50301,
            504 to 50401,
            599 to 50001,
            418 to 40001,
        )
        for ((status, code) in expected) {
            val ex = parseApiError(json, status, null, null)
            assertEquals("status $status", status, ex.httpStatus)
            assertEquals("status $status", code, ex.code)
        }
        assertEquals("登录状态已失效，请重新登录", parseApiError(json, 401, null, null).message)
    }

    @Test
    fun parseApiError_bodyRetryAfterAndHttpDateHeader() {
        val now = parseIsoMillis("2026-12-30T23:04:03Z")!!
        val body = """{"code":42901,"msg":"稍后再试","retry_after_seconds":10,"meta":{"retry_after_at":"2026-12-30T23:04:33Z"}}"""
        val ex = parseApiError(json, 429, null, body, now)
        assertEquals(30L, ex.retryAfterSeconds)
        assertEquals(
            7L,
            parseRetryAfterHeader("Wed, 30 Dec 2026 23:00:07 GMT", parseIsoMillis("2026-12-30T23:00:00Z")!!),
        )
        assertEquals(0L, parseRetryAfterHeader("0"))
        assertNull(parseRetryAfterHeader("-1"))
        assertNull(parseRetryAfterHeader("not-a-date"))
        assertNull(parseRetryAfterHeader(null))
        assertNotNull(parseIsoMillis("2025-12-31T23:30:00Z"))
        assertEquals(
            parseIsoMillis("2025-12-31T23:30:00Z"),
            parseIsoMillis("2026-01-01T08:30:00+09:00"),
        )
    }

    @Test
    fun parseApiError_nonJsonOrEmptyBody_keepsHttpStatusAndMessage() {
        val nonJson = parseApiError(json, 502, null, "<html>bad gateway</html>")
        assertEquals(502, nonJson.httpStatus)
        assertEquals(50201, nonJson.code)
        assertTrue(nonJson.message!!.contains("服务器"))
        val empty = parseApiError(json, 404, null, null)
        assertEquals(404, empty.httpStatus)
        assertEquals(40400, empty.code)
        assertEquals("资源不存在", empty.message)
        val stringBody = parseApiError(json, 500, null, "boom")
        assertEquals(500, stringBody.httpStatus)
        assertEquals(50001, stringBody.code)
    }

    @Test
    fun apiCallApis_acceptCodeZeroWithNullData_andEmptyEnvelopeLikeFull() = runBlocking {
        val full = apiCallFull(json) { ApiEnvelope<String>(code = 0, msg = "ok", data = null) }
        assertTrue(full.isSuccess)
        assertNull(full.getOrNull()!!.data)

        // apiCall 与 apiCallRetry 同样接受 code=0 data=null（不再当作错误）
        val single: Result<String?> = apiCall(json) { ApiEnvelope<String>(code = 0, msg = "ok", data = null) }
        assertTrue(single.isSuccess)
        assertNull(single.getOrNull())

        val retry: Result<String?> = apiCallRetry(json) { ApiEnvelope<String>(code = 0, msg = "ok", data = null) }
        assertTrue(retry.isSuccess)
        assertNull(retry.getOrNull())

        // Retrofit 204/空 body 可能返回 null：apiCallFull/apiCall 均视为空成功信封
        val fullNull = apiCallFull<String>(json) { null }
        assertTrue(fullNull.isSuccess)
        assertNull(fullNull.getOrNull()!!.data)
        val callNull: Result<Unit?> = apiCall(json) { null }
        assertTrue(callNull.isSuccess)
        assertNull(callNull.getOrNull())

        // data 必需端点经 requireData 把 code=0/data=null 转为明确失败（不向调用方泄漏 null）
        val required = apiCall(json) { ApiEnvelope<String>(code = 0, msg = "ok", data = null) }
            .requireData("服务端未返回会话信息")
        assertTrue(required.isFailure)
        assertEquals("服务端未返回会话信息", required.exceptionOrNull()!!.message)
    }

    @Test
    fun apiCallFull_businessFailure_preservesCodeDetailsAndDoesNotLogMessage() = runBlocking {
        val logs = mutableListOf<String>()
        val original = netLogger
        netLogger = { logs.add(it) }
        try {
            val result = apiCallFull(json) {
                ApiEnvelope<String>(
                    code = 42201,
                    msg = "参数校验失败 secret-token-should-not-log",
                    data = null,
                    details = JsonPrimitive("field detail"),
                )
            }
            assertTrue(result.isFailure)
            val error = result.exceptionOrNull() as ApiException
            assertNull(error.httpStatus)
            assertEquals(42201, error.code)
            assertTrue(error.message!!.contains("参数校验失败"))
            assertNotNull(error.details)
            assertTrue(logs.isNotEmpty())
            assertTrue(logs.none { it.contains("secret-token-should-not-log") })
            assertTrue(logs.none { it.contains("参数校验失败") })
        } finally {
            netLogger = original
        }
    }

    @Test
    fun apiCallFull_httpErrorParsesEnvelopeAndDetails() = runBlocking {
        val fixture = TestFixtures.fixtureError("error-422-details.json")
        val ex = httpException(422, fixture.body, fixture.headers)
        val result = apiCallFull<String>(json) { throw ex }
        val error = result.exceptionOrNull() as ApiException
        assertEquals(422, error.httpStatus)
        assertEquals(42201, error.code)
        assertTrue(error.message!!.contains("参数校验失败"))
        assertEquals(2, error.details?.jsonArray?.size)

        val checklist = TestFixtures.fixtureError("error-404-checklist.json")
        val missing = apiCallFull<String>(json) { throw httpException(404, checklist.body, checklist.headers) }
        val missingError = missing.exceptionOrNull() as ApiException
        assertEquals(404, missingError.httpStatus)
        assertEquals(40402, missingError.code)
        assertEquals("checklist_not_found", missingError.machineCode)

        // 真实 Retry-After 响应头经 Retrofit/HttpException 路径保留（503 fixture 头 Retry-After: 3）
        val headered = fixtureHttpException("error-503-retry-after.json")
        val headerResult = apiCallFull<String>(json) { throw headered }
        val headerError = headerResult.exceptionOrNull() as ApiException
        assertEquals(503, headerError.httpStatus)
        assertEquals(3L, headerError.retryAfterSeconds)
        assertEquals(true, headerError.retryable)
        // 503-retry-after fixture 的响应体没有 retry_after_seconds，3 秒只来自响应头
    }

    @Test
    fun apiCallFull_ioErrorAndUnexpectedErrorAndCancellation() = runBlocking {
        val io = apiCallFull<String>(json) { throw IOException("https://secret.example/path?token=abc") }
        val ioError = io.exceptionOrNull() as ApiException
        assertEquals(0, ioError.code)
        assertNull(ioError.httpStatus)
        assertEquals("网络连接失败，请检查网络后重试", ioError.message)
        assertFalse(ioError.message!!.contains("secret"))

        val unexpected = apiCallFull<String>(json) { throw IllegalStateException("bad json body") }
        val unexpectedError = unexpected.exceptionOrNull() as ApiException
        assertEquals(BizCode.SERVER_ERROR, unexpectedError.code)

        try {
            apiCallFull<String>(json) { throw CancellationException("cancelled") }
            fail("CancellationException should be rethrown")
        } catch (expected: CancellationException) {
            assertEquals("cancelled", expected.message)
        }
    }

    @Test
    fun apiCallWithRetry_retriesNetworkErrorsWithExponentialBackoffAndJitter() = runBlocking {
        val delays = mutableListOf<Long>()
        var calls = 0
        val result = apiCallWithRetry(
            json = json,
            maxRetries = 2,
            random = { 0.5 },
            sleeper = { delays.add(it) },
        ) {
            calls += 1
            if (calls <= 2) throw IOException("down")
            ApiEnvelope(code = 0, msg = "ok", data = "done")
        }
        assertTrue(result.isSuccess)
        assertEquals("done", result.getOrNull()!!.data)
        assertEquals(listOf(500L, 1000L), delays)
        assertEquals(3, calls)
    }

    @Test
    fun apiCallWithRetry_honorsRetryAfterAndCaps_notBlindlyRetry429() = runBlocking {
        val delays = mutableListOf<Long>()
        var calls = 0
        val retry503 = apiCallWithRetry(json, maxRetries = 2, random = { 0.5 }, sleeper = { delays.add(it) }) {
            calls += 1
            if (calls == 1) {
                // 503 fixture 仅通过响应头 Retry-After: 3 提供等待时间，覆盖真实头路径
                throw fixtureHttpException("error-503-retry-after.json")
            }
            ApiEnvelope(code = 0, msg = "ok", data = "ok")
        }
        assertTrue(retry503.isSuccess)
        assertEquals(listOf(3000L), delays)

        // 显式 retryable=false 的 503 不自动重试（与 Web 一致）
        val notRetryableDelays = mutableListOf<Long>()
        var notRetryableCalls = 0
        val notRetryable = apiCallWithRetry<String>(json, maxRetries = 2, sleeper = { notRetryableDelays.add(it) }) {
            notRetryableCalls += 1
            throw fixtureHttpException("error-503-not-retryable.json")
        }
        assertTrue(notRetryable.isFailure)
        assertEquals(1, notRetryableCalls)
        assertTrue(notRetryableDelays.isEmpty())
        assertEquals(false, (notRetryable.exceptionOrNull() as ApiException).retryable)

        // 429 没有 Retry-After：不盲目重试
        val delays2 = mutableListOf<Long>()
        var attempts429 = 0
        val noRetry = apiCallWithRetry<String>(json, maxRetries = 2, random = { 0.5 }, sleeper = { delays2.add(it) }) {
            attempts429 += 1
            throw httpException(429, TestFixtures.fixtureError("error-429-no-retry-after.json").body)
        }
        assertTrue(noRetry.isFailure)
        assertEquals(1, attempts429)
        assertTrue(delays2.isEmpty())

        // 429 有 Retry-After=2：按等待头重试
        val delays3 = mutableListOf<Long>()
        var attempts429b = 0
        val retry = apiCallWithRetry<String>(json, maxRetries = 1, random = { 0.5 }, sleeper = { delays3.add(it) }) {
            attempts429b += 1
            throw httpException(429, """{"code":42901,"msg":"操作过于频繁"}""", Headers.headersOf("Retry-After", "2"))
        }
        // 响应体没有 retry_after_seconds：等待 2 秒只来自真实 Retry-After 响应头
        assertTrue(retry.isFailure)
        assertEquals(2, attempts429b)
        assertEquals(listOf(2000L), delays3)

        // 429 等待超过上限：不等待直接失败并保留秒数
        val tooLong = ApiException(42901, "稍后再试", httpStatus = 429, retryAfterSeconds = 60)
        val delays4 = mutableListOf<Long>()
        var attemptsLong = 0
        val longResult = apiCallWithRetry<String>(json, maxRetries = 2, sleeper = { delays4.add(it) }) {
            attemptsLong += 1
            throw HttpException(
                Response.error<Any>(
                    429,
                    """{"code":42901,"msg":"稍后再试","retry_after_seconds":60}"""
                        .toResponseBody("application/json".toMediaType()),
                ),
            )
        }
        assertTrue(longResult.isFailure)
        assertEquals(1, attemptsLong)
        assertTrue(delays4.isEmpty())
        assertEquals(60L, tooLong.retryAfterSeconds)

        // 401/403/404/409/422 不重试
        for (status in listOf(401, 403, 404, 409, 422)) {
            var attempts = 0
            val r = apiCallWithRetry<String>(json, maxRetries = 2, sleeper = { }) {
                attempts += 1
                throw HttpException(
                    Response.error<Any>(status, "{}".toResponseBody("application/json".toMediaType())),
                )
            }
            assertTrue(r.isFailure)
            assertEquals("status $status", 1, attempts)
        }
    }

    @Test
    fun computeRetryDelayMs_jitterRetryAfterAndCap() {
        assertEquals(500L, computeRetryDelayMs(0, null, random = { 0.5 }))
        assertEquals(1000L, computeRetryDelayMs(1, null, random = { 0.5 }))
        assertEquals(2000L, computeRetryDelayMs(0, 2, random = { 0.5 }))
        assertEquals(30_000L, computeRetryDelayMs(10, null, random = { 0.5 }))
        assertNull(computeRetryDelayMs(0, 60, random = { 0.5 }))
        val minJitter = computeRetryDelayMs(0, null, random = { 0.0 })
        val maxJitter = computeRetryDelayMs(0, null, random = { 1.0 })
        assertEquals(400L, minJitter)
        assertEquals(600L, maxJitter)
    }

    private data class Case(
        val file: String,
        val code: Int,
        val machineCode: String,
        val retryAfter: Long?,
        val messagePart: String,
    )
}
