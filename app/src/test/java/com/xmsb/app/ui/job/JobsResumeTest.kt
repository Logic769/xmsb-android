package com.xmsb.app.ui.job

import com.xmsb.app.TestFixtures
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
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
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.util.concurrent.atomic.AtomicInteger

/** WP9 审查 M1/S1/S9：手动恢复入口、403/409 处理、防重复、恢复按钮呈现与错误脱敏。 */
class JobsResumeTest {

    private val json = TestSupport.json

    private fun job(name: String): JobInfo =
        json.decodeFromString(JobInfo.serializer(), TestFixtures.v2Obj(name)["data"].toString())

    private fun v1Job(name: String): JobInfo =
        json.decodeFromString(JobInfo.serializer(), TestFixtures.obj(name)["data"]!!.toString())

    private fun httpError(status: Int, fixture: String): HttpException {
        val fx = TestFixtures.v2Error(fixture)
        val media = "application/json".toMediaType()
        val raw = okhttp3.Response.Builder()
            .code(status)
            .message("ERROR")
            .protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url("https://api.example.com/v1/jobs/job-demo-0001/resume").build())
            .headers(fx.headers)
            .body(fx.body.toResponseBody(media))
            .build()
        return HttpException(Response.error<Any>(fx.body.toResponseBody(media), raw))
    }

    private fun fastSession() = JobPollingSession(
        config = JobPollingConfig(
            initialIntervalMs = 150L,
            maxIntervalMs = 300L,
            maxServerWaitMs = 60_000L,
            networkBackoffMs = List(6) { 10L },
        ),
        random = { 0.5 },
    )

    private fun viewModel(api: ApiService, scope: CoroutineScope): JobsViewModel {
        val session = fastSession()
        val repo = JobRepository(api, json)
        val runner = JobPollingRunner(session, { id -> repo.get(id) })
        return JobsViewModel(repo, session, runner, { scope })
    }

    private fun queuedCopyOf(circuit: JobInfo): JobInfo = circuit.copy(
        status = "queued",
        error = null,
        errorCategory = null,
        retryAfterSeconds = null,
        retryAfterAt = null,
        recovery = circuit.recovery?.copy(
            state = "queued",
            paused = false,
            reasonCode = "",
            reason = "",
            retryAfter = null,
            retryAfterSeconds = null,
            nextAction = "none",
            resumeAvailable = false,
            autoResume = false,
            autoResumeEnabled = false,
        ),
    )

    @Test
    fun resumeSuccess_showsResumeButton_callsResume_restartsPollingWithoutFakeCancel() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val circuit = job("jobs-paused-circuit.json")
            val resumed = queuedCopyOf(circuit)
            var currentJob = circuit
            val resumeCalls = AtomicInteger(0)
            val getCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "getJob" -> {
                        getCalls.incrementAndGet()
                        ok(currentJob)
                    }
                    "resumeJob" -> {
                        resumeCalls.incrementAndGet()
                        assertEquals("job-demo-0001", args!![0] as String)
                        currentJob = resumed
                        ok(resumed)
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = viewModel(api, scope)
            vm.selectJob("job-demo-0001")
            awaitUntil { vm.state.value.job?.errorCategory == "circuit_open" && !vm.state.value.inFlight }
            var st = vm.state.value
            assertEquals("paused", st.viewState)
            assertTrue(st.showResume)
            assertTrue(st.canResume)
            assertFalse(st.resuming)
            var ui = JobsUiPresenter.resumeButton(st)
            assertTrue(ui.visible)
            assertTrue(ui.enabled)
            assertEquals("恢复作业", ui.text)

            vm.resumeJob()
            awaitUntil {
                resumeCalls.get() == 1 && !vm.state.value.resuming &&
                    vm.state.value.job?.status == "queued" && vm.state.value.job?.errorCategory == null &&
                    !vm.state.value.showResume
            }
            st = vm.state.value
            assertEquals(1, resumeCalls.get())
            assertEquals("queued", st.job?.status)
            assertFalse(st.showResume)
            assertFalse(st.canResume)
            assertNull(st.resumeError)
            assertTrue(st.resumeNotice.contains("已提交恢复"))
            ui = JobsUiPresenter.resumeButton(st)
            assertFalse(ui.visible)
            assertFalse(st.statusLabel.contains("已取消"))
            // 恢复成功后以返回的 JobInfo 继续轮询查询
            awaitUntil { getCalls.get() >= 2 }
            assertEquals("queued", vm.state.value.job?.status)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resumePending_blocksRapidDuplicateClicks_andShowsResuming() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val circuit = job("jobs-paused-circuit.json")
            val resumed = queuedCopyOf(circuit)
            val gate = CompletableDeferred<Unit>()
            val resumeCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "getJob" -> ok(circuit)
                    "resumeJob" -> {
                        resumeCalls.incrementAndGet()
                        runBlocking { gate.await() }
                        ok(resumed)
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = viewModel(api, scope)
            vm.selectJob("job-demo-0001")
            awaitUntil { vm.state.value.canResume }
            vm.resumeJob()
            awaitUntil { resumeCalls.get() == 1 && vm.state.value.resuming }
            assertTrue(vm.state.value.resuming)
            assertFalse(vm.state.value.canResume)
            val ui = JobsUiPresenter.resumeButton(vm.state.value)
            assertTrue(ui.visible)
            assertFalse(ui.enabled)
            assertEquals("恢复中…", ui.text)

            vm.resumeJob()
            delay(40)
            assertEquals(1, resumeCalls.get())
            gate.complete(Unit)
            awaitUntil {
                !vm.state.value.resuming && vm.state.value.job?.status == "queued" &&
                    vm.state.value.job?.errorCategory == null && !vm.state.value.showResume
            }
            assertEquals(1, resumeCalls.get())
            assertFalse(vm.state.value.canResume)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resume403_permission_showsUserSafeContactAdmin_andKeepsServerState() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val circuit = job("jobs-paused-circuit.json")
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "getJob" -> ok(circuit)
                    "resumeJob" -> throw httpError(403, "error-403.json")
                    else -> error("unexpected $name")
                }
            }
            val vm = viewModel(api, scope)
            vm.selectJob("job-demo-0001")
            awaitUntil { vm.state.value.canResume }
            vm.resumeJob()
            awaitUntil { vm.state.value.resumeError != null && !vm.state.value.resuming }
            val st = vm.state.value
            assertTrue(st.resumeError!!.contains("无权限恢复该作业"))
            assertTrue(st.resumeError!!.contains("管理员"))
            assertFalse(st.resumeError!!.contains("Traceback"))
            assertFalse(st.resumeError!!.contains("SQL"))
            assertEquals("queued", st.job?.status) // 失败不伪造状态
            assertEquals("paused", st.viewState)
            assertFalse(st.statusLabel.contains("已取消"))
            assertTrue(st.canResume)
            val errorUi = JobsUiPresenter.errorText(st)
            assertTrue(errorUi.contains("无权限恢复该作业"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun successfulSubmitSwitchesJob_andClearsPreviousResumeErrorAndNotice() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val circuit = job("jobs-paused-circuit.json")
            val submitted = v1Job("jobs-queued.json")
            val terminal = v1Job("jobs-succeeded-partial.json")
            val getCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "getJob" -> {
                        getCalls.incrementAndGet()
                        ok(if (args!![0] == "job-1") terminal else circuit)
                    }
                    "resumeJob" -> throw httpError(403, "error-403.json")
                    "submitJob" -> ok(submitted)
                    else -> error("unexpected $name")
                }
            }
            val vm = viewModel(api, scope)
            vm.selectJob("job-demo-0001")
            awaitUntil { vm.state.value.canResume }
            vm.resumeJob()
            awaitUntil { vm.state.value.resumeError != null && !vm.state.value.resuming }
            assertTrue(vm.state.value.resumeError!!.contains("无权限恢复该作业"))
            assertTrue(JobsUiPresenter.errorText(vm.state.value).contains("无权限恢复该作业"))

            vm.submitJob(kotlinx.serialization.json.buildJsonObject { })
            awaitUntil {
                vm.state.value.selectedJobId == "job-1" && vm.state.value.job?.id == "job-1" &&
                    vm.state.value.terminal && !vm.state.value.submitting
            }
            val st = vm.state.value
            assertEquals("job-1", st.job?.id)
            assertNull("切换作业后不得继承旧 resumeError", st.resumeError)
            assertEquals("切换作业后不得继承旧 resumeNotice", "", st.resumeNotice)
            assertFalse(st.resuming)
            assertFalse(JobsUiPresenter.errorText(st).contains("无权限恢复该作业"))
            assertFalse(JobsUiPresenter.hintText(st).contains("已提交恢复"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resume409_notResumable_refreshesLatestState_userSafe() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val circuit = job("jobs-paused-circuit.json")
            val running = job("jobs-running-progress.json")
            var currentJob = circuit
            val getCalls = AtomicInteger(0)
            val resumeCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "getJob" -> {
                        getCalls.incrementAndGet()
                        ok(currentJob)
                    }
                    "resumeJob" -> {
                        resumeCalls.incrementAndGet()
                        currentJob = running
                        throw httpError(409, "error-409-job-not-resumable.json")
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = viewModel(api, scope)
            vm.selectJob("job-demo-0001")
            awaitUntil { vm.state.value.canResume }
            val getBefore = getCalls.get()
            vm.resumeJob()
            awaitUntil {
                vm.state.value.resumeError != null && !vm.state.value.resuming &&
                    vm.state.value.job?.status == "running"
            }
            val st = vm.state.value
            assertEquals(1, resumeCalls.get())
            assertTrue(st.resumeError!!.contains("不可恢复"))
            assertTrue(st.resumeError!!.contains("刷新"))
            assertEquals("running", st.job?.status)
            assertEquals("running", st.viewState)
            assertTrue("409 后应刷新对账", getCalls.get() > getBefore)
            assertFalse(st.showResume)
            assertFalse(st.canResume)
            assertFalse(st.statusLabel.contains("已取消"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun resumeVisibility_requiresPausedManualOrAvailable_andDisabledOnResumeUnavailable() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var currentJob = job("jobs-paused-budget.json") // next_action=wait, resume_available=true
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("getJob", name)
                ok(currentJob)
            }
            val vm = viewModel(api, scope)
            vm.selectJob("job-demo-0001")
            awaitUntil { vm.state.value.job?.errorCategory == "budget" && !vm.state.value.inFlight }
            var st = vm.state.value
            assertTrue("resume_available=true 时显示恢复入口", st.showResume)
            assertTrue(st.canResume)

            currentJob = currentJob.copy(
                recovery = currentJob.recovery!!.copy(nextAction = "manual_resume", resumeAvailable = false),
            )
            vm.refreshNow()
            awaitUntil {
                if (vm.state.value.job?.recovery?.resumeAvailable != false) vm.refreshNow()
                vm.state.value.job?.recovery?.resumeAvailable == false
            }
            st = vm.state.value
            assertTrue(st.showResume)
            assertFalse(st.canResume)
            val ui = JobsUiPresenter.resumeButton(st)
            assertTrue(ui.visible)
            assertFalse(ui.enabled)
            assertTrue(ui.contentDescription.contains("管理员"))

            currentJob = job("jobs-queued.json")
            vm.refreshNow()
            awaitUntil {
                if (vm.state.value.job?.status != "queued" || vm.state.value.job?.errorCategory != null) {
                    vm.refreshNow()
                }
                vm.state.value.job?.status == "queued" && vm.state.value.job?.errorCategory == null
            }
            st = vm.state.value
            assertFalse(st.showResume)
            assertFalse(st.canResume)
            assertFalse(JobsUiPresenter.resumeButton(st).visible)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun jobsErrorAndCategory_areSanitizedInViewModelAndPresenter() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val failed = job("jobs-failed.json")
            val canary = failed.copy(
                error = "Traceback: SQLSTATE provider https://internal.secret/x",
                errorCategory = "provider_secret_category",
            )
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("getJob", name)
                ok(canary)
            }
            val vm = viewModel(api, scope)
            vm.selectJob("job-demo-0001")
            awaitUntil { vm.state.value.job != null && !vm.state.value.inFlight }
            val st = vm.state.value
            assertNotNull(st.jobError)
            assertEquals("作业执行失败，请稍后重试", st.jobError)
            for (token in listOf("Traceback", "SQLSTATE", "provider", "internal.secret")) {
                assertFalse("leaked $token in jobError", st.jobError!!.contains(token))
            }
            assertEquals("provider_secret_category", st.errorCategory)
            assertEquals("作业执行异常", st.errorCategoryLabel)
            val errorUi = JobsUiPresenter.errorText(st)
            for (token in listOf("Traceback", "SQLSTATE", "provider_secret_category", "internal.secret")) {
                assertFalse("leaked $token in errorUi", errorUi.contains(token))
            }
            assertTrue(errorUi.contains("作业执行失败"))
            assertTrue(errorUi.contains("原因：作业执行异常"))
            val meta = JobsUiPresenter.itemMeta(canary)
            assertFalse(meta.contains("provider_secret_category"))
            assertTrue(meta.contains("原因：作业执行异常"))
            // 暂停 circuit: 不显示“等待重试 0 秒”，且归因为安全标签
            val circuitMeta = JobsUiPresenter.itemMeta(job("jobs-paused-circuit.json"))
            assertFalse(circuitMeta.contains("等待重试 0 秒"))
            assertTrue(circuitMeta.contains("模型服务熔断"))
            // 按钮 presenter 边界
            assertFalse(JobsUiPresenter.resumeButton(JobsViewModel.UiState(showResume = false)).visible)
            val disabled = JobsUiPresenter.resumeButton(
                JobsViewModel.UiState(showResume = true, canResume = false, resuming = false),
            )
            assertTrue(disabled.visible)
            assertFalse(disabled.enabled)
            assertTrue(disabled.contentDescription.contains("管理员"))
        } finally {
            scope.cancel()
        }
    }
}
