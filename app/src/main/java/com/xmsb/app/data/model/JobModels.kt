package com.xmsb.app.data.model

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/** 兼容服务端把 analysis_run_id 等字段写成数字或字符串（旧 fixture 为 "ar-1"，新 fixture 为 101）。 */
@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
object FlexibleStringSerializer : KSerializer<String?> {
    override val descriptor = PrimitiveSerialDescriptor("FlexibleString", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String? {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            if (element is JsonNull) return null
            return element.jsonPrimitive.contentOrNull ?: element.jsonPrimitive.content
        }
        return decoder.decodeString()
    }

    override fun serialize(encoder: Encoder, value: String?) {
        if (value == null) encoder.encodeNull() else encoder.encodeString(value)
    }
}

/**
 * 异步作业模型（GET/POST /v1/jobs，契约对齐 wp4-queue-design.md §9.1）。
 * - 旧 4 字段 id/status/payload/result/error/created_at/started_at/finished_at 兼容；
 * - 新增 progress/attempts/retry_after_at/retry_after_seconds/partial/degraded/
 *   error_category/heartbeat_at/analysis_run_id/run_uid 全部可空/带默认值；
 * - status 保留字符串形态，兼容未来 cancelled/partial 等服务端状态，未知状态不崩。
 */
@Serializable
data class JobProgress(
    val total: Int = 0,
    val succeeded: Int = 0,
    val running: Int = 0,
    val queued: Int = 0,
    val retryable: Int = 0,
    val failed: Int = 0,
    val skipped: Int = 0,
    val percent: Int = 0,
    @SerialName("by_stage") val byStage: JsonObject? = null,
)

@Serializable
data class JobAttempts(
    @SerialName("max_attempts") val maxAttempts: Int? = null,
    @SerialName("max_retry_count") val maxRetryCount: Int? = null,
    @SerialName("total_retries") val totalRetries: Int? = null,
    @SerialName("provider_attempts") val providerAttempts: Int? = null,
    @SerialName("budget_deferrals") val budgetDeferrals: Int? = null,
    @SerialName("by_category") val byCategory: JsonObject? = null,
)

/** WP1 additive：作业恢复提示（用户可见阶段/暂停原因/下一步），旧服务缺失时按字段派生。 */
@Serializable
data class JobRecovery(
    val state: String? = null,
    val paused: Boolean? = null,
    @SerialName("reason_code") val reasonCode: String? = null,
    val reason: String? = null,
    @SerialName("retry_after") val retryAfter: String? = null,
    @SerialName("retry_after_seconds") val retryAfterSeconds: Long? = null,
    @SerialName("next_action") val nextAction: String? = null,
    @SerialName("resume_available") val resumeAvailable: Boolean? = null,
    @SerialName("auto_resume") val autoResume: Boolean? = null,
    @SerialName("auto_resume_enabled") val autoResumeEnabled: Boolean? = null,
    @SerialName("auto_resume_attempts") val autoResumeAttempts: Int? = null,
    @SerialName("auto_resume_max_attempts") val autoResumeMaxAttempts: Int? = null,
    @SerialName("auto_resume_exhausted") val autoResumeExhausted: Boolean? = null,
)

@Serializable
data class JobInfo(
    val id: String = "",
    val status: String = "queued",
    val payload: JsonElement? = null,
    val result: JsonElement? = null,
    val error: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("started_at") val startedAt: String? = null,
    @SerialName("finished_at") val finishedAt: String? = null,
    @Serializable(with = FlexibleStringSerializer::class)
    @SerialName("analysis_run_id") val analysisRunId: String? = null,
    @SerialName("run_uid") val runUid: String? = null,
    @SerialName("heartbeat_at") val heartbeatAt: String? = null,
    val progress: JobProgress? = null,
    val attempts: JobAttempts? = null,
    @SerialName("retry_after_at") val retryAfterAt: String? = null,
    @SerialName("retry_after_seconds") val retryAfterSeconds: Long? = null,
    val partial: Boolean = false,
    val degraded: Boolean = false,
    @SerialName("error_category") val errorCategory: String? = null,
    @SerialName("cancel_requested_at") val cancelRequestedAt: String? = null,
    @SerialName("terminal_reason") val terminalReason: String? = null,
    /** WP1 恢复信息（旧服务缺失为 null，客户端按顶层字段兜底）。 */
    val recovery: JobRecovery? = null,
    /** POST /v1/jobs 幂等重放 additive 标记（旧服务缺失按首次响应处理）。 */
    @SerialName("idempotent_replay") val idempotentReplay: Boolean? = null,
    @SerialName("recovery_attempts") val recoveryAttempts: Int? = null,
    @SerialName("last_recovery_at") val lastRecoveryAt: String? = null,
)

object JobStatuses {
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val SUCCEEDED = "succeeded"
    const val PARTIAL = "partial"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"

    val TERMINAL: Set<String> = setOf(SUCCEEDED, PARTIAL, FAILED, CANCELLED)
}

/** 契约 v2 冻结的客户端派生 view_state（服务端旧 status 语义不变）。 */
object JobViewStates {
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val PAUSED = "paused"
    const val SUCCEEDED = "succeeded"
    const val PARTIAL = "partial"
    const val DEGRADED = "degraded"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"
    const val UNKNOWN = "unknown"
}

private val PAUSE_ERROR_CATEGORIES = setOf("budget", "circuit_open", "kill_switch")

/** paused 派生：queued + recovery.paused / 暂停类 error_category / 正等待时间 + error_category。 */
fun isJobPaused(job: JobInfo?): Boolean {
    if (job == null || job.status != JobStatuses.QUEUED) return false
    if (job.recovery?.paused == true) return true
    val category = job.errorCategory?.trim().orEmpty()
    if (category in PAUSE_ERROR_CATEGORIES) return true
    val wait = job.retryAfterSeconds
    return wait != null && wait > 0 && category.isNotEmpty()
}

/**
 * 契约 v2 §4.1 冻结优先级（Web/Android 同逻辑）：
 * cancelled → failed → partial → degraded → succeeded → paused → queued → running → unknown。
 * 客户端停止轮询/离开页面绝不生成 cancelled。
 */
fun deriveJobViewState(job: JobInfo?): String {
    if (job == null) return JobViewStates.UNKNOWN
    val status = job.status.trim().lowercase()
    return when {
        status == JobStatuses.CANCELLED -> JobViewStates.CANCELLED
        status == JobStatuses.FAILED -> JobViewStates.FAILED
        status == JobStatuses.PARTIAL || (status == JobStatuses.SUCCEEDED && job.partial) -> JobViewStates.PARTIAL
        status == JobStatuses.SUCCEEDED && job.degraded -> JobViewStates.DEGRADED
        status == JobStatuses.SUCCEEDED -> JobViewStates.SUCCEEDED
        status == JobStatuses.QUEUED && isJobPaused(job) -> JobViewStates.PAUSED
        status == JobStatuses.QUEUED -> JobViewStates.QUEUED
        status == JobStatuses.RUNNING -> JobViewStates.RUNNING
        else -> JobViewStates.UNKNOWN
    }
}
