package com.xmsb.app.data.job

import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.model.JobStatuses
import com.xmsb.app.data.model.JobViewStates
import com.xmsb.app.data.model.deriveJobViewState
import com.xmsb.app.data.model.errorCategoryUserLabel
import com.xmsb.app.data.model.isJobPaused
import com.xmsb.app.data.model.safeUserText
import com.xmsb.app.data.remote.parseIsoMillis
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** 轮询配置；默认值与 Web 端 useJobPolling.ts 完全一致 */
data class JobPollingConfig(
    val initialIntervalMs: Long = 1000L,
    val maxIntervalMs: Long = 15_000L,
    val factor: Double = 1.5,
    val maxServerWaitMs: Long = 60_000L,
    val totalTimeoutMs: Long = 30 * 60 * 1000L,
    val maxConsecutiveFailures: Int = 5,
    val networkBackoffMs: List<Long> = listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30_000L),
    val jitterRatio: Double = 0.2,
)

object JobPollingPolicy {
    const val INITIAL_INTERVAL_MS = 1000L
    const val MAX_INTERVAL_MS = 15_000L
    const val FACTOR = 1.5
    const val SERVER_WAIT_MAX_MS = 60_000L
    const val TOTAL_TIMEOUT_MS = 30 * 60 * 1000L
    const val MAX_CONSECUTIVE_FAILURES = 5
    const val JITTER_RATIO = 0.2
    const val MAX_NETWORK_BACKOFF_MS = 30_000L
    val NETWORK_BACKOFF_MS: List<Long> = listOf(1000L, 2000L, 4000L, 8000L, 16000L, 30_000L)

    fun isTerminal(status: String): Boolean = status in JobStatuses.TERMINAL

    fun isTerminal(job: JobInfo?): Boolean = job != null && isTerminal(job.status)

    /** 契约 v2：优先按服务端 recovery 提示；view_state 仍由顶层字段派生，旧服务不崩溃。 */
    fun viewState(job: JobInfo?): String = deriveJobViewState(job)

    fun isPaused(job: JobInfo?): Boolean = deriveJobViewState(job) == JobViewStates.PAUSED

    /** 内部 error_category → 用户安全标签（未知分类不透出原文）。 */
    fun errorCategoryLabel(category: String?): String? = errorCategoryUserLabel(category)

    /** 暂停原因用户文案（不直接暴露内部 error_category）。 */
    fun pauseReason(job: JobInfo): String {
        val label = when (job.recovery?.reasonCode?.trim()?.lowercase()) {
            "budget_limit" -> "预算限制"
            "llm_circuit_open" -> "模型服务熔断"
            "job_failed" -> "作业失败"
            else -> when (job.errorCategory?.trim()?.lowercase()) {
                "budget" -> "预算限制"
                "circuit_open" -> "模型服务熔断"
                "kill_switch" -> "服务已停用"
                else -> "服务繁忙"
            }
        }
        return label
    }

    /** paused 文案：区分等待自动恢复与需手动恢复；冷却已过（retry_after_seconds=0）不显示虚假倒计时。 */
    fun pausedLabel(job: JobInfo, nowMs: Long = System.currentTimeMillis()): String {
        val reason = pauseReason(job)
        val recovery = job.recovery
        val next = recovery?.nextAction?.trim()?.lowercase().orEmpty()
        val waitSeconds = recovery?.retryAfterSeconds ?: job.retryAfterSeconds
        val hasPositiveWait = waitSeconds != null && waitSeconds > 0
        if (next == "manual_resume") {
            return if (hasPositiveWait) {
                "已暂停（$reason）：冷却中，等待手动恢复"
            } else {
                "已暂停（$reason）：冷却已结束，需手动恢复"
            }
        }
        if (next == "wait" || next == "auto_resume") {
            if (!hasPositiveWait) return "已暂停（$reason）：等待自动恢复"
            val until = retryUntilMs(job, nowMs)
            return if (until != null) {
                "已暂停（$reason）：排队等待重试，预计 ${formatClock(until)} 后可继续"
            } else {
                "已暂停（$reason）：排队等待重试"
            }
        }
        // 旧服务无 recovery：按字段兜底
        if (hasPositiveWait) {
            val until = retryUntilMs(job, nowMs)
            return if (until != null) {
                "已暂停（$reason）：排队等待重试，预计 ${formatClock(until)} 后可继续"
            } else {
                "已暂停（$reason）：排队等待重试"
            }
        }
        return if (job.errorCategory?.trim()?.lowercase() == "circuit_open") {
            "已暂停（$reason）：冷却已结束，等待手动恢复"
        } else {
            "已暂停（$reason）"
        }
    }

    /** 作业恢复提示：原因 + 下一步（用户可操作），不暴露 provider/堆栈。 */
    fun recoveryNotice(job: JobInfo?): String {
        if (job == null) return ""
        val recovery = job.recovery
        val state = deriveJobViewState(job)
        if (state == JobViewStates.PAUSED) {
            val reason = safeUserText(recovery?.reason, "作业已暂停（${pauseReason(job)}）")
            val next = when (recovery?.nextAction?.trim()?.lowercase()) {
                "wait" -> if (recovery.autoResume == true) "等待冷却结束后自动恢复" else "等待冷却后重试"
                "auto_resume" -> "将自动恢复"
                "manual_resume" -> if (recovery.resumeAvailable == true) "可手动恢复作业" else "请联系管理员手动恢复"
                "none" -> ""
                else -> if (job.errorCategory?.trim()?.lowercase() == "circuit_open") "冷却已结束，等待手动恢复" else ""
            }
            return if (next.isEmpty()) reason else "$reason；$next"
        }
        if (state == JobViewStates.FAILED) {
            val safeReason = safeUserText(recovery?.reason, "")
            if (safeReason.isNotBlank()) return safeReason
            return safeUserText(job.error, "作业执行失败，请稍后重试")
        }
        return ""
    }

    /** succeeded 且 partial=true，或 status 直接是 partial：部分目标失败但主流程完成 */
    fun isPartial(job: JobInfo?): Boolean {
        if (job == null) return false
        return job.status == JobStatuses.PARTIAL ||
            (job.status == JobStatuses.SUCCEEDED && job.partial)
    }

    /** degraded 表示阶段降级/embedding 未完成，UI 不得显示为完全成功 */
    fun isDegraded(job: JobInfo?): Boolean = job?.degraded == true

    fun canonicalJson(element: JsonElement?): String = when (element) {
        null, is JsonNull -> "null"
        is JsonPrimitive -> element.toString()
        is JsonArray -> element.joinToString(prefix = "[", postfix = "]", separator = ",") {
            canonicalJson(it)
        }
        is JsonObject -> element.keys.sorted().joinToString(prefix = "{", postfix = "}", separator = ",") {
            val keyJson = JsonPrimitive(it).toString()
            keyJson + ":" + canonicalJson(element[it])
        }
        else -> element.toString()
    }

    /** 状态/阶段进度/重试计数/错误分类变化指纹（对 by_stage/by_category 键序不敏感） */
    fun changeFingerprint(job: JobInfo?): String {
        if (job == null) return ""
        val p = job.progress
        val progressPart = if (p != null) {
            "[" + listOf(
                p.total, p.succeeded, p.running, p.queued, p.retryable, p.failed, p.skipped, p.percent,
            ).joinToString(",") + "," + canonicalJson(p.byStage) + "]"
        } else {
            "null"
        }
        val a = job.attempts
        val attemptsPart = if (a != null) {
            "[" + listOf(
                a.maxAttempts, a.maxRetryCount, a.totalRetries, a.providerAttempts, a.budgetDeferrals,
            ).joinToString(",") { it?.toString() ?: "null" } + "," + canonicalJson(a.byCategory) + "]"
        } else {
            "null"
        }
        val recovery = job.recovery
        val recoveryPart = if (recovery == null) {
            "null"
        } else {
            "{" + listOf(
                recovery.state, recovery.paused, recovery.reasonCode, recovery.nextAction,
                recovery.retryAfterSeconds, recovery.autoResumeAttempts, recovery.autoResume,
                recovery.autoResumeEnabled, recovery.resumeAvailable, recovery.autoResumeExhausted,
            ).joinToString(",") { it?.toString()?.let { v -> JsonPrimitive(v).toString() } ?: "null" } + "}"
        }
        return "{\"status\":" + JsonPrimitive(job.status) +
            ",\"progress\":" + progressPart +
            ",\"attempts\":" + attemptsPart +
            ",\"error_category\":" + (job.errorCategory?.let { JsonPrimitive(it).toString() } ?: "null") +
            ",\"recovery\":" + recoveryPart +
            ",\"partial\":" + job.partial +
            ",\"degraded\":" + job.degraded + "}"
    }

    /** 服务端给出的最早继续时间（retry_after_seconds / retry_after_at），无提示返回 null */
    fun retryWaitMsOf(job: JobInfo?, nowMs: Long = System.currentTimeMillis()): Long? {
        if (job == null) return null
        val candidates = mutableListOf<Long>()
        val seconds = job.retryAfterSeconds
        if (seconds != null && seconds >= 0) candidates.add(seconds * 1000L)
        val at = parseIsoMillis(job.retryAfterAt)
        if (at != null) candidates.add(max(0L, at - nowMs))
        if (candidates.isEmpty()) return null
        return candidates.max()
    }

    fun retryUntilMs(job: JobInfo?, nowMs: Long = System.currentTimeMillis()): Long? {
        if (job == null) return null
        val wait = retryWaitMsOf(job, nowMs) ?: return null
        val at = parseIsoMillis(job.retryAfterAt)
        val bySeconds = job.retryAfterSeconds?.let { nowMs + it * 1000L }
        return when {
            at != null && bySeconds != null -> max(at, bySeconds)
            at != null -> at
            else -> nowMs + wait
        }
    }

    fun formatClock(ms: Long): String =
        SimpleDateFormat("HH:mm", Locale.CHINA).format(Date(ms))

    /** 界面状态文案：partial/degraded 不显示为完全成功；paused 显示原因与下一步，不当失败 */
    fun statusLabel(job: JobInfo, nowMs: Long = System.currentTimeMillis()): String {
        if (isPartial(job)) {
            val p = job.progress
            return if (p != null) {
                "部分完成（成功 ${p.succeeded} / 失败 ${p.failed}）"
            } else {
                "部分完成（存在失败阶段）"
            }
        }
        if (isPaused(job)) return pausedLabel(job, nowMs)
        return when (job.status) {
            JobStatuses.SUCCEEDED -> if (job.degraded) "已降级完成（功能受限）" else "已完成"
            JobStatuses.FAILED -> "失败"
            JobStatuses.CANCELLED -> "已取消"
            JobStatuses.QUEUED -> {
                val until = retryUntilMs(job, nowMs)
                if (until != null) "排队等待重试，预计 ${formatClock(until)} 后可继续" else "排队中"
            }
            JobStatuses.RUNNING -> "运行中"
            else -> job.status
        }
    }

    fun networkBackoffDelay(
        consecutiveFailures: Int,
        config: JobPollingConfig = JobPollingConfig(),
        random: () -> Double = { Math.random() },
    ): Long {
        val index = (consecutiveFailures - 1).coerceIn(0, config.networkBackoffMs.lastIndex)
        val base = config.networkBackoffMs[index]
        val jitter = 1 - config.jitterRatio +
            random().coerceIn(0.0, 1.0) * config.jitterRatio * 2
        return min(MAX_NETWORK_BACKOFF_MS, max(0L, (base * jitter).toLong()))
    }
}

enum class JobPhase { IDLE, POLLING, PAUSED, MANUAL, STOPPED }

sealed interface JobPollDirective {
    /** 安排下一次轮询（毫秒；0 表示立即） */
    data class Schedule(val delayMs: Long) : JobPollDirective
    /** 隐藏/前后台暂停 */
    data object Pause : JobPollDirective
    /** 终态/404/401/403/dispose 停止 */
    data object Stop : JobPollDirective
    /** 停止自动轮询、保留 jobId，转手动刷新（30 分钟超时/连续失败/用户停止） */
    data object Manual : JobPollDirective
    data object None : JobPollDirective
}

/**
 * 作业轮询状态机（纯 JVM，可单测；协程/界面层按返回的 directive 调度）：
 * - 起始 1s；无变化 ×1.5 封顶 15s；状态/阶段进度/重试次数变化重置 1s；
 * - 服务端 retry_after_seconds/at 至少等待其值（封顶 60s）；
 * - 单飞（inFlight）；隐藏/STOPPED 暂停、回到前台立即补拉；
 * - 网络错误 1s→2s→4s→8s，连续 5 次失败转手动重试并保留 jobId；
 * - 404/401/403 停止；超过 30 分钟转手动刷新，不把作业判失败；
 * - 终态 succeeded/partial/failed/cancelled 停止；绝不把 202/queued 当完成。
 */
class JobPollingSession(
    val config: JobPollingConfig = JobPollingConfig(),
    private val now: () -> Long = { System.currentTimeMillis() },
    private val random: () -> Double = { Math.random() },
) {
    var phase: JobPhase = JobPhase.IDLE
        private set
    var job: JobInfo? = null
        private set
    var jobId: String = ""
        private set
    var stopReason: String = ""
        private set
    var error: String? = null
        private set
    var pollCount: Int = 0
        private set
    var consecutiveFailures: Int = 0
        private set
    var intervalMs: Long = config.initialIntervalMs
        private set
    var inFlight: Boolean = false
        private set
    /** 当前在途请求的令牌；驱动在 preparePoll 后读取并传给 onSuccess/onFailure，迟到旧响应会被忽略 */
    var currentRequestToken: Long? = null
        private set

    private var tokenSeq: Long = 0L
    private var startedAt: Long = 0L
    private var hidden: Boolean = false
    private var forceResetInterval: Boolean = false

    fun start(nextJob: JobInfo, hidden: Boolean = false): JobPollDirective {
        reset(nextJob.id, nextJob, hidden)
        if (nextJob.id.isEmpty()) {
            phase = JobPhase.IDLE
            return JobPollDirective.None
        }
        if (JobPollingPolicy.isTerminal(nextJob)) {
            phase = JobPhase.STOPPED
            stopReason = "terminal"
            return JobPollDirective.Stop
        }
        if (hidden) {
            phase = JobPhase.PAUSED
            return JobPollDirective.Pause
        }
        phase = JobPhase.POLLING
        return JobPollDirective.Schedule(intervalMs)
    }

    fun start(id: String, hidden: Boolean = false): JobPollDirective {
        reset(id, null, hidden)
        if (id.isEmpty()) {
            phase = JobPhase.IDLE
            return JobPollDirective.None
        }
        if (hidden) {
            phase = JobPhase.PAUSED
            return JobPollDirective.Pause
        }
        phase = JobPhase.POLLING
        return JobPollDirective.Schedule(intervalMs)
    }

    private fun reset(id: String, nextJob: JobInfo?, isHidden: Boolean) {
        jobId = id
        job = nextJob
        hidden = isHidden
        phase = JobPhase.IDLE
        stopReason = ""
        error = null
        pollCount = 0
        consecutiveFailures = 0
        intervalMs = config.initialIntervalMs
        inFlight = false
        currentRequestToken = null
        forceResetInterval = false
        startedAt = now()
    }

    /**
     * 检查是否可以发起下一次请求：
     * 返回 null 表示已置 inFlight=true，可以请求；
     * 否则返回应执行的 directive（暂停/超时转手动/空闲）。
     */
    fun preparePoll(): JobPollDirective? {
        if (phase != JobPhase.POLLING || inFlight || hidden) return JobPollDirective.None
        if (now() - startedAt >= config.totalTimeoutMs) {
            phase = JobPhase.MANUAL
            stopReason = "timeout"
            inFlight = false
            return JobPollDirective.Manual
        }
        tokenSeq += 1
        currentRequestToken = tokenSeq
        inFlight = true
        return null
    }

    fun onSuccess(next: JobInfo, token: Long): JobPollDirective {
        // 请求代次/令牌校验：hide/resume 或新请求之后到达的旧响应必须被丢弃，且不能改动当前状态
        if (!inFlight || token != currentRequestToken) return JobPollDirective.None
        currentRequestToken = null
        inFlight = false
        pollCount += 1
        val hadFailures = consecutiveFailures > 0
        val prev = job
        val prevFingerprint = JobPollingPolicy.changeFingerprint(prev)
        val nextFingerprint = JobPollingPolicy.changeFingerprint(next)
        job = next
        error = null
        consecutiveFailures = 0
        if (JobPollingPolicy.isTerminal(next)) {
            phase = JobPhase.STOPPED
            stopReason = "terminal"
            return JobPollDirective.Stop
        }
        if (hadFailures || forceResetInterval) {
            intervalMs = config.initialIntervalMs
            forceResetInterval = false
        } else if (prev != null && prevFingerprint == nextFingerprint) {
            intervalMs = min(config.maxIntervalMs, (intervalMs * config.factor).toLong())
        } else {
            intervalMs = config.initialIntervalMs
        }
        val serverWait = JobPollingPolicy.retryWaitMsOf(next, now())
        var delay = intervalMs
        if (serverWait != null) {
            delay = min(config.maxServerWaitMs, max(intervalMs, serverWait))
        }
        phase = JobPhase.POLLING
        stopReason = ""
        return JobPollDirective.Schedule(delay)
    }

    fun onFailure(
        token: Long,
        throwable: Throwable,
        retryAfterSeconds: Long? = (throwable as? ApiException)?.retryAfterSeconds,
    ): JobPollDirective {
        if (!inFlight || token != currentRequestToken) return JobPollDirective.None
        currentRequestToken = null
        if (throwable is CancellationException) {
            inFlight = false
            return JobPollDirective.None
        }
        inFlight = false
        pollCount += 1
        val apiError = throwable as? ApiException
        val status = apiError?.httpStatus
        if (apiError != null) {
            when {
                status == 404 || apiError.code == 40403 -> {
                    error = apiError.message ?: "作业不存在或已过期"
                    phase = JobPhase.STOPPED
                    stopReason = "not-found"
                    return JobPollDirective.Stop
                }
                status == 401 || apiError.code == 40101 -> {
                    error = apiError.message ?: "登录状态已失效，请重新登录"
                    phase = JobPhase.STOPPED
                    stopReason = "unauthorized"
                    return JobPollDirective.Stop
                }
                status == 403 || apiError.code == 40301 -> {
                    error = apiError.message ?: "当前账号无权查看该作业"
                    phase = JobPhase.STOPPED
                    stopReason = "forbidden"
                    return JobPollDirective.Stop
                }
            }
        }
        consecutiveFailures += 1
        error = throwable.message ?: "作业状态刷新失败"
        if (consecutiveFailures >= config.maxConsecutiveFailures) {
            phase = JobPhase.MANUAL
            stopReason = "network"
            return JobPollDirective.Manual
        }
        val delay = if (retryAfterSeconds != null) {
            min(config.maxServerWaitMs, max(intervalMs, retryAfterSeconds * 1000L))
        } else {
            JobPollingPolicy.networkBackoffDelay(consecutiveFailures, config, random)
        }
        phase = JobPhase.POLLING
        stopReason = ""
        return JobPollDirective.Schedule(delay)
    }

    fun onHidden(nextHidden: Boolean): JobPollDirective {
        if (nextHidden == hidden) return JobPollDirective.None
        hidden = nextHidden
        if (hidden) {
            if (phase == JobPhase.POLLING) {
                inFlight = false
                currentRequestToken = null
                phase = JobPhase.PAUSED
                return JobPollDirective.Pause
            }
            return JobPollDirective.None
        }
        if (phase == JobPhase.PAUSED) {
            if (JobPollingPolicy.isTerminal(job)) {
                phase = JobPhase.STOPPED
                stopReason = "terminal"
                return JobPollDirective.Stop
            }
            phase = JobPhase.POLLING
            return JobPollDirective.Schedule(0)
        }
        return JobPollDirective.None
    }

    fun stopPolling(): JobPollDirective {
        if (phase == JobPhase.IDLE) return JobPollDirective.None
        phase = JobPhase.MANUAL
        stopReason = "user"
        inFlight = false
        currentRequestToken = null
        return JobPollDirective.Manual
    }

    fun stop(reason: String = "user"): JobPollDirective {
        phase = JobPhase.STOPPED
        stopReason = reason
        inFlight = false
        currentRequestToken = null
        return JobPollDirective.Stop
    }

    fun refreshNow(): JobPollDirective {
        if (jobId.isEmpty()) return JobPollDirective.None
        if (phase == JobPhase.STOPPED) {
            if (stopReason == "terminal" || stopReason == "not-found" || stopReason == "disposed") {
                return JobPollDirective.None
            }
            if (hidden) {
                phase = JobPhase.PAUSED
                return JobPollDirective.Pause
            }
        } else if (phase == JobPhase.MANUAL || phase == JobPhase.PAUSED) {
            if (hidden) {
                phase = JobPhase.PAUSED
                return JobPollDirective.Pause
            }
        } else if (phase != JobPhase.POLLING) {
            return JobPollDirective.None
        }
        if (inFlight) return JobPollDirective.None
        currentRequestToken = null
        consecutiveFailures = 0
        error = null
        stopReason = ""
        intervalMs = config.initialIntervalMs
        forceResetInterval = true
        startedAt = now()
        phase = JobPhase.POLLING
        return JobPollDirective.Schedule(0)
    }
}
