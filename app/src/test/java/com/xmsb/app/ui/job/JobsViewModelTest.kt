package com.xmsb.app.ui.job

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.job.JobPollingConfig
import com.xmsb.app.data.job.JobPollingRunner
import com.xmsb.app.data.job.JobPollingSession
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.repo.JobRepository
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.lang.reflect.Proxy

class JobsViewModelTest {

    private val json = TestFixtures.json

    private fun job(name: String): JobInfo =
        json.decodeFromString(JobInfo.serializer(), TestFixtures.obj(name)["data"]!!.toString())

    private val queued = job("jobs-queued.json")
    private val running = job("jobs-running-progress.json")
    private val partial = job("jobs-succeeded-partial.json")
    private val degraded = job("jobs-succeeded-degraded.json")
    private val budgetDeferred = job("jobs-budget-deferred.json")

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

    private fun fastSession() = JobPollingSession(
        config = JobPollingConfig(
            initialIntervalMs = 5L,
            maxIntervalMs = 10L,
            maxServerWaitMs = 20L,
            networkBackoffMs = List(6) { 2L },
        ),
        random = { 0.5 },
    )

    private suspend fun awaitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(1)
        }
    }

    private fun viewModel(
        api: ApiService,
        scopeProvider: () -> kotlinx.coroutines.CoroutineScope,
        session: JobPollingSession = fastSession(),
    ): JobsViewModel {
        val repo = JobRepository(api, json)
        val runner = JobPollingRunner(session, { id -> repo.get(id) })
        return JobsViewModel(repo, session, runner, scopeProvider)
    }

    @Test
    fun loadJobs_listsJobsAndShowsErrorWithoutRetryAmplification() = runBlocking {
        var listCalls = 0
        val okApi = apiProxy { name, _ ->
            assertEquals("listJobs", name)
            listCalls += 1
            ApiEnvelope(code = 0, msg = "ok", data = listOf(queued, running))
        }
        val vm = viewModel(okApi, { this })
        vm.loadJobs()
        awaitUntil { vm.state.value.jobs.size == 2 }
        assertFalse(vm.state.value.listLoading)
        assertNull(vm.state.value.listError)
        assertEquals(1, listCalls)

        val failApi = apiProxy { name, _ ->
            assertEquals("listJobs", name)
            listCalls += 1
            throw HttpException(
                Response.error<Any>(
                    503,
                    """{"code":50301,"msg":"服务暂停","retry_after_seconds":3}"""
                        .toResponseBody("application/json".toMediaType()),
                ),
            )
        }
        val failed = viewModel(failApi, { this })
        val callsBefore = listCalls
        failed.loadJobs()
        awaitUntil { failed.state.value.listError != null }
        assertTrue(failed.state.value.listError!!.contains("服务暂停"))
        assertEquals(callsBefore + 1, listCalls)
        assertFalse(failed.state.value.listLoading)
    }

    @Test
    fun selectJob_pollsToPartial_withProgressAttemptsAndWarnings() = runBlocking {
        var getCalls = 0
        val api = apiProxy { name, _ ->
            when (name) {
                "getJob" -> {
                    getCalls += 1
                    ApiEnvelope(code = 0, msg = "ok", data = if (getCalls == 1) running else partial)
                }
                else -> error("unexpected $name")
            }
        }
        val vm = viewModel(api, { this })
        vm.selectJob("job-1")
        awaitUntil { vm.state.value.terminal }

        val state = vm.state.value
        assertEquals(2, getCalls)
        assertEquals("job-1", state.selectedJobId)
        assertEquals("部分完成（成功 4 / 失败 1）", state.statusLabel)
        assertEquals(83, state.progressPercent)
        assertTrue(state.progressText.contains("成功 4 / 运行 0 / 排队 0 / 重试 0 / 失败 1 / 跳过 1（共 6）"))
        assertTrue(state.attemptsText.contains("模型尝试 5 次"))
        assertTrue(state.attemptsText.contains("重试 2 次"))
        assertTrue(state.partialWarning.contains("部分完成"))
        assertTrue(state.degradedWarning.isBlank())
        assertTrue(state.terminal)
        assertFalse(state.canStop)
        assertFalse(state.canRefresh)
        assertEquals("作业已结束，停止轮询。", state.hintText)
    }

    @Test
    fun degradedJob_showsDegradedWarningInsteadOfFullSuccess() = runBlocking {
        val api = apiProxy { _, _ -> ApiEnvelope(code = 0, msg = "ok", data = degraded) }
        val vm = viewModel(api, { this })
        vm.selectJob("job-degraded")
        awaitUntil { vm.state.value.terminal }
        val state = vm.state.value
        assertEquals("已降级完成（功能受限）", state.statusLabel)
        assertTrue(state.degradedWarning.contains("功能受限"))
        assertTrue(state.partialWarning.isBlank())
        assertFalse(state.canStop)
    }

    @Test
    fun queuedBudgetJob_showsRetryWait_stopKeepsQueued_manualRefreshContinues() = runBlocking {
        var getCalls = 0
        val api = apiProxy { name, _ ->
            assertEquals("getJob", name)
            getCalls += 1
            ApiEnvelope(
                code = 0,
                msg = "ok",
                data = if (getCalls == 1) budgetDeferred else partial,
            )
        }
        val vm = viewModel(api, { this })
        vm.selectJob("job-budget")
        awaitUntil { vm.state.value.job?.status == "queued" }
        var state = vm.state.value
        assertTrue(state.statusLabel.contains("排队等待重试"))
        assertTrue(state.retryText.contains("排队等待重试"))
        assertTrue(state.retryText.contains("秒"))
        assertTrue(state.canStop)
        assertTrue(state.canRefresh)
        assertEquals("budget", state.errorCategory)
        assertTrue(state.jobError!!.contains("预算"))

        vm.stopPolling()
        state = vm.state.value
        assertEquals("queued", state.job?.status) // 未伪造 cancelled
        assertTrue(state.hintText.isBlank() || state.retryText.contains("已停止自动刷新"))
        assertTrue(state.retryText.contains("已停止自动刷新"))
        assertFalse(state.canStop)
        assertEquals("job-budget", state.selectedJobId)

        vm.refreshNow()
        awaitUntil { vm.state.value.terminal }
        assertEquals(2, getCalls)
        assertTrue(vm.state.value.terminal)
    }

    @Test
    fun backgroundPausesAndForegroundResumesWithImmediatePoll() = runBlocking {
        var getCalls = 0
        val api = apiProxy { name, _ ->
            assertEquals("getJob", name)
            getCalls += 1
            ApiEnvelope(code = 0, msg = "ok", data = if (getCalls == 1) running else partial)
        }
        val vm = viewModel(api, { this })
        vm.selectJob("job-1")
        // 立即切后台：取消在途/等待并进入 PAUSED
        vm.onBackground()
        awaitUntil { vm.state.value.phase == com.xmsb.app.data.job.JobPhase.PAUSED }
        assertTrue(vm.state.value.hintText.contains("后台"))
        assertFalse(vm.state.value.canStop)

        val before = getCalls
        vm.onForeground()
        awaitUntil { vm.state.value.terminal }
        assertTrue(getCalls > before)
        assertTrue(vm.state.value.terminal)
    }

    @Test
    fun emptyOrMissingJobID_isHandledSafely() = runBlocking {
        var getCalls = 0
        val api = apiProxy { _, _ ->
            getCalls += 1
            throw HttpException(
                Response.error<Any>(
                    404,
                    """{"code":40403,"msg":"作业不存在或已过期"}"""
                        .toResponseBody("application/json".toMediaType()),
                ),
            )
        }
        val vm = viewModel(api, { this })
        vm.selectJob("   ")
        delay(10)
        assertEquals(0, getCalls)
        assertEquals("请选择或输入作业 ID", vm.state.value.statusLabel)

        vm.selectJob("missing")
        awaitUntil { vm.state.value.phase == com.xmsb.app.data.job.JobPhase.STOPPED }
        val state = vm.state.value
        assertEquals("作业不存在或已过期", state.statusLabel)
        assertEquals("not-found", state.stopReason)
        assertTrue(state.hintText.contains("不存在"))
        assertFalse(state.canRefresh)
        assertEquals(1, getCalls)
    }
}
