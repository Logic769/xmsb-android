package com.xmsb.app.data.model

import com.xmsb.app.TestFixtures
import com.xmsb.app.data.job.JobPollingPolicy
import com.xmsb.app.data.remote.parseIsoMillis
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JobModelsContractTest {

    private val json = TestFixtures.json

    private fun job(name: String): JobInfo {
        val data = TestFixtures.obj(name)["data"]!!.jsonObject
        return json.decodeFromString(JobInfo.serializer(), data.toString())
    }

    @Test
    fun oldQueuedJob_missingNewFieldsUsesDefaults() {
        val job = job("jobs-queued.json")
        assertEquals("job-1", job.id)
        assertEquals("queued", job.status)
        assertNull(job.progress)
        assertNull(job.attempts)
        assertFalse(job.partial)
        assertFalse(job.degraded)
        assertNull(job.errorCategory)
        assertFalse(JobPollingPolicy.isTerminal(job))
        assertEquals("排队中", JobPollingPolicy.statusLabel(job))
    }

    @Test
    fun runningJob_preservesProgressAttemptsAndHeartbeat() {
        val job = job("jobs-running-progress.json")
        assertEquals("running", job.status)
        val progress = job.progress!!
        assertEquals(6, progress.total)
        assertEquals(2, progress.succeeded)
        assertEquals(1, progress.running)
        assertEquals(2, progress.queued)
        assertEquals(1, progress.retryable)
        assertEquals(0, progress.failed)
        assertEquals(33, progress.percent)
        assertNotNull(progress.byStage)
        val attempts = job.attempts!!
        assertEquals(3, attempts.maxAttempts)
        assertEquals(2, attempts.maxRetryCount)
        assertEquals(1, attempts.totalRetries)
        assertEquals(4, attempts.providerAttempts)
        assertEquals(0, attempts.budgetDeferrals)
        assertEquals("2026-12-30T22:56:10Z", job.heartbeatAt)
        assertEquals("ar-1", job.analysisRunId)
        assertEquals("run-uid-1", job.runUid)
        assertEquals("运行中", JobPollingPolicy.statusLabel(job))
        assertFalse(JobPollingPolicy.isTerminal(job))
    }

    @Test
    fun succeededPartial_showsPartialNotFullSuccess() {
        val job = job("jobs-succeeded-partial.json")
        assertTrue(JobPollingPolicy.isTerminal(job))
        assertTrue(JobPollingPolicy.isPartial(job))
        assertFalse(JobPollingPolicy.isDegraded(job))
        assertEquals("partial_failure", job.errorCategory)
        assertEquals("部分完成（成功 4 / 失败 1）", JobPollingPolicy.statusLabel(job))
    }

    @Test
    fun succeededDegraded_showsDegradedWarning() {
        val job = job("jobs-succeeded-degraded.json")
        assertTrue(JobPollingPolicy.isTerminal(job))
        assertFalse(JobPollingPolicy.isPartial(job))
        assertTrue(JobPollingPolicy.isDegraded(job))
        assertEquals("已降级完成（功能受限）", JobPollingPolicy.statusLabel(job))
    }

    @Test
    fun failedAndCancelled_areTerminalWithCategoryAndReason() {
        val failed = job("jobs-failed.json")
        assertTrue(JobPollingPolicy.isTerminal(failed))
        assertEquals("分析失败，请稍后重试", failed.error)
        assertEquals("provider_timeout", failed.errorCategory)
        assertEquals("失败", JobPollingPolicy.statusLabel(failed))

        val cancelled = job("jobs-cancelled.json")
        assertTrue(JobPollingPolicy.isTerminal(cancelled))
        assertEquals("cancelled", cancelled.status)
        assertEquals("2026-12-30T22:56:00Z", cancelled.cancelRequestedAt)
        assertEquals("cancelled", cancelled.terminalReason)
        assertEquals("已取消", JobPollingPolicy.statusLabel(cancelled))
    }

    @Test
    fun budgetDeferredQueued_isNotFailureAndCarriesRetryAfter() {
        val job = job("jobs-budget-deferred.json")
        assertEquals("queued", job.status)
        assertEquals("budget", job.errorCategory)
        assertEquals(57L, job.retryAfterSeconds)
        assertEquals("2026-12-30T23:05:00Z", job.retryAfterAt)
        val now = parseIsoMillis("2026-12-30T23:04:03Z")!!
        assertEquals(57_000L, JobPollingPolicy.retryWaitMsOf(job, now))
        assertEquals(parseIsoMillis("2026-12-30T23:05:00Z"), JobPollingPolicy.retryUntilMs(job, now))
        val label = JobPollingPolicy.statusLabel(job, now)
        assertTrue(label, label.contains("排队等待重试"))
        assertTrue(label, label.contains("预计"))
    }

    @Test
    fun unknownFieldsAreIgnored_andUnknownStatusPreservedWithoutCrash() {
        val decoded = json.decodeFromString(
            JobInfo.serializer(),
            """{"id":"job-x","status":"future_state","unknown_field":123,"progress":null,"retry_after_seconds":null}""",
        )
        assertEquals("job-x", decoded.id)
        assertEquals("future_state", decoded.status)
        assertNull(decoded.progress)
        assertFalse(JobPollingPolicy.isTerminal(decoded))
        assertEquals("future_state", JobPollingPolicy.statusLabel(decoded))
    }

    @Test
    fun submitAcceptedFixture_202IsQueuedNotComplete() {
        val fixture = TestFixtures.obj("jobs-submit-accepted.json")
        val body = fixture["body"]!!.jsonObject
        assertEquals(0, body["code"].toString().toInt())
        val job = json.decodeFromString(JobInfo.serializer(), body["data"]!!.jsonObject.toString())
        assertEquals("queued", job.status)
        assertFalse(JobPollingPolicy.isTerminal(job))
        assertFalse(JobPollingPolicy.isPartial(job))
    }

    @Test
    fun changeFingerprint_sensitiveToStatusProgressAttempts_andInsensitiveToByStageKeyOrder() {
        val running = job("jobs-running-progress.json")
        val same = running.copy()
        assertEquals(JobPollingPolicy.changeFingerprint(running), JobPollingPolicy.changeFingerprint(same))

        val progressChanged = running.copy(
            progress = running.progress!!.copy(succeeded = 3),
        )
        assertTrue(
            JobPollingPolicy.changeFingerprint(progressChanged) !=
                JobPollingPolicy.changeFingerprint(running),
        )

        val attemptsChanged = running.copy(
            attempts = running.attempts!!.copy(totalRetries = 2),
        )
        assertTrue(
            JobPollingPolicy.changeFingerprint(attemptsChanged) !=
                JobPollingPolicy.changeFingerprint(running),
        )

        val ordered = Json.parseToJsonElement("""{"classify":{"succeeded":3,"running":1},"embedding":{"queued":2}}""").jsonObject
        val reordered = Json.parseToJsonElement("""{"embedding":{"queued":2},"classify":{"running":1,"succeeded":3}}""").jsonObject
        val a = running.copy(progress = running.progress!!.copy(byStage = ordered))
        val b = running.copy(progress = running.progress!!.copy(byStage = reordered))
        assertEquals(JobPollingPolicy.changeFingerprint(a), JobPollingPolicy.changeFingerprint(b))
        val canonical = JobPollingPolicy.canonicalJson(ordered)
        assertTrue(canonical.indexOf("classify") < canonical.indexOf("embedding"))
    }
}
