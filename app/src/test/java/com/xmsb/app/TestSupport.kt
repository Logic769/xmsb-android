package com.xmsb.app

import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.FavoriteItem
import com.xmsb.app.data.model.User
import com.xmsb.app.data.remote.ApiService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.lang.reflect.Proxy

/** WP8 新增 JVM 测试共用工具（不依赖 Android Main dispatcher / Robolectric）。 */
object TestSupport {
    val json get() = TestFixtures.json

    fun apiProxy(handler: (String, Array<out Any?>?) -> Any?): ApiService {
        val invocation = java.lang.reflect.InvocationHandler { proxy, method, args ->
            when (method.name) {
                "toString" -> "FakeApiService"
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                else -> handler(method.name, args)
            }
        }
        return Proxy.newProxyInstance(
            ApiService::class.java.classLoader,
            arrayOf(ApiService::class.java),
            invocation,
        ) as ApiService
    }

    /** 负载较高的全量并行运行时给出更宽裕的等待上限（正常路径仍每 2ms 轮询立即返回）。 */
    suspend fun awaitUntil(timeoutMs: Long = 10_000L, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) delay(2)
        }
    }

    fun newScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun user(id: Int = 1, username: String = "tester", role: String = "user"): User = User(
        id = id,
        username = username,
        displayName = username,
        department = "测试部门",
        role = role,
        status = "active",
    )

    fun favorite(id: String): FavoriteItem = FavoriteItem(
        articleId = id,
        favoritedAt = "2026-12-31 10:00:00",
        title = "公告 $id",
        source = "src",
        category = "industry_policy",
    )

    fun <T> ok(data: T, total: Int? = null): ApiEnvelope<T> = ApiEnvelope(
        code = 0,
        msg = "ok",
        data = data,
        meta = if (total != null) buildJsonObject { put("total", JsonPrimitive(total)) } else null,
    )

    fun emptyPage(): ApiEnvelope<List<FavoriteItem>> = ok(emptyList(), 0)

    fun <T> okWithMeta(data: T, total: Int, unread: Int): ApiEnvelope<T> = ApiEnvelope(
        code = 0,
        msg = "ok",
        data = data,
        meta = buildJsonObject {
            put("total", JsonPrimitive(total))
            put("unread", JsonPrimitive(unread))
        },
    )
}
