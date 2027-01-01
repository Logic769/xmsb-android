package com.xmsb.app.data.remote

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * OkHttp 单次调用总预算（秒）：
 * - 普通 API：connect 10 / read 30 / write 30 / call 45；callTimeout 覆盖一次 HTTP call 的 DNS+连接+读写，
 *   但 ApiCall 自身对幂等 GET 的重试是多次独立 call，最坏总耗时=重试次数×callTimeout+退避（GET 上限 3 次）。
 * - 长耗时接口（管理员生成申报清单，后端上限 60s、网页端 90s）：read 120 / call 150，避免被普通预算截断。
 * - 图片资源：与普通接口同预算（不携带鉴权）。
 */
data class HttpBudget(
    val connectSeconds: Long,
    val readSeconds: Long,
    val writeSeconds: Long,
    val callSeconds: Long,
) {
    init {
        require(connectSeconds > 0 && readSeconds > 0 && writeSeconds > 0 && callSeconds > 0) {
            "timeouts must be positive"
        }
        require(callSeconds >= readSeconds) { "callTimeout must cover readTimeout" }
    }

    fun apply(builder: OkHttpClient.Builder): OkHttpClient.Builder = builder
        .connectTimeout(connectSeconds, TimeUnit.SECONDS)
        .readTimeout(readSeconds, TimeUnit.SECONDS)
        .writeTimeout(writeSeconds, TimeUnit.SECONDS)
        .callTimeout(callSeconds, TimeUnit.SECONDS)
}

object HttpTimeouts {
    val STANDARD = HttpBudget(connectSeconds = 10, readSeconds = 30, writeSeconds = 30, callSeconds = 45)
    val LONG = HttpBudget(connectSeconds = 10, readSeconds = 120, writeSeconds = 30, callSeconds = 150)
    val IMAGE = HttpBudget(connectSeconds = 10, readSeconds = 30, writeSeconds = 30, callSeconds = 45)

    fun standardBuilder(): OkHttpClient.Builder = STANDARD.apply(OkHttpClient.Builder())
    fun imageBuilder(): OkHttpClient.Builder = IMAGE.apply(OkHttpClient.Builder())
    fun longBuilder(base: OkHttpClient.Builder): OkHttpClient.Builder = LONG.apply(base)
}
