package com.xmsb.app.ui.profile

import com.xmsb.app.TestFixtures
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.BatchDeleteItem
import com.xmsb.app.data.model.BatchDeleteRequest
import com.xmsb.app.data.model.BatchDeleteResponse
import com.xmsb.app.data.model.FavoriteItem
import com.xmsb.app.data.model.FavoriteResponse
import com.xmsb.app.data.repo.AuthRepository
import com.xmsb.app.data.repo.MeRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** WP9 契约 v2：批量删除优先端点、逐项 removed/计数、favorite_total 覆盖、503 同 key 重试、409 冲突、404 回退与缺字段安全。 */
class ProfileViewModelBatchDeleteTest {

    private val json = TestSupport.json

    private fun httpError(status: Int, body: String, headers: Headers = Headers.headersOf()): HttpException {
        val media = "application/json".toMediaType()
        val raw = okhttp3.Response.Builder()
            .code(status)
            .message("ERROR")
            .protocol(Protocol.HTTP_1_1)
            .request(Request.Builder().url("https://api.example.com/v1/me/favorites/batch-delete").build())
            .headers(headers)
            .body(body.toResponseBody(media))
            .build()
        return HttpException(Response.error<Any>(body.toResponseBody(media), raw))
    }

    private fun fixtureHttpError(name: String): HttpException {
        val fx = TestFixtures.v2Error(name)
        return httpError(fx.status, fx.body, fx.headers)
    }

    private fun favoritesPage(
        ids: List<String>,
        total: Int,
        count: Int = ids.size,
        limit: Int = 20,
        offset: Int = 0,
        hasMore: Boolean = offset + ids.size < total,
        scope: String = "exact",
    ): ApiEnvelope<List<FavoriteItem>> = ApiEnvelope(
        code = 0,
        msg = "ok",
        data = ids.map { TestSupport.favorite(it) },
        meta = buildJsonObject {
            put("total", JsonPrimitive(total))
            put("count", JsonPrimitive(count))
            put("limit", JsonPrimitive(limit))
            put("offset", JsonPrimitive(offset))
            put("has_more", JsonPrimitive(hasMore))
            put("total_scope", JsonPrimitive(scope))
        },
    )

    private fun newVm(
        api: com.xmsb.app.data.remote.ApiService,
        scope: CoroutineScope,
        keyFactory: () -> String = { "key-1" },
        sleeper: suspend (Long) -> Unit = {},
    ): ProfileViewModel {
        val prefs = Prefs(FakeSharedPreferences().prefs)
        prefs.saveSession("tok", TestSupport.user(), json)
        return ProfileViewModel(
            meRepo = MeRepository(api, json),
            authRepo = AuthRepository(api, prefs, json),
            prefs = prefs,
            handle = null,
            retrySleeper = sleeper,
            idempotencyKeyFactory = keyFactory,
            scopeProvider = { scope },
        )
    }

    private fun batchFixture(name: String): ApiEnvelope<BatchDeleteResponse> =
        json.decodeFromString(
            ApiEnvelope.serializer(BatchDeleteResponse.serializer()),
            TestFixtures.v2Text(name),
        )

    @Test
    fun batchDeleteSuccess_onlyRemovedTrueLocallyRemoved_totalOverwrittenByFavoriteTotal() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val refreshGate = CompletableDeferred<Unit>()
            val favCalls = AtomicInteger(0)
            val batchKeys = java.util.Collections.synchronizedList(mutableListOf<String>())
            val batchIds = java.util.Collections.synchronizedList(mutableListOf<List<String>>())
            val removeCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(TestSupport.user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        if (favCalls.incrementAndGet() == 1) {
                            favoritesPage(listOf("demo-art-0001", "demo-art-0002", "demo-art-0003"), total = 5)
                        } else {
                            runBlocking { refreshGate.await() }
                            favoritesPage(listOf("demo-art-0003"), total = 4, hasMore = true)
                        }
                    }
                    "batchDeleteFavorites" -> {
                        val req = args!![0] as BatchDeleteRequest
                        batchIds += req.articleIds
                        batchKeys += args[1] as String
                        batchFixture("batch-delete-success.json")
                    }
                    "removeFavorite" -> {
                        removeCalls.incrementAndGet()
                        error("batch path must not call per-item DELETE")
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope, keyFactory = { "batch-key-1" })
            awaitUntil { vm.state.value.favItems.size == 3 && !vm.state.value.favLoading }

            // 重复 ID 去重；不在当前列表的无效 ID 不发送
            vm.removeFavorites(listOf("demo-art-0001", "demo-art-0002", "not a valid id!!", "demo-art-0001"))
            awaitUntil { !vm.state.value.favBusy && vm.state.value.favLoading }
            assertEquals(1, batchIds.size)
            assertEquals(listOf("demo-art-0001", "demo-art-0002"), batchIds.single())
            assertEquals(listOf("batch-key-1"), batchKeys)

            // 刷新尚未返回：仅 removed=true 的 0001 从本地移除；0002 already_absent 不计本次删除也不本地移除
            var st = vm.state.value
            assertEquals(4, st.favTotal) // favorite_total 覆盖本地总数（原 5）
            assertEquals(listOf("demo-art-0002", "demo-art-0003"), st.favItems.map { it.articleId })
            assertTrue(st.favRemoveFailed.isEmpty())
            assertTrue(st.favRemoveInvalid.isEmpty())
            assertTrue(st.favRemoving.isEmpty())

            refreshGate.complete(Unit)
            awaitUntil { !vm.state.value.favLoading && vm.state.value.favItems.size == 1 }
            st = vm.state.value
            assertEquals(listOf("demo-art-0003"), st.favItems.map { it.articleId })
            assertEquals(4, st.favTotal)
            assertEquals(0, removeCalls.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun batchDelete503_retriesSameKeyWithRetryAfter_noDeductionUntilConfirmed() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val favCalls = AtomicInteger(0)
            val batchCalls = AtomicInteger(0)
            val keys = java.util.Collections.synchronizedList(mutableListOf<String>())
            val delays = java.util.Collections.synchronizedList(mutableListOf<Long>())
            val sleeperEntered = CompletableDeferred<Unit>()
            val sleeperGate = CompletableDeferred<Unit>()
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(TestSupport.user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        if (favCalls.incrementAndGet() == 1) {
                            favoritesPage(listOf("a1", "a2"), total = 2)
                        } else {
                            favoritesPage(emptyList(), total = 0)
                        }
                    }
                    "batchDeleteFavorites" -> {
                        keys += args!![1] as String
                        if (batchCalls.incrementAndGet() == 1) {
                            throw fixtureHttpError("batch-delete-error-503.json")
                        } else {
                            ok(
                                BatchDeleteResponse(
                                    requestedCount = 2, uniqueCount = 2, removedCount = 1,
                                    notRemovedCount = 1, failedCount = 0, favoriteTotal = 0,
                                    idempotentReplay = false,
                                    results = listOf(
                                        BatchDeleteItem("a1", "removed", true, 1, null, false),
                                        BatchDeleteItem("a2", "already_absent", false, 0, "not_favorited", false),
                                    ),
                                ),
                            )
                        }
                    }
                    "removeFavorite" -> error("503 must retry batch, not fall back per-item")
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(
                api, scope,
                keyFactory = { "idem-503" },
                sleeper = { ms ->
                    delays += ms
                    sleeperEntered.complete(Unit)
                    sleeperGate.await()
                },
            )
            awaitUntil { vm.state.value.favItems.size == 2 && !vm.state.value.favLoading }
            vm.removeFavorites(listOf("a1", "a2"))
            awaitUntil { delays.isNotEmpty() }
            // 503 后等待重试期间：不得先扣本地总数/移除条目
            var st = vm.state.value
            assertEquals(2, st.favTotal)
            assertEquals(listOf("a1", "a2"), st.favItems.map { it.articleId })
            assertTrue(st.favRemoveFailed.isEmpty())

            sleeperGate.complete(Unit)
            awaitUntil { !vm.state.value.favLoading && vm.state.value.favItems.isEmpty() && !vm.state.value.favBusy }
            st = vm.state.value
            assertEquals(0, st.favTotal)
            assertEquals(listOf(1000L), delays)
            assertEquals(listOf("idem-503", "idem-503"), keys)
            assertEquals(2, batchCalls.get())
            assertTrue(st.favRemoveFailed.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun batchDelete503Persistent_keepsItemsAndUserRetryReusesKey() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val favCalls = AtomicInteger(0)
            var allowSuccess = false
            val keys = java.util.Collections.synchronizedList(mutableListOf<String>())
            val delays = java.util.Collections.synchronizedList(mutableListOf<Long>())
            val keyFactoryCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(TestSupport.user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        if (favCalls.incrementAndGet() == 1) {
                            favoritesPage(listOf("a1", "a2"), total = 2)
                        } else {
                            favoritesPage(emptyList(), total = 0)
                        }
                    }
                    "batchDeleteFavorites" -> {
                        keys += args!![1] as String
                        if (!allowSuccess) {
                            throw fixtureHttpError("batch-delete-error-503.json")
                        }
                        ok(
                            BatchDeleteResponse(
                                requestedCount = 2, uniqueCount = 2, removedCount = 2,
                                notRemovedCount = 0, failedCount = 0, favoriteTotal = 0,
                                idempotentReplay = false,
                                results = listOf(
                                    BatchDeleteItem("a1", "removed", true, 1, null, false),
                                    BatchDeleteItem("a2", "removed", true, 1, null, false),
                                ),
                            ),
                        )
                    }
                    "removeFavorite" -> error("no fallback expected")
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(
                api, scope,
                keyFactory = { keyFactoryCalls.incrementAndGet(); "idem-user-1" },
                sleeper = { delays += it },
            )
            awaitUntil { vm.state.value.favItems.size == 2 && !vm.state.value.favLoading }
            vm.removeFavorites(listOf("a1", "a2"))
            awaitUntil { !vm.state.value.favBusy && vm.state.value.favRemoveFailed.size == 2 }
            var st = vm.state.value
            assertEquals(2, st.favTotal)
            assertEquals(listOf("a1", "a2"), st.favItems.map { it.articleId })
            assertEquals(2, keys.size)
            assertEquals(keys[0], keys[1])
            assertEquals(listOf(1000L), delays)
            assertTrue(st.favRemoveFailed["a1"]!!.contains("数据库繁忙"))
            assertEquals(1, keyFactoryCalls.get())

            allowSuccess = true
            vm.retryFailedFavorites()
            awaitUntil { !vm.state.value.favLoading && vm.state.value.favItems.isEmpty() && vm.state.value.favTotal == 0 }
            st = vm.state.value
            assertEquals(3, keys.size)
            assertTrue(keys.all { it == "idem-user-1" })
            assertTrue(st.favRemoveFailed.isEmpty())
            assertTrue(st.favRemoveInvalid.isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun batchDelete409Conflict_noAutoRetry_noDeduction_userRetryUsesNewKey() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val favCalls = AtomicInteger(0)
            var allowSuccess = false
            val keys = java.util.Collections.synchronizedList(mutableListOf<String>())
            val delays = java.util.Collections.synchronizedList(mutableListOf<Long>())
            val batchCalls = AtomicInteger(0)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(TestSupport.user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        if (favCalls.incrementAndGet() == 1) {
                            favoritesPage(listOf("a1", "a2"), total = 2)
                        } else {
                            favoritesPage(listOf("a2"), total = 1)
                        }
                    }
                    "batchDeleteFavorites" -> {
                        batchCalls.incrementAndGet()
                        keys += args!![1] as String
                        if (!allowSuccess) throw fixtureHttpError("error-409-idempotency-conflict.json")
                        ok(
                            BatchDeleteResponse(
                                requestedCount = 1, uniqueCount = 1, removedCount = 1,
                                notRemovedCount = 0, failedCount = 0, favoriteTotal = 1,
                                idempotentReplay = false,
                                results = listOf(BatchDeleteItem("a1", "removed", true, 1, null, false)),
                            ),
                        )
                    }
                    "removeFavorite" -> error("409 must not fall back per-item")
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(
                api, scope,
                keyFactory = { "k-${keys.size + 1}" },
                sleeper = { delays += it },
            )
            awaitUntil { vm.state.value.favItems.size == 2 && !vm.state.value.favLoading }
            vm.removeFavorites(listOf("a1"))
            awaitUntil { !vm.state.value.favBusy && vm.state.value.favRemoveFailed.containsKey("a1") }
            var st = vm.state.value
            assertEquals(1, batchCalls.get())
            assertTrue(delays.isEmpty()) // 409 不自动重试
            assertEquals(2, st.favTotal)
            assertEquals(listOf("a1", "a2"), st.favItems.map { it.articleId })
            assertTrue(st.favRemoveFailed["a1"]!!.contains("幂等键已用于不同的请求"))
            assertEquals(listOf("k-1"), keys)

            allowSuccess = true
            vm.retryFailedFavorites()
            awaitUntil { !vm.state.value.favLoading && vm.state.value.favItems.size == 1 && vm.state.value.favRemoveFailed.isEmpty() }
            st = vm.state.value
            assertEquals(2, batchCalls.get())
            assertEquals(listOf("k-1", "k-2"), keys) // 冲突后新动作换新 key
            assertEquals(listOf("a2"), st.favItems.map { it.articleId })
            assertEquals(1, st.favTotal)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun batchDelete404_fallsBackToPerItemDelete_onlyRemovedTrueCounts_andStaysFallback() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val favCalls = AtomicInteger(0)
            val refreshGate = CompletableDeferred<Unit>()
            val batchCalls = AtomicInteger(0)
            val removeCalls = ConcurrentHashMap<String, AtomicInteger>()
            var secondRemoveRemoved = false
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(TestSupport.user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        when (favCalls.incrementAndGet()) {
                            1 -> favoritesPage(listOf("a1", "a2", "a3"), total = 3)
                            2 -> {
                                runBlocking { refreshGate.await() }
                                favoritesPage(listOf("a2", "a3"), total = 2)
                            }
                            else -> favoritesPage(listOf("a3"), total = 1)
                        }
                    }
                    "batchDeleteFavorites" -> {
                        batchCalls.incrementAndGet()
                        throw httpError(404, """{"code":40400,"msg":"Not Found"}""")
                    }
                    "removeFavorite" -> {
                        val id = args!![0] as String
                        removeCalls.computeIfAbsent(id) { AtomicInteger(0) }.incrementAndGet()
                        val removed = when (id) {
                            "a1" -> true
                            "a2" -> secondRemoveRemoved
                            else -> false
                        }
                        ok(FavoriteResponse(id, favorite = false, removed = removed))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope, keyFactory = { "unused-batch-key" })
            awaitUntil { vm.state.value.favItems.size == 3 && !vm.state.value.favLoading }
            vm.removeFavorites(listOf("a1", "a2"))
            awaitUntil { !vm.state.value.favBusy && vm.state.value.favLoading }
            var st = vm.state.value
            assertEquals(1, batchCalls.get())
            assertEquals(1, removeCalls["a1"]!!.get())
            assertEquals(1, removeCalls["a2"]!!.get())
            assertEquals(2, st.favTotal) // 仅 a1 removed=true 扣减；a2 removed=false 不扣
            assertEquals(listOf("a2", "a3"), st.favItems.map { it.articleId })
            refreshGate.complete(Unit)
            awaitUntil { !vm.state.value.favLoading && vm.state.value.favItems.size == 2 }
            assertEquals(2, vm.state.value.favTotal)

            // 端点已判定不可用后继续走逐条回退，不再请求批量端点
            secondRemoveRemoved = true
            vm.removeFavorite("a2")
            awaitUntil { !vm.state.value.favLoading && vm.state.value.favItems.size == 1 && vm.state.value.favTotal == 1 }
            assertEquals(1, batchCalls.get())
            assertEquals(2, removeCalls["a2"]!!.get())
            assertEquals(listOf("a3"), vm.state.value.favItems.map { it.articleId })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun batchDelete405_fallsBackToPerItemDelete_onlyRemovedTrueCounts() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val favCalls = AtomicInteger(0)
            val batchCalls = AtomicInteger(0)
            val removeCalls = ConcurrentHashMap<String, AtomicInteger>()
            var secondRemoveRemoved = false
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> ok(TestSupport.user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> when (favCalls.incrementAndGet()) {
                        1 -> favoritesPage(listOf("a1", "a2"), total = 2)
                        2 -> favoritesPage(listOf("a2"), total = 1)
                        else -> favoritesPage(emptyList(), total = 0)
                    }
                    "batchDeleteFavorites" -> {
                        batchCalls.incrementAndGet()
                        throw httpError(405, """{"code":40501,"msg":"Method Not Allowed"}""")
                    }
                    "removeFavorite" -> {
                        val id = args!![0] as String
                        removeCalls.computeIfAbsent(id) { AtomicInteger(0) }.incrementAndGet()
                        val removed = when (id) {
                            "a1" -> true
                            "a2" -> secondRemoveRemoved
                            else -> false
                        }
                        ok(FavoriteResponse(id, favorite = false, removed = removed))
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 2 && !vm.state.value.favLoading }
            vm.removeFavorites(listOf("a1", "a2"))
            awaitUntil { !vm.state.value.favBusy && !vm.state.value.favLoading }
            var st = vm.state.value
            assertEquals(1, batchCalls.get())
            assertEquals(1, removeCalls["a1"]!!.get())
            assertEquals(1, removeCalls["a2"]!!.get())
            assertEquals(1, st.favTotal) // 仅 a1 removed=true 扣减；a2 removed=false 不扣
            assertEquals(listOf("a2"), st.favItems.map { it.articleId })
            assertTrue(st.favRemoveFailed.isEmpty())

            secondRemoveRemoved = true
            vm.removeFavorite("a2")
            awaitUntil { !vm.state.value.favLoading && vm.state.value.favItems.isEmpty() && vm.state.value.favTotal == 0 }
            st = vm.state.value
            assertEquals(1, batchCalls.get()) // 405 后本 VM 继续逐条回退，不再打批量端点
            assertEquals(2, removeCalls["a2"]!!.get())
            assertEquals(0, st.favTotal)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun batchDeleteInvalidFailedAndMissingResults_doNotCrashOrGuessSuccess() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val favCalls = AtomicInteger(0)
            val refreshGate = CompletableDeferred<Unit>()
            val refreshGate2 = CompletableDeferred<Unit>()
            var batchCall = 0
            val api = TestSupport.apiProxy { name, _ ->
                when (name) {
                    "me" -> ok(TestSupport.user())
                    "history" -> ok(emptyList<Any>(), 0)
                    "favorites" -> {
                        when (favCalls.incrementAndGet()) {
                            1 -> favoritesPage(listOf("a1", "a2", "a3", "a4"), total = 4)
                            2 -> {
                                runBlocking { refreshGate.await() }
                                favoritesPage(listOf("a2", "a3", "a4"), total = 3)
                            }
                            else -> {
                                runBlocking { refreshGate2.await() }
                                favoritesPage(listOf("a2", "a3", "a4"), total = 3)
                            }
                        }
                    }
                    "batchDeleteFavorites" -> {
                        when (batchCall++) {
                            0 -> ok(
                                BatchDeleteResponse(
                                    requestedCount = 4, uniqueCount = 4, removedCount = 1,
                                    notRemovedCount = 3, failedCount = 1, favoriteTotal = 3,
                                    idempotentReplay = false,
                                    results = listOf(
                                        BatchDeleteItem("a1", "removed", true, 1, null, false),
                                        BatchDeleteItem("a2", "invalid", false, 0, "invalid_article_id", false),
                                        BatchDeleteItem("a3", "failed", false, 0, "db_busy", true),
                                        BatchDeleteItem("a4", "future_state", null, null, null, null),
                                    ),
                                ),
                            )
                            else -> json.decodeFromString(
                                ApiEnvelope.serializer(BatchDeleteResponse.serializer()),
                                """{"code":0,"msg":"ok","data":{"favorite_total":2,"results":null}}""",
                            )
                        }
                    }
                    "removeFavorite" -> error("must not fall back")
                    else -> error("unexpected $name")
                }
            }
            val vm = newVm(api, scope)
            awaitUntil { vm.state.value.favItems.size == 4 && !vm.state.value.favLoading }
            vm.removeFavorites(listOf("a1", "a2", "a3", "a4"))
            awaitUntil { !vm.state.value.favBusy && vm.state.value.favLoading }
            var st = vm.state.value
            assertEquals(3, st.favTotal)
            assertEquals(listOf("a2", "a3", "a4"), st.favItems.map { it.articleId })
            assertTrue(st.favRemoveInvalid["a2"]!!.contains("无效的文章 ID"))
            assertTrue(st.favRemoveFailed["a3"]!!.contains("可重试"))
            assertTrue(st.favRemoveInvalid["a4"]!!.contains("future_state"))
            assertFalse(st.favRemoveFailed.containsKey("a4"))
            // 只有 a1 实际删除，a2/a3/a4 不猜测成功
            assertFalse(st.favItems.any { it.articleId == "a1" })
            refreshGate.complete(Unit)
            awaitUntil { !vm.state.value.favLoading }
            st = vm.state.value
            // 第二段：results 缺失不崩溃、不猜测成功，保留本地项并提示，刷新对账
            vm.removeFavorites(listOf("a2"))
            awaitUntil { !vm.state.value.favBusy && vm.state.value.favLoading }
            st = vm.state.value
            assertTrue(st.favItems.any { it.articleId == "a2" })
            assertEquals(2, st.favTotal) // favorite_total 仍是服务端真值
            assertTrue(st.favRemoveFailed["a2"]!!.contains("未返回逐项删除结果"))
            refreshGate2.complete(Unit)
            awaitUntil { !vm.state.value.favLoading }
        } finally {
            scope.cancel()
        }
    }
}
