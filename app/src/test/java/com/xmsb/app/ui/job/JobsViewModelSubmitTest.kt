package com.xmsb.app.ui.job

import com.xmsb.app.TestFixtures
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.job.JobPhase
import com.xmsb.app.data.job.JobPollingConfig
import com.xmsb.app.data.job.JobPollingRunner
import com.xmsb.app.data.job.JobPollingSession
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.repo.JobRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/** WP6：JobsViewModel 提交作业单飞、幂等 key、202 queued 接入轮询、失败保留输入与停止轮询≠取消服务端。 */
class JobsViewModelSubmitTest {

    private val json = TestSupport.json

    private fun fixture(name: String): JobInfo =
        json.decodeFromString(JobInfo.serializer(), TestFixtures.obj(name)["data"]!!.toString())

    private val queued = fixture("jobs-queued.json")
    private val partial = fixture("jobs-succeeded-partial.json")

    private fun fastSession() = JobPollingSession(
        config = JobPollingConfig(
            initialIntervalMs = 10L,
            maxIntervalMs = 20L,
            maxServerWaitMs = 60_000L,
            networkBackoffMs = List(6) { 5L },
        ),
        random = { 0.5 },
    )

    private fun viewModel(
        api: ApiService,
        scope: CoroutineScope,
        keyFactory: () -> String = { "key-1" },
    ): JobsViewModel {
        val repo = JobRepository(api, json)
        val session = fastSession()
        val runner = JobPollingRunner(session, { id -> repo.get(id) })
        return JobsViewModel(repo, session, runner, { scope }, null, keyFactory)
    }

    private fun httpError(status: Int, body: String): HttpException = HttpException(
        Response.error<Any>(status, body.toResponseBody("application/json".toMediaType())),
    )

    @Test
    fun submit_isSingleFlight_sendsPayloadAndKey_and202QueuedPollsToTerminal() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val gate = CompletableDeferred<Unit>()
            val submitCalls = AtomicInteger(0)
            val getCalls = AtomicInteger(0)
            var capturedPayload: JsonObject? = null
            var capturedKey: String? = null
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "submitJob" -> {
                        submitCalls.incrementAndGet()
                        capturedPayload = args!![0] as JsonObject
                        capturedKey = args[1] as String?
                        runBlocking { gate.await() }
                        ok(queued)
                    }
                    "getJob" -> {
                        getCalls.incrementAndGet()
                        ok(partial)
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = viewModel(api, scope)
            val payload = buildJsonObject {
                put("type", "crawl")
                put("limit", 10)
            }
            vm.submitJob(payload)
            awaitUntil { vm.state.value.submitting && submitCalls.get() == 1 }
            // 提交在途：重复点击被忽略
            vm.submitJob(payload)
            delay(30)
            assertEquals(1, submitCalls.get())
            assertTrue(vm.state.value.submitting)
            assertEquals(payload, vm.state.value.submitPayload)

            gate.complete(Unit)
            awaitUntil { vm.state.value.terminal && !vm.state.value.submitting }
            val st = vm.state.value
            assertEquals(1, submitCalls.get())
            assertEquals(payload, capturedPayload)
            assertEquals("key-1", capturedKey)
            assertEquals("job-1", st.selectedJobId)
            assertNotNull(st.job)
            assertEquals("succeeded", st.job?.status)
            assertTrue(st.jobs.any { it.id == "job-1" })
            assertNull(st.submitError)
            assertEquals(payload, st.submitPayload)
            assertTrue("202 queued 后应接入现有轮询", getCalls.get() >= 1)

            // 成功后保留的输入不得作为“重试”再次提交创建请求
            val submitCallsAfterSuccess = submitCalls.get()
            vm.retrySubmit()
            delay(50)
            assertEquals("成功后 retrySubmit 不应再次发起创建请求", submitCallsAfterSuccess, submitCalls.get())
            assertNull(vm.state.value.submitError)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun submitSuccessWhileBackground_savesJobWithoutPolling_thenResumesOnForeground() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val gate = CompletableDeferred<Unit>()
            val submitCalls = AtomicInteger(0)
            val getCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "submitJob" -> {
                        submitCalls.incrementAndGet()
                        runBlocking { gate.await() }
                        ok(queued)
                    }
                    "getJob" -> {
                        getCalls.incrementAndGet()
                        ok(partial)
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = viewModel(api, scope)
            val payload = buildJsonObject { put("type", "crawl") }
            vm.submitJob(payload)
            awaitUntil { vm.state.value.submitting && submitCalls.get() == 1 }
            // 提交等待期间进入后台；成功响应到达时不得在后台启动轮询
            vm.onBackground()
            gate.complete(Unit)
            awaitUntil { vm.state.value.selectedJobId == "job-1" && !vm.state.value.submitting }
            delay(80)
            var st = vm.state.value
            assertEquals("后台不应启动轮询请求", 0, getCalls.get())
            assertEquals(JobPhase.PAUSED, st.phase)
            assertTrue(st.jobs.any { it.id == "job-1" })
            assertEquals("job-1", st.job?.id)

            // 回到前台后继续轮询
            vm.onForeground()
            awaitUntil { getCalls.get() >= 1 && vm.state.value.terminal }
            st = vm.state.value
            assertEquals("job-1", st.job?.id)
            assertTrue(st.terminal)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun submit503_keepsInputAndReusesSameIdempotencyKeyOnRetry() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = true
            val keys = Collections.synchronizedList(mutableListOf<String?>())
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "submitJob" -> {
                        keys += args!![1] as String?
                        if (fail) {
                            throw httpError(503, """{"code":50301,"msg":"服务暂停","retry_after_seconds":2}""")
                        }
                        ok(queued)
                    }
                    "getJob" -> ok(partial)
                    else -> error("unexpected $name")
                }
            }
            var keySeq = 0
            val vm = viewModel(api, scope) { "key-${++keySeq}" }
            val payload = buildJsonObject { put("type", "extract") }
            vm.submitJob(payload)
            awaitUntil { vm.state.value.submitError != null && !vm.state.value.submitting }
            var st = vm.state.value
            assertEquals(payload, st.submitPayload)
            assertNotNull(st.submitError)
            assertFalse(st.submitError!!.contains("Traceback"))
            assertTrue(st.submitError!!.contains("服务"))
            assertNotNull(st.submitErrorPhase)
            assertEquals(1, keys.size)

            fail = false
            vm.retrySubmit()
            awaitUntil { vm.state.value.terminal && !vm.state.value.submitting }
            assertEquals(2, keys.size)
            assertEquals("key-1", keys[0])
            assertEquals("503 重试应复用同一 Idempotency-Key", keys[0], keys[1])
            st = vm.state.value
            assertNull(st.submitError)
            assertEquals("job-1", st.selectedJobId)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun submit400_clientRejected_usesNewKeyOnNextAttempt() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = true
            val keys = Collections.synchronizedList(mutableListOf<String?>())
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "submitJob" -> {
                        keys += args!![1] as String?
                        if (fail) {
                            throw httpError(400, """{"code":40001,"msg":"参数有误","data":null}""")
                        }
                        ok(queued)
                    }
                    "getJob" -> ok(partial)
                    else -> error("unexpected $name")
                }
            }
            var keySeq = 0
            val vm = viewModel(api, scope) { "key-${++keySeq}" }
            vm.submitJob(buildJsonObject { put("type", "crawl") })
            awaitUntil { vm.state.value.submitError != null && !vm.state.value.submitting }
            assertNotNull(vm.state.value.submitPayload)
            fail = false
            vm.retrySubmit()
            awaitUntil { vm.state.value.terminal && !vm.state.value.submitting }
            assertEquals(2, keys.size)
            assertEquals("key-1", keys[0])
            assertEquals("key-2", keys[1])
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopPollingAfterSubmit_keepsServerJobIdAndNeverFakesCancelled() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val getCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "submitJob" -> ok(queued)
                    "getJob" -> {
                        getCalls.incrementAndGet()
                        ok(queued)
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = viewModel(api, scope)
            vm.submitJob(buildJsonObject { put("type", "crawl") })
            awaitUntil { vm.state.value.selectedJobId == "job-1" && vm.state.value.job != null && getCalls.get() >= 1 }
            vm.stopPolling()
            val st = vm.state.value
            assertEquals(JobPhase.MANUAL, st.phase)
            assertEquals("user", st.stopReason)
            assertEquals("queued", st.job?.status)
            assertFalse(st.statusLabel.contains("取消"))
            assertFalse(st.statusLabel.contains("cancelled"))
            assertTrue(st.retryText.contains("已停止自动刷新"))
            val callsAfterStop = getCalls.get()
            delay(60)
            assertEquals(callsAfterStop, getCalls.get())
        } finally {
            scope.cancel()
        }
    }
}
