package com.xmsb.app.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

/**
 * 服务端统一信封：{code, msg, data, meta}。
 * 错误时还会带 details（仅 42201 等）；兼容旧 {error:{code,message,details}}（由 ApiCall 解析）。
 */
@Serializable
data class ApiEnvelope<T>(
    val code: Int = 0,
    val msg: String = "",
    val data: T? = null,
    val meta: JsonObject? = null,
    val details: JsonElement? = null,
)

/**
 * 统一 API 异常：
 * - code：业务码（numbers 与 wire.py 对齐）
 * - machineCode：机器可读字符串码（error.code，如 checklist_not_found）
 * - httpStatus：HTTP 状态；网络错误为 null
 * - details：422 字段校验等结构化详情
 * - retryAfterSeconds：Retry-After 头优先，其次响应体 retry_after_seconds/at
 */
class ApiException(
    val code: Int,
    message: String,
    val httpStatus: Int? = null,
    val details: JsonElement? = null,
    val retryAfterSeconds: Long? = null,
    val machineCode: String? = null,
    val retryable: Boolean? = null,
    /** error.retry_after_at 原值（RFC3339 UTC），无则 null。 */
    val retryAfterAt: String? = null,
) : Exception(message)

/** WP9 契约 v2 recovery_class 枚举；两端必须给出同一分类。 */
enum class RecoveryClass(val wire: String) {
    REAUTH("reauth"),
    PERMISSION("permission"),
    NOT_FOUND("not_found"),
    CONFLICT("conflict"),
    VALIDATION("validation"),
    RETRY_WAIT("retry_wait"),
    RETRY_LATER("retry_later"),
    NONE("none"),
}

/**
 * 按契约 v2 §2.3 分类错误恢复路径：
 * - 401/unauthorized → reauth；403/permission → permission；404/业务 not_found → not_found；
 * - 409 → conflict；400/422 → validation；
 * - 429/503/504 且 retryable=true 且给出等待时间 → retry_wait；
 * - 其余 5xx/网络/超时/retryable=false → retry_later；2xx code=0 → none。
 * 不依赖页面文案，不透出内部错误细节。
 */
fun recoveryClassOf(error: ApiException): RecoveryClass {
    val status = error.httpStatus
    if (status != null && status in 200..299 && error.code == BizCode.OK) return RecoveryClass.NONE
    val machine = error.machineCode?.trim()?.lowercase().orEmpty()
    if (status == 401 || error.code == BizCode.UNAUTHORIZED || machine == "unauthorized") {
        return RecoveryClass.REAUTH
    }
    if (status == 403 || error.code == BizCode.FORBIDDEN || machine == "permission") return RecoveryClass.PERMISSION
    if (status == 404 || machine.endsWith("_not_found") || machine in NOT_FOUND_MACHINE_CODES ||
        error.code in NOT_FOUND_BIZ_CODES
    ) {
        return RecoveryClass.NOT_FOUND
    }
    if (status == 409 || error.code in CONFLICT_BIZ_CODES) return RecoveryClass.CONFLICT
    if (status == 400 || status == 405 || status == 413 || status == 422 ||
        error.code in VALIDATION_BIZ_CODES
    ) {
        return RecoveryClass.VALIDATION
    }
    if ((status == 429 || status == 503 || status == 504) &&
        error.retryable == true && error.retryAfterSeconds != null
    ) {
        return RecoveryClass.RETRY_WAIT
    }
    return RecoveryClass.RETRY_LATER
}

fun classifyRecovery(error: ApiException): String = recoveryClassOf(error).wire

private val NOT_FOUND_MACHINE_CODES = setOf("article_not_found", "checklist_not_found", "job_not_found", "not_found")
private val NOT_FOUND_BIZ_CODES = setOf(BizCode.NOT_FOUND, BizCode.ARTICLE_NOT_FOUND, BizCode.CHECKLIST_NOT_FOUND, BizCode.JOB_NOT_FOUND)
private val CONFLICT_BIZ_CODES = setOf(
    BizCode.CONFLICT, BizCode.CHECKLIST_NOT_APPLICABLE, BizCode.JOB_NOT_RESUMABLE,
    BizCode.IDEMPOTENCY_KEY_CONFLICT,
)
private val VALIDATION_BIZ_CODES = setOf(
    BizCode.BAD_REQUEST, BizCode.VALIDATION_FAILED, BizCode.BATCH_TOO_LARGE,
    BizCode.METHOD_NOT_ALLOWED, BizCode.PAYLOAD_TOO_LARGE,
)

/** 业务码（与 news-insight/app/wire.py 对齐，见 docs/api/api-contract.md） */
object BizCode {
    const val OK = 0
    const val BAD_REQUEST = 40001
    const val UNAUTHORIZED = 40101
    const val FORBIDDEN = 40301
    const val NOT_FOUND = 40400
    const val METHOD_NOT_ALLOWED = 40501
    const val REQUEST_TIMEOUT = 40801
    const val PAYLOAD_TOO_LARGE = 41301
    const val ARTICLE_NOT_FOUND = 40401
    const val CHECKLIST_NOT_FOUND = 40402
    const val JOB_NOT_FOUND = 40403
    const val CONFLICT = 40901
    const val CHECKLIST_NOT_APPLICABLE = 40902
    const val JOB_NOT_RESUMABLE = 40903
    const val IDEMPOTENCY_KEY_CONFLICT = 40904
    const val VALIDATION_FAILED = 42201
    const val BATCH_TOO_LARGE = 42203
    const val ACCOUNT_LOCKED = 42301
    const val TOO_MANY_REQUESTS = 42901
    const val SERVER_ERROR = 50001
    const val BAD_GATEWAY = 50201
    const val SERVICE_UNAVAILABLE = 50301
    const val GATEWAY_TIMEOUT = 50401
    const val NETWORK_ERROR = 0
}
