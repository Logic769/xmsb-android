package com.xmsb.app.data.remote

import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException

/**
 * Release 网络层兜底：API 24+ 由 networkSecurityConfig 拒绝明文；
 * API 21-23 无 NSC 时由本拦截器在每次真实网络请求（含重定向目标）前拒绝非 HTTPS。
 */
class HttpsOnlyInterceptor : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!request.url.isHttps) throw IOException("仅允许 HTTPS 请求")
        return chain.proceed(request)
    }
}
