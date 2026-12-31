package com.xmsb.app.data.remote

import android.util.Log
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Headers
import retrofit2.HttpException
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

private const val TAG = "XmsbNet"

/**
 * 日志出口：只记录 HTTP 状态/业务码/异常类名，不记录服务端 msg、请求 URL、查询串、token 或请求体。
 * 用 runCatching 包住 Log，避免纯 JVM 单测调用未 mock 的 Android 日志。
 */
internal var netLogger: (String) -> Unit = { message ->
    runCatching { Log.w(TAG, message) }
}

/** 默认 GET 重试策略（与 Web 端保持一致语义） */
const val DEFAULT_RETRY_BASE_MS = 500L
const val DEFAULT_RETRY_MAX_MS = 30_000L
const val MAX_RETRY_AFTER_SECONDS = 30L

/**
 * 把一次 Retrofit 调用收敛成 Result<ApiEnvelope<T>>（保留 meta，列表分页要用）：
 * - 信封 code == 0 → 成功（data 允许为 null：204/空响应不崩）
 * - code != 0 → ApiException(code, msg)
 * - HTTP 4xx/5xx 的错误响应体同样按统一信封解析（兼容旧 error 对象、保留 details/Retry-After）
 */
suspend fun <T> apiCallFull(
    json: Json,
    block: suspend () -> ApiEnvelope<T>?,
): Result<ApiEnvelope<T>> = withContext(Dispatchers.IO) {
    try {
        // Retrofit 对 204/空 body 可能返回 null：统一视为 code=0,data=null 的成功空响应
        val envelope = block() ?: ApiEnvelope()
        if (envelope.code == BizCode.OK) {
            Result.success(envelope)
        } else {
            netLogger("biz error code=${envelope.code}")
            Result.failure(
                ApiException(
                    code = envelope.code,
                    message = envelope.msg.ifBlank { "请求失败" },
                    details = envelope.details.nullIfJsonNull(),
                ),
            )
        }
    } catch (e: HttpException) {
        val ex = parseHttpError(json, e)
        netLogger("HTTP ${e.code()} -> code=${ex.code} machine=${ex.machineCode.orEmpty()}")
        Result.failure(ex)
    } catch (e: IOException) {
        netLogger("IO error: ${e.javaClass.simpleName}")
        Result.failure(ApiException(BizCode.NETWORK_ERROR, "网络连接失败，请检查网络后重试"))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        netLogger("unexpected error: ${e.javaClass.simpleName}")
        Result.failure(ApiException(BizCode.SERVER_ERROR, "数据解析失败，请稍后重试"))
    }
}

private fun JsonElement?.nullIfJsonNull(): JsonElement? =
    if (this == null || this is JsonNull) null else this

/**
 * 只关心 data 的调用方（认证等）。
 * 与 apiCallFull 一致：code==0 即成功，data 允许为 null —— 返回类型诚实为 Result<T?>，
 * 调用方必须显式处理 null（写操作/清历史可按成功处理；需要业务对象的端点用 requireData
 * 或显式判空转成明确失败，避免非空 Result<T> 泄漏 null 导致下游 NPE）。
 */
suspend fun <T> apiCall(
    json: Json,
    block: suspend () -> ApiEnvelope<T>?,
): Result<T?> {
    val result = apiCallFull(json, block)
    val envelope = result.getOrNull()
    if (envelope != null) {
        return Result.success(envelope.data)
    }
    return Result.failure(result.exceptionOrNull() ?: ApiException(BizCode.SERVER_ERROR, "请求失败"))
}

/** 幂等 GET 版 apiCall：自动重试策略同 apiCallWithRetry；code==0 即成功，data 允许为 null（Result<T?>） */
suspend fun <T> apiCallRetry(
    json: Json,
    maxRetries: Int = 2,
    block: suspend () -> ApiEnvelope<T>?,
): Result<T?> {
    val result = apiCallWithRetry(json, maxRetries = maxRetries, block = block)
    val envelope = result.getOrNull()
    if (envelope != null) {
        return Result.success(envelope.data)
    }
    return Result.failure(result.exceptionOrNull() ?: ApiException(BizCode.SERVER_ERROR, "请求失败"))
}

/**
 * 需要非空业务对象的 data 端点统一出口：code=0 但 data=null（204/空响应）转为明确失败，
 * 保留原 ApiException；调用方（Repository/ViewModel）按失败分支处理而不会收到 null T。
 */
fun <T> Result<T?>.requireData(message: String): Result<T> {
    val data = getOrNull()
    if (isSuccess && data != null) return Result.success(data)
    val error = exceptionOrNull() ?: ApiException(BizCode.SERVER_ERROR, message)
    return Result.failure(error)
}

/**
 * 幂等 GET 自动重试：最多 maxRetries 次，退避 min(maxDelay, base * 2^attempt) × (0.8–1.2)，
 * 并与服务端 Retry-After / retry_after_seconds 取较大值；超过上限直接失败把等待秒数交还调用方。
 * 429 只在服务端给出 Retry-After 时重试；401/403/404/409/422 永不自动重试。
 * 等待用协程 delay，viewModelScope 取消时立即抛出 CancellationException。
 */
suspend fun <T> apiCallWithRetry(
    json: Json,
    maxRetries: Int = 2,
    retryBaseMs: Long = DEFAULT_RETRY_BASE_MS,
    retryMaxMs: Long = DEFAULT_RETRY_MAX_MS,
    random: () -> Double = { Math.random() },
    sleeper: suspend (Long) -> Unit = { delay(it) },
    block: suspend () -> ApiEnvelope<T>?,
): Result<ApiEnvelope<T>> {
    var attempt = 0
    while (true) {
        val result = apiCallFull(json, block)
        val error = result.exceptionOrNull()
        if (error == null) return result
        val apiError = error as? ApiException ?: return result
        if (attempt >= maxRetries || !isRetryableApiError(apiError)) return result
        val delayMs = computeRetryDelayMs(
            attempt = attempt,
            retryAfterSeconds = apiError.retryAfterSeconds,
            baseMs = retryBaseMs,
            maxMs = retryMaxMs,
            random = random,
        ) ?: return result
        attempt += 1
        sleeper(delayMs)
    }
}

/** 该错误是否值得自动重试（只用于幂等 GET/HEAD） */
fun isRetryableApiError(error: ApiException): Boolean {
    if (error.retryable == false) return false
    val status = error.httpStatus
    if (status == null) {
        // 网络错误/超时（code=0）可以重试；业务码错误不重试
        return error.code == BizCode.NETWORK_ERROR
    }
    if (status == 429) {
        // 429 不盲目重试：只有服务端明确给出 Retry-After（头或 body）才按等待时间重试
        return error.retryAfterSeconds != null
    }
    return status in RETRYABLE_HTTP_STATUS
}

private val RETRYABLE_HTTP_STATUS = setOf(408, 425, 500, 502, 503, 504)

/** 计算下一次等待时间；超过上限或 Retry-After 过长返回 null（不重试） */
fun computeRetryDelayMs(
    attempt: Int,
    retryAfterSeconds: Long?,
    baseMs: Long = DEFAULT_RETRY_BASE_MS,
    maxMs: Long = DEFAULT_RETRY_MAX_MS,
    random: () -> Double = { Math.random() },
): Long? {
    val jitter = 0.8 + random().coerceIn(0.0, 1.0) * 0.4
    val backoff = min(maxMs.toDouble(), baseMs.toDouble() * 2.0.pow(attempt)) * jitter
    val retryAfterMs = if (retryAfterSeconds != null && retryAfterSeconds >= 0) {
        retryAfterSeconds * 1000.0
    } else {
        0.0
    }
    val wait = max(backoff, retryAfterMs)
    if (!wait.isFinite() || wait > maxMs) return null
    return wait.toLong()
}

private fun parseHttpError(json: Json, e: HttpException): ApiException {
    val status = e.code()
    val body = runCatching { e.response()?.errorBody()?.string() }.getOrNull()
    return parseApiError(json, status, e.response()?.headers(), body)
}

/**
 * 从 HTTP 错误响应解析统一 ApiException。纯函数（不依赖 Retrofit），契约 fixture 直接复用。
 * 兼容：
 * - 当前 wire 信封 {code:int, msg, data:null, details?, error?:{code,message,...}}
 * - 旧路由错误 {error:{code:string|int, message, details?, retryable?, retry_after_seconds?}}
 * - FastAPI {detail:"..."} / {detail:[...]}
 * - 非 JSON / 空错误体
 * 任何解析失败都保留 HTTP status 与兜底消息，不崩。
 */
fun parseApiError(
    json: Json,
    status: Int,
    headers: Headers?,
    body: String?,
    nowMs: Long = System.currentTimeMillis(),
): ApiException {
    val obj = if (body.isNullOrBlank()) {
        null
    } else {
        runCatching { json.parseToJsonElement(body) as? JsonObject }.getOrNull()
    }
    val errorObj = obj?.get("error") as? JsonObject
    val metaObj = obj?.get("meta") as? JsonObject

    val topCode = (obj?.get("code") as? JsonPrimitive)?.intOrNull
    val errorCodePrimitive = errorObj?.get("code") as? JsonPrimitive
    val errorCodeNumber = errorCodePrimitive?.intOrNull
    val machineCode = errorCodePrimitive?.contentOrNull?.takeIf { it.isNotBlank() && errorCodeNumber == null }
    val code = when {
        topCode != null && topCode != 0 -> topCode
        errorCodeNumber != null && errorCodeNumber != 0 -> errorCodeNumber
        else -> statusToCode(status)
    }

    val topMsg = (obj?.get("msg") as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val errorMsg = (errorObj?.get("message") as? JsonPrimitive)?.contentOrNull
        ?.takeIf { it.isNotBlank() }
    val detail = obj?.get("detail")
    val detailMsg = (detail as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val message = topMsg ?: errorMsg ?: detailMsg ?: defaultMessage(status)

    val topDetails = (obj?.get("details") as? JsonElement).nullIfJsonNull()
    val errorDetails = (errorObj?.get("details") as? JsonElement).nullIfJsonNull()
    val details = topDetails ?: errorDetails ?: (detail as? JsonArray)

    val headerRetry = parseRetryAfterHeader(headers?.get("Retry-After"), nowMs)
    val bodyRetry = retryAfterFromBody(obj, errorObj, metaObj, nowMs)
    val retryAfter = headerRetry ?: bodyRetry

    val errorRetryable = (errorObj?.get("retryable") as? JsonPrimitive)?.booleanOrNull
    val retryable = errorRetryable
        ?: (status in RETRYABLE_HTTP_STATUS || status == 429)
    val retryAfterAt = listOfNotNull(
        errorObj,
        (errorObj?.get("meta") as? JsonObject),
        obj,
        metaObj,
    ).firstNotNullOfOrNull { container ->
        (container["retry_after_at"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    }

    return ApiException(
        code = code,
        message = message,
        httpStatus = status,
        details = details,
        retryAfterSeconds = retryAfter,
        machineCode = machineCode,
        retryable = retryable,
        retryAfterAt = retryAfterAt,
    )
}

/** 解析 Retry-After（秒数或 HTTP-date）为秒；非法/负数返回 null */
fun parseRetryAfterHeader(value: String?, nowMs: Long = System.currentTimeMillis()): Long? {
    if (value.isNullOrBlank()) return null
    val text = value.trim()
    text.toLongOrNull()?.let { seconds -> return if (seconds >= 0) seconds else null }
    text.toDoubleOrNull()?.let { seconds ->
        return if (seconds.isFinite() && seconds >= 0) ceil(seconds).toLong() else null
    }
    val formats = listOf(
        "EEE, dd MMM yyyy HH:mm:ss zzz",
        "EEEE, dd-MMM-yy HH:mm:ss zzz",
        "EEE MMM d HH:mm:ss yyyy",
    )
    for (pattern in formats) {
        val parsed = runCatching {
            val format = SimpleDateFormat(pattern, Locale.US)
            format.timeZone = TimeZone.getTimeZone("GMT")
            format.parse(text)?.time
        }.getOrNull()
        if (parsed != null) {
            return max(0L, ceil((parsed - nowMs) / 1000.0).toLong())
        }
    }
    return null
}

private fun retryAfterFromBody(
    obj: JsonObject?,
    errorObj: JsonObject?,
    metaObj: JsonObject?,
    nowMs: Long,
): Long? {
    if (obj == null) return null
    val nestedErrorMeta = errorObj?.get("meta") as? JsonObject
    val candidates = mutableListOf<Long>()
    val containers = listOfNotNull(obj, errorObj, metaObj, nestedErrorMeta)
    for (container in containers) {
        val primitive = container["retry_after_seconds"] as? JsonPrimitive
        val seconds = primitive?.longOrNull ?: primitive?.contentOrNull?.toLongOrNull()
        if (seconds != null && seconds >= 0) candidates.add(seconds)
        val atValue = (container["retry_after_at"] as? JsonPrimitive)?.contentOrNull
        val atMs = parseIsoMillis(atValue)
        if (atMs != null) {
            candidates.add(max(0L, ceil((atMs - nowMs) / 1000.0).toLong()))
        }
    }
    return candidates.maxOrNull()
}

/** 解析 ISO8601/RFC3339 时间（含 Z 或 ±HH:MM 偏移、可选毫秒），返回 UTC 毫秒；失败返回 null */
fun parseIsoMillis(value: String?): Long? {
    if (value.isNullOrBlank()) return null
    val regex = Regex(
        "^(\\d{4})-(\\d{2})-(\\d{2})[T ](\\d{2}):(\\d{2}):(\\d{2})(?:\\.(\\d{1,3}))?(Z|[+-]\\d{2}:?\\d{2})?$",
    )
    val match = regex.matchEntire(value.trim()) ?: return null
    val groups = match.groupValues
    return runCatching {
        val calendar = java.util.GregorianCalendar(TimeZone.getTimeZone("GMT"))
        calendar.isLenient = false
        val millis = groups[7].takeIf { it.isNotEmpty() }?.padEnd(3, '0')?.toInt() ?: 0
        calendar.set(
            groups[1].toInt(),
            groups[2].toInt() - 1,
            groups[3].toInt(),
            groups[4].toInt(),
            groups[5].toInt(),
            groups[6].toInt(),
        )
        calendar.set(java.util.Calendar.MILLISECOND, millis)
        var ms = calendar.timeInMillis
        val zone = groups[8]
        if (zone.isNotEmpty() && zone != "Z") {
            val sign = if (zone.startsWith("-")) -1 else 1
            val digits = zone.substring(1).replace(":", "")
            val offsetMinutes = digits.substring(0, 2).toInt() * 60 + digits.substring(2, 4).toInt()
            ms -= sign * offsetMinutes * 60_000L
        }
        ms
    }.getOrNull()
}

private fun statusToCode(status: Int): Int = when (status) {
    400 -> BizCode.BAD_REQUEST
    401 -> BizCode.UNAUTHORIZED
    403 -> BizCode.FORBIDDEN
    404 -> BizCode.NOT_FOUND
    405 -> BizCode.METHOD_NOT_ALLOWED
    408 -> BizCode.REQUEST_TIMEOUT
    409 -> BizCode.CONFLICT
    413 -> BizCode.PAYLOAD_TOO_LARGE
    422 -> BizCode.VALIDATION_FAILED
    423 -> BizCode.ACCOUNT_LOCKED
    429 -> BizCode.TOO_MANY_REQUESTS
    500 -> BizCode.SERVER_ERROR
    502 -> BizCode.BAD_GATEWAY
    503 -> BizCode.SERVICE_UNAVAILABLE
    504 -> BizCode.GATEWAY_TIMEOUT
    in 500..599 -> BizCode.SERVER_ERROR
    else -> BizCode.BAD_REQUEST
}

private fun defaultMessage(status: Int): String = when (status) {
    400 -> "请求参数有误"
    401 -> "登录状态已失效，请重新登录"
    403 -> "没有访问权限"
    404 -> "资源不存在"
    409 -> "操作冲突，请稍后再试"
    422 -> "请求参数校验失败"
    429 -> "操作过于频繁，请稍后再试"
    in 500..599 -> "服务器开小差了，请稍后再试"
    else -> "请求失败（HTTP $status）"
}
