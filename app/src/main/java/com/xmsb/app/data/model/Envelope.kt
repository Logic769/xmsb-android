package com.xmsb.app.data.model

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

/**
 * 服务端统一信封：{code, msg, data, meta}。
 * 错误时还会带 details（仅 42201 等），由 ignoreUnknownKeys 容忍。
 */
@Serializable
data class ApiEnvelope<T>(
    val code: Int = 0,
    val msg: String = "",
    val data: T? = null,
    val meta: JsonObject? = null,
)

class ApiException(
    val code: Int,
    message: String,
    val httpStatus: Int? = null,
) : Exception(message)

/** 业务码（与 news-insight/app/wire.py 对齐，见 docs/api/api-contract.md） */
object BizCode {
    const val OK = 0
    const val BAD_REQUEST = 40001
    const val UNAUTHORIZED = 40101
    const val FORBIDDEN = 40301
    const val NOT_FOUND = 40400
    const val ARTICLE_NOT_FOUND = 40401
    const val CHECKLIST_NOT_FOUND = 40402
    const val CONFLICT = 40901
    const val CHECKLIST_NOT_APPLICABLE = 40902
    const val VALIDATION_FAILED = 42201
    const val ACCOUNT_LOCKED = 42301
    const val TOO_MANY_REQUESTS = 42901
    const val SERVER_ERROR = 50001
    const val BAD_GATEWAY = 50201
    const val SERVICE_UNAVAILABLE = 50301
}
