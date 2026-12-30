package com.xmsb.app.data.remote

import android.util.Log
import com.xmsb.app.BuildConfig
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException
import java.io.IOException

private const val TAG = "XmsbNet"

/**
 * 把一次 Retrofit 调用收敛成 Result<ApiEnvelope<T>>（保留 meta，列表分页要用）：
 * - 信封 code == 0 且 data 非空 → 成功
 * - 其余 → ApiException(code, msg)
 * - HTTP 4xx/5xx 的错误响应体同样按统一信封解析（code / msg）
 */
suspend fun <T> apiCallFull(
    json: Json,
    block: suspend () -> ApiEnvelope<T>,
): Result<ApiEnvelope<T>> = withContext(Dispatchers.IO) {
    try {
        val envelope = block()
        if (envelope.code == BizCode.OK && envelope.data != null) {
            Result.success(envelope)
        } else {
            Log.w(TAG, "biz error code=${envelope.code} msg=${envelope.msg}")
            Result.failure(
                ApiException(
                    code = envelope.code,
                    message = envelope.msg.ifBlank { "请求失败" },
                ),
            )
        }
    } catch (e: HttpException) {
        val ex = parseHttpError(json, e)
        Log.w(TAG, "HTTP ${e.code()} -> code=${ex.code} msg=${ex.message}")
        Result.failure(ex)
    } catch (e: IOException) {
        // 带上当前 base URL，真机排障时一眼看出是地址问题还是网络问题
        Log.w(TAG, "IO error: ${e.javaClass.simpleName}: ${e.message} (${BuildConfig.API_BASE_URL})")
        Result.failure(ApiException(0, "网络连接失败，请检查网络后重试（${BuildConfig.API_BASE_URL}）"))
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(TAG, "unexpected error: ${e.javaClass.simpleName}: ${e.message}")
        Result.failure(ApiException(BizCode.SERVER_ERROR, "数据解析失败，请稍后重试"))
    }
}

/** 只关心 data 的调用方（认证等）：apiCallFull 仅在 data 非空时返回成功，故此处安全转为 T。 */
@Suppress("UNCHECKED_CAST")
suspend fun <T> apiCall(
    json: Json,
    block: suspend () -> ApiEnvelope<T>,
): Result<T> = apiCallFull(json, block).map { it.data as T }

private fun parseHttpError(json: Json, e: HttpException): ApiException {
    val status = e.code()
    val body = runCatching { e.response()?.errorBody()?.string() }.getOrNull()
    if (!body.isNullOrBlank()) {
        val parsed = runCatching {
            val obj = json.parseToJsonElement(body) as? JsonObject ?: return@runCatching null
            val code = obj["code"]?.jsonPrimitive?.intOrNull
            if (code != null) {
                val msg = obj["msg"]?.jsonPrimitive?.contentOrNull
                ApiException(
                    code = code,
                    message = msg?.takeIf { it.isNotBlank() } ?: defaultMessage(status),
                    httpStatus = status,
                )
            } else {
                // 非统一信封：FastAPI HTTPException 的 {"detail": "..."} 或 {"error": {"message": "..."}}
                val detail = (obj["detail"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                    ?: ((obj["error"] as? JsonObject)?.get("message")
                        as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                if (detail.isNullOrBlank()) {
                    null
                } else {
                    ApiException(statusToCode(status), detail, status)
                }
            }
        }.getOrNull()
        if (parsed != null) return parsed
    }
    return ApiException(statusToCode(status), defaultMessage(status), status)
}

private fun statusToCode(status: Int): Int = when (status) {
    400 -> BizCode.BAD_REQUEST
    401 -> BizCode.UNAUTHORIZED
    403 -> BizCode.FORBIDDEN
    404 -> BizCode.NOT_FOUND
    409 -> BizCode.CONFLICT
    422 -> BizCode.VALIDATION_FAILED
    429 -> BizCode.TOO_MANY_REQUESTS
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
