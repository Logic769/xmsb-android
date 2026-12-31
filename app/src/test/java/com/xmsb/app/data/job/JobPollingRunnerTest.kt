package com.xmsb.app.data.job

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.JobInfo
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class JobPollingRunnerTest {

    private val json = TestFixtures.json

    private fun job(name: String): JobInfo =
        json.decodeFromString(JobInfo.serializer(), TestFixtures.obj(name)["data"]!!.toString())

    private val running = job("jobs-running-progress.json")
    private val partial = job("jobs-succeeded-partial.json")
    private val queued = job("jobs-queued.json")

    private suspend fun awaitUntil(timeoutMs: Long = 2_000L, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(1)
        }
    }

    private fun fastSession(maxFailures: Int = 5) = JobPollingSession(
        config = JobPollingConfig(
            initialIntervalMs = 5L,
            maxIntervalMs = 10L,
            maxServerWaitMs = 20L,
            maxConsecutiveFailures = maxFailures,
            networkBackoffMs = List(6) { 2L },
        ),
        random = { 0.5 },
    )

    @Test
    fun selectJob_pollsSequentiallyUntilTerminalAndStops() = runBlocking {
        val session = fastSession()
        var calls = 0
        var updates = 0
        val runner = JobPollingRunner(
            session = session,
            fetch = { id ->
                assertEquals("job-1", id)
                calls += 1
                Result.success(if (calls == 1) running else partial)
            },
        )
        runner.onUpdate = { updates += 1 }
        runner.selectJob(this, "job-1")
        awaitUntil { JobPollingPolicy.isPartial(session.job) }

        assertEquals(2, calls)
        assertEquals(JobPhase.STOPPED, session.phase)
        assertEquals("terminal", session.stopReason)
        assertTrue(JobPollingPolicy.isPartial(session.job))
        assertTrue(updates >= 2)
        assertFalse(runner.isRunning())
        assertEquals(JobPollDirective.None, session.preparePoll())
    }

    @Test
    fun backgroundCancelsInFlightFetch_pauseAndForegroundResumesImmediately() = runBlocking {
        val session = fastSession()
        val started = CompletableDeferred<Unit>()
        var cancelled = false
        var calls = 0
        val runner = JobPollingRunner(
            session = session,
            fetch = {
                calls += 1
                if (calls == 1) {
                    try {
                        started.complete(Unit)
                        CompletableDeferred<JobInfo>().await()
                    } finally {
                        cancelled = true
                    }
                }
                Result.success(partial)
            },
        )
        runner.selectJob(this, "job-1")
        awaitUntil { started.isCompleted }
        assertTrue(session.inFlight)

        runner.onBackground()
        awaitUntil { cancelled }
        assertEquals(JobPhase.PAUSED, session.phase)
        assertFalse(session.inFlight)
        assertEquals(null, session.currentRequestToken)
        assertEquals(1, calls) // 未触发第二次请求

        runner.onForeground(this)
        awaitUntil { JobPollingPolicy.isPartial(session.job) }
        assertEquals(2, calls)
        assertEquals(JobPhase.STOPPED, session.phase)
        assertEquals("terminal", session.stopReason)
    }

    @Test
    fun stopPolling_stopsAutoPollingWithoutFakingCancelled_andRefreshRestarts() = runBlocking {
        val session = fastSession()
        var calls = 0
        var next: JobInfo = running
        val runner = JobPollingRunner(
            session = session,
            fetch = {
                calls += 1
                Result.success(next)
            },
        )
        runner.selectJob(this, "job-1")
        awaitUntil { calls == 1 && session.job?.status == "running" }

        runner.stopPolling()
        assertEquals(JobPhase.MANUAL, session.phase)
        assertEquals("user", session.stopReason)
        assertEquals("running", session.job?.status)
        delay(30)
        assertEquals(1, calls)
        assertTrue(session.stopReason == "user")

        next = partial
        runner.refreshNow(this)
        awaitUntil { JobPollingPolicy.isPartial(session.job) }
        assertEquals(2, calls)
        assertEquals(JobPhase.STOPPED, session.phase)
        assertEquals("terminal", session.stopReason)
    }

    @Test
    fun refreshNowWhileInFlight_doesNotStackConcurrentRequests() = runBlocking {
        val session = fastSession()
        val gate = CompletableDeferred<JobInfo>()
        var active = 0
        var maxActive = 0
        var calls = 0
        val runner = JobPollingRunner(
            session = session,
            fetch = {
                calls += 1
                active += 1
                if (active > maxActive) maxActive = active
                try {
                    Result.success(gate.await())
                } finally {
                    active -= 1
                }
            },
        )
        runner.selectJob(this, "job-1")
        awaitUntil { calls == 1 }
        assertTrue(session.inFlight)

        // 在途时重复刷新/单飞：不发第二个请求
        runner.refreshNow(this)
        runner.refreshNow(this)
        delay(20)
        assertEquals(1, calls)
        assertEquals(1, maxActive)

        gate.complete(running)
        awaitUntil { session.job?.status == "running" }
        runner.stopPolling()
        assertTrue(maxActive <= 1)
    }

    @Test
    fun terminal404Stops_andNetworkFailuresTurnManualWithoutMarkingFailed() = runBlocking {
        val notFoundSession = fastSession()
        val notFoundRunner = JobPollingRunner(
            session = notFoundSession,
            fetch = { Result.failure(ApiException(40403, "作业不存在或已过期", httpStatus = 404)) },
        )
        notFoundRunner.selectJob(this, "missing")
        awaitUntil { notFoundSession.phase == JobPhase.STOPPED }
        assertEquals("not-found", notFoundSession.stopReason)
        assertEquals("作业不存在或已过期", notFoundSession.error)

        val networkSession = fastSession(maxFailures = 2)
        val networkRunner = JobPollingRunner(
            session = networkSession,
            fetch = { Result.failure(ApiException(0, "网络连接失败，请检查网络后重试")) },
        )
        networkRunner.selectJob(this, "job-1")
        awaitUntil { networkSession.phase == JobPhase.MANUAL }
        assertEquals("network", networkSession.stopReason)
        assertEquals("job-1", networkSession.jobId)
        assertEquals(null, networkSession.job)
        assertFalse(networkRunner.isRunning())
    }

    @Test
    fun disposeStopsAndPreventsRefreshRestart() = runBlocking {
        val session = fastSession()
        var calls = 0
        val runner = JobPollingRunner(session, { calls += 1; Result.success(queued) })
        runner.selectJob(this, "job-1")
        awaitUntil { calls == 1 }
        runner.dispose()
        assertEquals(JobPhase.STOPPED, session.phase)
        assertEquals("disposed", session.stopReason)
        runner.refreshNow(this)
        delay(20)
        assertEquals(1, calls)
    }
}
