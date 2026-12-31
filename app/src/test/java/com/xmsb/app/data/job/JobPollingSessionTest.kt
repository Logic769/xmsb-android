package com.xmsb.app.data.job

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.model.JobProgress
import com.xmsb.app.data.model.JobStatuses
import com.xmsb.app.data.remote.parseIsoMillis
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class JobPollingSessionTest {

    private val json = TestFixtures.json

    private fun job(name: String): JobInfo =
        json.decodeFromString(JobInfo.serializer(), TestFixtures.obj(name)["data"]!!.toString())

    private val queued = job("jobs-queued.json")
    private val running = job("jobs-running-progress.json")
    private val partial = job("jobs-succeeded-partial.json")
    private val degraded = job("jobs-succeeded-degraded.json")
    private val budgetDeferred = job("jobs-budget-deferred.json")

    private class Clock(var now: Long = 1_800_000_000_000L)

    /** 断言当前可发起轮询并返回本次请求 token（S-7：迟到响应需持旧 token 才会被丢弃） */
    private fun JobPollingSession.beginPoll(): Long {
        assertEquals(null, preparePoll())
        return requireNotNull(currentRequestToken)
    }

    private fun schedule(value: JobPollDirective): Long {
        assertTrue("expected Schedule but was $value", value is JobPollDirective.Schedule)
        return (value as JobPollDirective.Schedule).delayMs
    }

    @Test
    fun policyConstants_matchWebSemantics() {
        assertEquals(1000L, JobPollingPolicy.INITIAL_INTERVAL_MS)
        assertEquals(15_000L, JobPollingPolicy.MAX_INTERVAL_MS)
        assertEquals(60_000L, JobPollingPolicy.SERVER_WAIT_MAX_MS)
        assertEquals(30 * 60 * 1000L, JobPollingPolicy.TOTAL_TIMEOUT_MS)
        assertEquals(5, JobPollingPolicy.MAX_CONSECUTIVE_FAILURES)
        assertEquals(1000L, JobPollingConfig().initialIntervalMs)
        assertEquals(15_000L, JobPollingConfig().maxIntervalMs)
    }

    @Test
    fun intervalStartsAt1sGrowsBy1_5xCapsAt15s_andResetsOnChange() {
        val clock = Clock()
        val session = JobPollingSession(now = { clock.now }, random = { 0.5 })
        assertEquals(1000L, schedule(session.start(queued)))
        assertEquals(JobPhase.POLLING, session.phase)

        assertEquals(1000L, schedule(session.onSuccess(running, session.beginPoll())))
        assertEquals(1000L, session.intervalMs)

        assertEquals(1500L, schedule(session.onSuccess(running, session.beginPoll())))
        assertEquals(1500L, session.intervalMs)

        assertEquals(2250L, schedule(session.onSuccess(running, session.beginPoll())))

        // 进度变化重置为 1s
        val changed = running.copy(progress = running.progress!!.copy(succeeded = 3))
        assertEquals(1000L, schedule(session.onSuccess(changed, session.beginPoll())))
        assertEquals(1000L, session.intervalMs)

        // 连续无变化增长并封顶 15s
        repeat(12) {
            assertEquals(null, session.preparePoll())
            schedule(session.onSuccess(changed, session.currentRequestToken!!))
            assertTrue(session.intervalMs <= 15_000L)
        }
        assertEquals(15_000L, session.intervalMs)
    }

    @Test
    fun terminalStatusesStopImmediately_andAlreadyTerminalJobNeverPolls() {
        for (terminal in listOf(partial, degraded, job("jobs-failed.json"), job("jobs-cancelled.json"))) {
            val session = JobPollingSession()
            schedule(session.start(queued))
            assertTrue(session.onSuccess(terminal, session.beginPoll()) is JobPollDirective.Stop)
            assertEquals(JobPhase.STOPPED, session.phase)
            assertEquals("terminal", session.stopReason)
            assertTrue(JobPollingPolicy.isTerminal(session.job))
            assertEquals(JobPollDirective.None, session.preparePoll())
        }
        val direct = JobPollingSession()
        assertTrue(direct.start(partial) is JobPollDirective.Stop)
        assertEquals(JobPhase.STOPPED, direct.phase)
        assertEquals("terminal", direct.stopReason)
        assertEquals(JobPollDirective.None, direct.preparePoll())
    }

    @Test
    fun serverRetryAfterDrivesNextWait_cappedAt60s() {
        var now = parseIsoMillis("2026-12-30T23:04:03Z")!!
        val session = JobPollingSession(now = { now }, random = { 0.5 })
        assertEquals(1000L, schedule(session.start(queued)))
        assertEquals(57_000L, schedule(session.onSuccess(budgetDeferred, session.beginPoll())))

        val longWait = budgetDeferred.copy(retryAfterSeconds = 120, retryAfterAt = null)
        val second = JobPollingSession(now = { now }, random = { 0.5 })
        schedule(second.start(queued))
        assertEquals(60_000L, schedule(second.onSuccess(longWait, second.beginPoll())))
        assertEquals(JobPhase.POLLING, second.phase)
    }

    @Test
    fun networkErrorsBackoff1_2_4_8_thenManualAfterFiveFailures_andManualRetryRecovers() {
        val session = JobPollingSession(now = { 1_800_000_000_000L }, random = { 0.5 })
        assertEquals(1000L, schedule(session.start("job-1")))
        val expectedDelays = listOf(1000L, 2000L, 4000L, 8000L)
        for (index in expectedDelays.indices) {
            val directive = session.onFailure(session.beginPoll(), IOException("down"))
            assertEquals(expectedDelays[index], schedule(directive))
            assertEquals(index + 1, session.consecutiveFailures)
            assertEquals("job-1", session.jobId)
        }
        val fifth = session.onFailure(session.beginPoll(), IOException("down"))
        assertTrue(fifth is JobPollDirective.Manual)
        assertEquals(JobPhase.MANUAL, session.phase)
        assertEquals("network", session.stopReason)
        assertEquals(5, session.consecutiveFailures)
        assertEquals("job-1", session.jobId)
        assertNotNull(session.error)
        assertEquals(JobPollDirective.None, session.preparePoll())

        // 手动刷新立即安排 0ms，成功后恢复自动轮询
        assertEquals(0L, schedule(session.refreshNow()))
        assertEquals(JobPhase.POLLING, session.phase)
        assertEquals(0, session.consecutiveFailures)
        assertEquals(1000L, schedule(session.onSuccess(running, session.beginPoll())))
        assertTrue(session.onSuccess(partial, session.beginPoll()) is JobPollDirective.Stop)
        assertEquals(JobPhase.STOPPED, session.phase)
        assertEquals("terminal", session.stopReason)
    }

    @Test
    fun retryAfterErrorSchedulesAtLeastServerWait() {
        val session = JobPollingSession(now = { 1_800_000_000_000L }, random = { 0.5 })
        schedule(session.start(queued))
        val error = ApiException(42901, "太频繁", httpStatus = 429, retryAfterSeconds = 5)
        assertEquals(5000L, schedule(session.onFailure(session.beginPoll(), error)))
        assertEquals(1, session.consecutiveFailures)
        assertEquals(JobPhase.POLLING, session.phase)
    }

    @Test
    fun terminalErrorsStopWithReasons() {
        val cases = listOf(
            Triple(404, "not-found", 40403),
            Triple(401, "unauthorized", 40101),
            Triple(403, "forbidden", 40301),
        )
        for ((status, reason, code) in cases) {
            val session = JobPollingSession()
            schedule(session.start(queued))
            val directive = session.onFailure(session.beginPoll(), ApiException(code, "错误", httpStatus = status))
            assertTrue(directive is JobPollDirective.Stop)
            assertEquals(JobPhase.STOPPED, session.phase)
            assertEquals(reason, session.stopReason)
            assertEquals("job-1", session.jobId)
            assertEquals(JobPollDirective.None, session.preparePoll())
        }
    }

    @Test
    fun hiddenPausesAndCancelsInFlight_thenVisiblePollsImmediately() {
        val session = JobPollingSession()
        assertTrue(session.start(queued, hidden = true) is JobPollDirective.Pause)
        assertEquals(JobPhase.PAUSED, session.phase)
        assertEquals(JobPollDirective.None, session.preparePoll())

        assertEquals(0L, schedule(session.onHidden(false)))
        assertEquals(JobPhase.POLLING, session.phase)
        session.beginPoll()
        assertTrue(session.inFlight)
        assertTrue(session.onHidden(true) is JobPollDirective.Pause)
        assertFalse(session.inFlight)
        assertEquals(JobPhase.PAUSED, session.phase)
        assertEquals(JobPollDirective.None, session.preparePoll())

        assertEquals(0L, schedule(session.onHidden(false)))
        // 重复设置相同 hidden 状态无副作用
        assertEquals(JobPollDirective.None, session.onHidden(false))
        assertEquals(1000L, schedule(session.onSuccess(running, session.beginPoll())))
    }

    @Test
    fun totalTimeoutTurnsManualWithoutFailingJob_andRefreshRestartsBudget() {
        val clock = Clock(0L)
        val config = JobPollingConfig(totalTimeoutMs = 1500L)
        val session = JobPollingSession(config = config, now = { clock.now }, random = { 0.5 })
        assertEquals(1000L, schedule(session.start(queued)))
        clock.now = 1000L
        assertEquals(1000L, schedule(session.onSuccess(running, session.beginPoll())))
        clock.now = 2000L
        assertTrue(session.preparePoll() is JobPollDirective.Manual)
        assertEquals(JobPhase.MANUAL, session.phase)
        assertEquals("timeout", session.stopReason)
        assertEquals("running", session.job?.status)
        assertEquals(JobPollDirective.None, session.preparePoll())

        assertEquals(0L, schedule(session.refreshNow()))
        assertEquals(JobPhase.POLLING, session.phase)
        assertTrue(session.onSuccess(partial, session.beginPoll()) is JobPollDirective.Stop)
    }

    @Test
    fun singleFlightAndStopPollingAndDispose() {
        val session = JobPollingSession()
        schedule(session.start(queued))
        session.beginPoll()
        assertTrue(session.inFlight)
        // 单飞：在途时再次 prepare/refresh 都不会放行
        assertEquals(JobPollDirective.None, session.preparePoll())
        assertEquals(JobPollDirective.None, session.refreshNow())

        assertTrue(session.stopPolling() is JobPollDirective.Manual)
        assertEquals(JobPhase.MANUAL, session.phase)
        assertEquals("user", session.stopReason)
        assertEquals(JobPollDirective.None, session.preparePoll())
        assertEquals(0L, schedule(session.refreshNow()))
        assertEquals(JobPhase.POLLING, session.phase)
        assertEquals(1000L, schedule(session.onSuccess(running, session.beginPoll())))

        assertTrue(session.stop("user") is JobPollDirective.Stop)
        assertEquals(JobPhase.STOPPED, session.phase)
        assertEquals(0L, schedule(session.refreshNow()))

        assertTrue(session.stop("disposed") is JobPollDirective.Stop)
        assertEquals(JobPollDirective.None, session.refreshNow())

        val empty = JobPollingSession()
        assertEquals(JobPollDirective.None, empty.start(""))
        assertEquals(JobPhase.IDLE, empty.phase)
        assertEquals(JobPollDirective.None, empty.refreshNow())
    }

    @Test
    fun cancellationDoesNotCountAsFailure_andBackoffJitterBounds() {
        val session = JobPollingSession(random = { 0.5 })
        schedule(session.start(queued))
        assertEquals(JobPollDirective.None, session.onFailure(session.beginPoll(), CancellationException("cancel")))
        assertFalse(session.inFlight)
        assertEquals(0, session.consecutiveFailures)
        assertEquals(JobPhase.POLLING, session.phase)

        val config = JobPollingConfig()
        assertEquals(1000L, JobPollingPolicy.networkBackoffDelay(1, config) { 0.5 })
        assertEquals(800L, JobPollingPolicy.networkBackoffDelay(1, config) { 0.0 })
        assertEquals(1200L, JobPollingPolicy.networkBackoffDelay(1, config) { 1.0 })
        assertEquals(30_000L, JobPollingPolicy.networkBackoffDelay(6, config) { 0.5 })
    }

    @Test
    fun staleResponseWithOldToken_isIgnoredAfterHideResumeAndStop() {
        val session = JobPollingSession()
        schedule(session.start("job-1"))
        val token1 = session.beginPoll()
        assertTrue(session.onHidden(true) is JobPollDirective.Pause)
        assertFalse(session.inFlight)
        assertEquals(null, session.currentRequestToken)

        // hide 后旧回调迟到：phase 保持 PAUSED，不写 job/错误
        assertEquals(JobPollDirective.None, session.onSuccess(running, token1))
        assertEquals(JobPollDirective.None, session.onFailure(token1, IOException("late")))
        assertEquals(JobPhase.PAUSED, session.phase)
        assertEquals(null, session.job)
        assertEquals(0, session.consecutiveFailures)

        // 回到前台补拉生成新 token；旧 token 在新请求在途时迟到必须被丢弃
        assertEquals(0L, schedule(session.onHidden(false)))
        val token2 = session.beginPoll()
        assertTrue(token2 != token1)
        assertTrue(session.inFlight)
        assertEquals(JobPollDirective.None, session.onSuccess(partial, token1))
        assertEquals(JobPollDirective.None, session.onFailure(token1, IOException("late")))
        assertTrue(session.inFlight)
        assertEquals(JobPhase.POLLING, session.phase)
        assertEquals(null, session.job)
        assertEquals(null, session.error)

        // 正确 token 接受
        assertEquals(1000L, schedule(session.onSuccess(running, token2)))
        assertEquals("running", session.job?.status)

        // stopPolling 使旧 token 失效：迟到响应不能把 job 改成终态，也不能复活轮询
        val token3 = session.beginPoll()
        assertTrue(session.stopPolling() is JobPollDirective.Manual)
        assertEquals(JobPollDirective.None, session.onSuccess(partial, token3))
        assertEquals(JobPhase.MANUAL, session.phase)
        assertEquals("running", session.job?.status)
        assertEquals(null, session.currentRequestToken)

        // 手动刷新后的新 token 才被接受
        assertEquals(0L, schedule(session.refreshNow()))
        val token4 = session.beginPoll()
        assertTrue(session.onSuccess(partial, token4) is JobPollDirective.Stop)
        assertEquals(JobPhase.STOPPED, session.phase)
        assertEquals("terminal", session.stopReason)
    }
}
