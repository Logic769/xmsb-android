package com.xmsb.app.ui.job

import androidx.lifecycle.SavedStateHandle
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.job.JobPhase
import com.xmsb.app.data.job.JobPollingConfig
import com.xmsb.app.data.job.JobPollingRunner
import com.xmsb.app.data.job.JobPollingSession
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.repo.JobRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP8：作业列表 single-flight/sequence/取消、详情 merge 列表、SavedState 恢复轮询意图、停止轮询不伪造取消。 */
class JobsViewModelWp8Test {

    private val json = TestSupport.json

    private fun fixture(name: String): JobInfo {
        val obj = com.xmsb.app.TestFixtures.obj(name)
        return json.decodeFromString(JobInfo.serializer(), obj["data"]!!.toString())
    }

    private val queued = fixture("jobs-queued.json")
    private val running = fixture("jobs-running-progress.json")
    private val partial = fixture("jobs-succeeded-partial.json")

    private fun fastSession() = JobPollingSession(
        config = JobPollingConfig(
            initialIntervalMs = 5L,
            maxIntervalMs = 10L,
            maxServerWaitMs = 20L,
            networkBackoffMs = List(6) { 2L },
        ),
        random = { 0.5 },
    )

    private fun viewModel(
        api: com.xmsb.app.data.remote.ApiService,
        scope: CoroutineScope,
        saved: SavedStateHandle? = null,
    ): JobsViewModel {
        val repo = JobRepository(api, json)
        val session = fastSession()
        val runner = JobPollingRunner(session, { id -> repo.get(id) })
        return JobsViewModel(repo, session, runner, { scope }, saved)
    }

    @Test
    fun loadJobs_singleFlight_forceCancelsAndLateResponseCannotOverwrite() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val firstGate = CompletableDeferred<Unit>()
            val calls = java.util.concurrent.atomic.AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("listJobs", name)
                val call = calls.incrementAndGet()
                if (call == 1) {
                    runBlocking { firstGate.await() }
                    ok(listOf(queued))
                } else {
                    ok(listOf(running.copy(id = "job-2")))
                }
            }
            val vm = viewModel(api, scope)
            vm.loadJobs()
            awaitUntil { calls.get() == 1 && vm.state.value.listLoading }
            vm.loadJobs() // 在途：single-flight，不发第二次请求
            delay(30)
            assertEquals(1, calls.get())

            vm.loadJobs(force = true) // 显式换代：取消旧请求，发新请求
            awaitUntil { vm.state.value.jobs.singleOrNull()?.id == "job-2" && !vm.state.value.listLoading }
            assertEquals(2, calls.get())

            firstGate.complete(Unit) // 旧请求迟到返回：不得覆盖新列表
            delay(60)
            assertEquals(2, calls.get())
            assertEquals("job-2", vm.state.value.jobs.single().id)
            assertEquals("running", vm.state.value.jobs.single().status)
            assertFalse(vm.state.value.listLoading)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun loadJobs_failureKeepsOldListAndShowsError() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            var fail = false
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("listJobs", name)
                if (fail) throw RuntimeException("boom") else ok(listOf(queued))
            }
            val vm = viewModel(api, scope)
            vm.loadJobs()
            awaitUntil { vm.state.value.jobs.size == 1 && !vm.state.value.listLoading }
            fail = true
            vm.loadJobs()
            awaitUntil { vm.state.value.listError != null && !vm.state.value.listLoading }
            assertEquals(1, vm.state.value.jobs.size)
            assertEquals("job-1", vm.state.value.jobs.first().id)
            assertTrue(vm.state.value.listError!!.isNotBlank())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun detailResult_isMergedIntoMatchingListItemOnly() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val other = running.copy(id = "job-2")
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "listJobs" -> ok(listOf(queued, other))
                    "getJob" -> {
                        assertEquals("job-1", args!![0] as String)
                        ok(partial)
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = viewModel(api, scope)
            vm.loadJobs()
            awaitUntil { vm.state.value.jobs.size == 2 && !vm.state.value.listLoading }
            vm.selectJob("job-1")
            awaitUntil { vm.state.value.terminal }
            val list = vm.state.value.jobs
            assertEquals(2, list.size)
            assertEquals("job-1", list[0].id)
            assertEquals("succeeded", list[0].status)
            assertEquals(true, list[0].partial)
            assertEquals(83, list[0].progress?.percent)
            // 其它作业不受影响
            assertEquals("job-2", list[1].id)
            assertEquals("running", list[1].status)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun stopPolling_persistsIntentFalse_keepsQueuedServerStatus_andRestoresWithoutRequests() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val calls = java.util.concurrent.atomic.AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "getJob" -> {
                        calls.incrementAndGet()
                        ok(queued)
                    }
                    else -> error("unexpected $name")
                }
            }
            val handle = SavedStateHandle()
            val first = viewModel(api, scope, handle)
            first.selectJob("job-1")
            awaitUntil { first.state.value.job?.status == "queued" && calls.get() >= 1 }
            first.stopPolling()
            val stopped = first.state.value
            assertEquals("queued", stopped.job?.status) // 不伪造 cancelled
            assertFalse(stopped.statusLabel.contains("取消"))
            assertEquals("user", stopped.stopReason)
            assertEquals(JobPhase.MANUAL, stopped.phase)
            assertEquals("job-1", handle.get<String>("jobs_selected_job_id"))
            assertEquals(false, handle.get<Boolean>("jobs_polling_intent"))
            assertTrue(stopped.retryText.contains("已停止自动刷新"))
            assertTrue(stopped.canRefresh)

            // 轮询停止后不再自动发请求；重建后仍恢复 selectedJobId 且不自动发请求
            val callsAfterStop = calls.get()
            delay(40)
            assertEquals(callsAfterStop, calls.get())

            val restored = viewModel(api, scope, handle)
            delay(60)
            assertEquals(callsAfterStop, calls.get())
            assertEquals("job-1", restored.state.value.selectedJobId)
            assertEquals(JobPhase.MANUAL, restored.state.value.phase)
            assertEquals("user", restored.state.value.stopReason)
            assertTrue(restored.state.value.statusLabel.contains("已停止自动刷新"))
            assertFalse(restored.state.value.statusLabel.contains("取消"))
            assertTrue(restored.state.value.canRefresh)

            restored.refreshNow()
            awaitUntil { restored.state.value.job?.status == "queued" && calls.get() > callsAfterStop }
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun savedState_pollingIntentTrue_restoresSelectionAndContinuesPolling() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val calls = java.util.concurrent.atomic.AtomicInteger(0)
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("getJob", name)
                calls.incrementAndGet()
                ok(partial)
            }
            val handle = SavedStateHandle(
                mapOf(
                    "jobs_selected_job_id" to "job-9",
                    "jobs_polling_intent" to true,
                ),
            )
            val vm = viewModel(api, scope, handle)
            awaitUntil { vm.state.value.terminal }
            assertTrue(calls.get() >= 1)
            assertEquals("job-9", vm.state.value.selectedJobId)
            assertNotNull(vm.state.value.job)
            assertEquals("succeeded", vm.state.value.job?.status)
        } finally {
            scope.cancel()
        }
    }
}