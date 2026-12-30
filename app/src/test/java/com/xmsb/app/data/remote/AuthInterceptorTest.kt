package com.xmsb.app.data.remote

import okhttp3.Call
import okhttp3.Connection
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 鉴权拦截器与 HTTPS 兜底拦截器的纯 JVM 测试：使用 FakeChain，不发起网络请求。 */
class AuthInterceptorTest {

    private val allowedHost = "api.example.com"

    private fun request(host: String, path: String = "/v1/articles", token: String? = null): Request {
        val builder = Request.Builder().url("https://$host$path")
        if (token != null) builder.header("Authorization", "Bearer $token")
        return builder.build()
    }

    @Test
    fun injectsBearerOnlyForAllowedHost() {
        val apiChain = FakeChain(request(allowedHost))
        var called = false
        val interceptor = AuthInterceptor(allowedHost, { AuthSession("tok", 3L) }) { _, _ -> called = true }
        interceptor.intercept(apiChain)
        assertEquals("Bearer tok", apiChain.proceeded?.header("Authorization"))
        assertEquals(false, called)

        val cdnChain = FakeChain(request("cdn.example.com", "/img.jpg"))
        interceptor.intercept(cdnChain)
        assertNull(cdnChain.proceeded?.header("Authorization"))
    }

    @Test
    fun preservesExplicitAuthorizationHeader() {
        val chain = FakeChain(request(allowedHost, token = "manual"))
        val interceptor = AuthInterceptor(allowedHost, { AuthSession("session-token", 1L) })
        interceptor.intercept(chain)
        assertEquals("Bearer manual", chain.proceeded?.header("Authorization"))
    }

    @Test
    fun callsOnUnauthorizedForAllowedHost401() {
        val chain = FakeChain(request(allowedHost), code = 401)
        var gotToken: String? = null
        var gotEpoch = -1L
        val interceptor = AuthInterceptor(allowedHost, { AuthSession("tok", 7L) }) { token, epoch ->
            gotToken = token
            gotEpoch = epoch
        }
        val response = interceptor.intercept(chain)
        assertEquals(401, response.code)
        assertEquals("tok", gotToken)
        assertEquals(7L, gotEpoch)
    }

    @Test
    fun ignores401FromExternalHostEvenWithAuthorizationHeader() {
        val chain = FakeChain(request("cdn.example.com", "/img.jpg", token = "ext-token"), code = 401)
        var called = false
        val interceptor = AuthInterceptor(allowedHost, { AuthSession("tok", 4L) }) { _, _ -> called = true }
        val response = interceptor.intercept(chain)
        assertEquals(401, response.code)
        assertEquals("Bearer ext-token", chain.proceeded?.header("Authorization"))
        assertEquals(false, called)
    }

    @Test
    fun ignores401WhenRedirectedToExternalHost() {
        val external = request("cdn.example.com", "/img.jpg", token = "tok")
        val chain = FakeChain(request(allowedHost), responseRequest = external, code = 401)
        var called = false
        val interceptor = AuthInterceptor(allowedHost, { AuthSession("tok", 5L) }) { _, _ -> called = true }
        val response = interceptor.intercept(chain)
        assertEquals(401, response.code)
        assertNotNull(response.request.header("Authorization"))
        assertEquals(false, called)
    }

    @Test
    fun ignores401FromExcludedAuthPaths() {
        val paths = listOf("/v1/auth/login", "//v1/auth/password", "/v1/auth/logout")
        for (path in paths) {
            val chain = FakeChain(request(allowedHost, path), code = 401)
            var called = false
            val interceptor = AuthInterceptor(allowedHost, { AuthSession("tok", 6L) }) { _, _ -> called = true }
            val response = interceptor.intercept(chain)
            assertEquals(401, response.code)
            assertNotNull(response.request.header("Authorization"))
            assertEquals("excluded path $path", false, called)
        }
    }

    @Test
    fun httpsOnlyRejectsCleartextAndAllowsHttps() {
        val interceptor = HttpsOnlyInterceptor()
        val httpChain = FakeChain(Request.Builder().url("http://api.example.com/v1/test").build())
        assertThrows(IOException::class.java) { interceptor.intercept(httpChain) }
        assertNull(httpChain.proceeded)

        val httpsChain = FakeChain(Request.Builder().url("https://api.example.com/v1/test").build())
        val response = interceptor.intercept(httpsChain)
        assertEquals(200, response.code)
        assertNotNull(httpsChain.proceeded)
    }

    private class FakeChain(
        private val initialRequest: Request,
        private val responseRequest: Request? = null,
        private val code: Int = 200,
    ) : Interceptor.Chain {
        var proceeded: Request? = null
            private set
        private val call: Call = OkHttpClient().newCall(initialRequest)

        override fun request(): Request = initialRequest

        override fun proceed(request: Request): Response {
            proceeded = request
            val finalRequest = responseRequest ?: request
            return Response.Builder()
                .request(finalRequest)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message(if (code == 401) "Unauthorized" else "OK")
                .body("".toResponseBody())
                .build()
        }

        override fun call(): Call = call
        override fun connection(): Connection? = null
        override fun connectTimeoutMillis(): Int = 0
        override fun withConnectTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun readTimeoutMillis(): Int = 0
        override fun withReadTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
        override fun writeTimeoutMillis(): Int = 0
        override fun withWriteTimeout(timeout: Int, unit: TimeUnit): Interceptor.Chain = this
    }
}
