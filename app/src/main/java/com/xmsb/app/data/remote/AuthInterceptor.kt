package com.xmsb.app.data.remote

import okhttp3.Interceptor
import okhttp3.Response

/** 发起请求时的会话快照：token 与 sessionEpoch 在 AuthRepository 锁内一次性读出。 */
data class AuthSession(val token: String?, val epoch: Long)

/**
 * 仅向 API 主机请求注入 `Authorization: Bearer <token>`（token 为空不注入）；
 * 仅 API 主机返回 401 时回调本次请求实际 token 与发起时 epoch，由 AuthRepository 锁内校验后清会话；
 * 外部主机（例如图片 CDN）既不附加 token，也不会因 401 触发登出；登录/改密/登出接口仍排除。
 */
class AuthInterceptor(
    private val allowedHost: String,
    private val sessionProvider: () -> AuthSession,
    private val onUnauthorized: (String, Long) -> Unit = { _, _ -> },
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val session = sessionProvider()
        val isApiHost = allowedHost.isNotBlank() && original.url.host.equals(allowedHost, ignoreCase = true)
        // 仅在 API 主机且请求未显式携带 Authorization 时注入当前 token（登出后台请求使用旧 token）
        val request = if (original.header("Authorization") == null && isApiHost) {
            val token = session.token
            if (!token.isNullOrBlank()) {
                original.newBuilder()
                    .header("Authorization", "Bearer $token")
                    .build()
            } else {
                original
            }
        } else {
            original
        }
        val response = chain.proceed(request)
        // 使用最终响应请求的 URL：重定向到外部主机后的 401 不能清本应用会话
        val finalUrl = response.request.url
        val path = finalUrl.encodedPath
        if (response.code == 401 &&
            allowedHost.isNotBlank() &&
            finalUrl.host.equals(allowedHost, ignoreCase = true) &&
            !path.endsWith("/v1/auth/login") &&
            !path.endsWith("/v1/auth/password") &&
            !path.endsWith("/v1/auth/logout")
        ) {
            // 回调本次请求实际携带的 token；无 token 的 401 不作为会话失效
            val authHeader = response.request.header("Authorization") ?: request.header("Authorization")
            val actualToken = authHeader
                ?.takeIf { it.startsWith("Bearer ") }
                ?.removePrefix("Bearer ")
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
            if (actualToken != null) {
                // 注入请求使用发起时的 epoch；显式 Authorization 请求取回调时快照
                val epoch = if (original.header("Authorization") == null && isApiHost) {
                    session.epoch
                } else {
                    sessionProvider().epoch
                }
                onUnauthorized(actualToken, epoch)
            }
        }
        return response
    }
}
