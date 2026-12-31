package com.xmsb.app

import androidx.lifecycle.SavedStateHandle
import com.xmsb.app.data.job.JobPollingConfig
import com.xmsb.app.data.job.JobPollingPolicy
import com.xmsb.app.data.job.JobPollingRunner
import com.xmsb.app.data.job.JobPollingSession
import com.xmsb.app.data.repo.JobRepository
import com.xmsb.app.ui.job.JobsViewModel
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.ArticleDetail
import com.xmsb.app.data.model.BatchDeleteResponse
import com.xmsb.app.data.model.EmbeddingCoverage
import com.xmsb.app.data.model.HistoryItem
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.model.SearchPayload
import com.xmsb.app.data.model.pageCountForScope
import com.xmsb.app.data.model.totalScopeLabel
import com.xmsb.app.data.model.deriveJobViewState
import com.xmsb.app.data.model.parsePageMeta
import com.xmsb.app.data.model.classifyRecovery
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.data.remote.isRetryableApiError
import com.xmsb.app.data.remote.parseApiError
import com.xmsb.app.data.remote.parseIsoMillis
import com.xmsb.app.ui.article.buildArticlePayload
import com.xmsb.app.ui.article.buildChecklistPayload
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.profile.ProfileViewModel
import com.xmsb.app.ui.search.SearchViewModel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * WP9 契约 v2（2026-12-31.2）JVM 契约测试：
 * 先逐字节校验 contract-v2/manifest.sha256，再只以 expectations.json 为单一事实来源消费
 * errors / pagination / search / batch_delete / jobs / history_write_owner。
 */
class ContractV2Test {

    private val json = TestFixtures.json

    /** 权威 manifest.sha256 的 SHA-256（与 E:\news\docs\implementation-reports\wp9-contract-v2 一致）。 */
    private val authoritativeManifestSha256 =
        "5ec14584d5baacee8d6f4d58922197c2eeee1eb74628003fd927e03a3963477c"

    private val mirrorDir: File by lazy {
        val url = ContractV2Test::class.java.classLoader!!.getResource("contract-v2")
        assertNotNull("contract-v2 mirror missing from test resources", url)
        File(url!!.toURI())
    }

    private val expectations: JsonObject by lazy {
        verifyMirror()
        TestFixtures.v2Obj("expectations.json")
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun verifyMirror() {
        assertTrue("contract-v2 dir: ${mirrorDir.absolutePath}", mirrorDir.isDirectory)
        val manifestFile = File(mirrorDir, "manifest.sha256")
        assertTrue("manifest.sha256 missing", manifestFile.isFile)
        assertEquals(
            "mirror manifest.sha256 must equal authoritative hash",
            authoritativeManifestSha256,
            sha256(manifestFile.readBytes()),
        )
        val listed = mutableSetOf<String>()
        val linePattern = Regex("^([0-9a-f]{64})  (.+)$")
        manifestFile.readLines(Charsets.UTF_8).filter { it.isNotBlank() }.forEach { line ->
            val match = linePattern.matchEntire(line)
            assertNotNull("bad manifest line: $line", match)
            val hash = match!!.groupValues[1]
            val name = match.groupValues[2]
            assertTrue("duplicate manifest entry: $name", listed.add(name))
            val file = File(mirrorDir, name)
            assertTrue("manifest listed file missing: $name", file.isFile)
            assertEquals("sha256 mismatch for $name", hash, sha256(file.readBytes()))
        }
        val actual = mirrorDir.listFiles()
            ?.filter { it.isFile && it.name != "manifest.sha256" }
            ?.map { it.name }
            ?.toSet()
            ?: emptySet()
        assertEquals("mirror files must match manifest exactly (no extra/missing)", listed, actual)
        assertTrue("expected 47 covered files, got ${listed.size}", listed.size == 47)
    }

    @Test
    fun contractV2_manifest_isByteExactMirror() {
        verifyMirror()
        assertEquals("2026-12-31.2", expectations.text("contract_version"))
        assertEquals(2L, expectations["schema_version"]?.jsonPrimitive?.content?.toLong())
        assertEquals("frozen", expectations.text("status"))
    }

    // ---- helpers ----

    private fun JsonObject.text(key: String): String = this[key]!!.jsonPrimitive.content
    private fun JsonObject.textOrNull(key: String): String? = this[key].textOrNull()
    private fun JsonObject.int(key: String): Int = this[key]!!.jsonPrimitive.int
    private fun JsonObject.bool(key: String): Boolean = this[key]!!.jsonPrimitive.boolean
    private fun JsonObject.obj(key: String): JsonObject = this[key]!!.jsonObject
    private fun JsonObject.arr(key: String): JsonArray = this[key]!!.jsonArray
    private fun JsonElement?.textOrNull(): String? =
        if (this == null || this is JsonNull) null else (this as? JsonPrimitive)?.contentOrNull
    private fun JsonElement?.boolOrNull(): Boolean? =
        if (this == null || this is JsonNull) null else (this as? JsonPrimitive)?.booleanOrNull
    private fun JsonElement?.longOrNull(): Long? =
        if (this == null || this is JsonNull) null else (this as? JsonPrimitive)?.let {
            it.contentOrNull?.toLongOrNull()
        }

    private fun jsonPrimitive(value: Any?): JsonElement = when (value) {
        null -> JsonNull
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        else -> JsonPrimitive(value.toString())
    }

    private fun resolvePath(root: JsonElement, path: String): JsonElement {
        var current: JsonElement = root
        for (part in path.split('.')) {
            current = current.jsonObject[part]!!
        }
        return current
    }

    // ---- 1. 错误解析与 recovery 分类 ----

    @Test
    fun errors_contractV2_parseAndRecoveryClassMatchExpectations() {
        val now = parseIsoMillis("2026-12-31T08:00:00.000Z")!!
        val errors = expectations.arr("errors")
        assertEquals("expected 21 error fixtures", 21, errors.size)
        for (element in errors) {
            val entry = element.jsonObject
            val file = entry.text("file")
            val raw = TestFixtures.v2Obj(file)
            val bodyObj = raw.obj("body")
            val fx = TestFixtures.v2Error(file)
            assertEquals(file, entry.int("http_status"), fx.status)

            val ex = parseApiError(json, fx.status, fx.headers, fx.body, now)
            assertEquals(file, fx.status, ex.httpStatus)

            val businessElement = entry["business_code"]
            if (businessElement != null && businessElement !is JsonNull) {
                assertEquals(file, entry.int("business_code"), ex.code)
            }
            val machine = entry.textOrNull("machine_code")
            if (machine == null) {
                assertNull(file + " machineCode", ex.machineCode)
            } else {
                assertEquals(file, machine, ex.machineCode)
            }
            val display = entry.textOrNull("display_message")
            if (display != null) {
                assertEquals(file, display, ex.message)
                // 页面只映射 user-safe 文本
                assertEquals(file, display, UiCopy.userSafeMessage(ex, "请求失败"))
            }
            assertEquals(file, entry.bool("retryable"), ex.retryable)
            assertEquals(file, entry["retry_after_seconds"].longOrNull(), ex.retryAfterSeconds)
            assertEquals(file, entry.textOrNull("retry_after_at"), ex.retryAfterAt)
            assertEquals(file, entry.text("recovery_class"), classifyRecovery(ex))
            val headerRetry = entry["retry_after_header"]
            if (headerRetry != null && headerRetry !is JsonNull) {
                assertEquals(file, headerRetry.jsonPrimitive.content.toLong(), ex.retryAfterSeconds)
            }
            assertEquals(
                file + " legacy_top_level_present",
                entry.bool("legacy_top_level_present"),
                bodyObj.containsKey("code"),
            )
            assertEquals(
                file + " nested_error_present",
                entry.bool("nested_error_present"),
                bodyObj["error"] is JsonObject,
            )
            assertEquals(file, false, entry.bool("auto_retry_write"))
            if (!file.startsWith("batch-delete")) {
                assertEquals(file, entry.bool("auto_retry_get"), isRetryableApiError(ex))
            }
            val expectedDetails = entry["details"]
            if (expectedDetails != null && expectedDetails !is JsonNull) {
                assertEquals(file + " details", expectedDetails, ex.details)
            }
            if (entry.textOrNull("details_path") != null && (expectedDetails == null || expectedDetails is JsonNull)) {
                assertNotNull(file + " details via " + entry.text("details_path"), ex.details)
            }
        }
    }

    // ---- 2. 分页契约 ----

    @Test
    fun pagination_contractV2_metaAndItemsMatchExpectations() {
        val entries = expectations.arr("pagination")
        assertEquals(3, entries.size)
        for (element in entries) {
            val entry = element.jsonObject
            val file = entry.text("file")
            val root = TestFixtures.v2Obj(file)
            val metaObj = resolvePath(root, entry.text("meta_path")).jsonObject
            val meta = parsePageMeta(metaObj)
            assertEquals(file, entry.text("total_scope"), meta.totalScope)
            assertEquals(file, entry.text("total_scope"), meta.normalizedScope())
            assertEquals(file, entry.int("total"), meta.total)
            assertEquals(file, entry.int("count"), meta.count)
            assertEquals(file, entry.int("limit"), meta.limit)
            assertEquals(file, entry.int("offset"), meta.offset)
            assertEquals(file, entry.bool("has_more"), meta.hasMore)
            assertEquals(file, entry.bool("has_more"), meta.effectiveHasMore())
            assertEquals(file, entry.textOrNull("as_of"), meta.asOf)
            assertFalse(file + " total_scope exact", meta.isLowerBound())
            val data = resolvePath(root, entry.text("data_path")).jsonArray
            assertEquals(file + " count == data.size", entry.int("count"), data.size)
            val ids = data.map { it.jsonObject["article_id"]!!.jsonPrimitive.content }
            assertEquals(file, entry.arr("expected_ids").map { it.jsonPrimitive.content }, ids)
            val assertions = entry.obj("assertions")
            val formulaHolds = (entry.int("offset") + entry.int("count") < entry.int("total"))
            assertEquals(file + " has_more_formula", formulaHolds, entry.bool("has_more"))
            if (file == "articles-list.json") {
                assertEquals(true, assertions.bool("total_is_exact"))
            }
            if (file == "favorites-list.json" || file == "history-list.json") {
                assertEquals(true, assertions.bool("total_scope_requires_join_fix"))
                if (file == "favorites-list.json") {
                    assertTrue("favorites total > count => has_more", meta.total > data.size && meta.effectiveHasMore() == true)
                }
            }
        }
        // 仅显式 exact 显示“共 N 条”；lower_bound/candidate/未知/缺失 scope 均不得宣称精确总数
        assertEquals("共 3 条", totalScopeLabel(3, "exact"))
        assertEquals("至少 3 条", totalScopeLabel(3, "lower_bound"))
        assertEquals("至少 3 条", totalScopeLabel(3, "candidate"))
        assertEquals("至少 3 条", totalScopeLabel(3, "unknown_scope"))
        assertEquals("至少 3 条", totalScopeLabel(3, null))
        val missingScopeMeta = parsePageMeta(JsonObject(emptyMap()))
        assertTrue("missing total_scope must be conservative", missingScopeMeta.isLowerBound())
        assertEquals("至少 0 条", totalScopeLabel(missingScopeMeta.total, missingScopeMeta.totalScope))
        assertTrue(
            parsePageMeta(buildJsonObject {
                put("total", JsonPrimitive(3))
                put("total_scope", JsonPrimitive("candidate"))
            }).isLowerBound(),
        )
        // 分页数：explicit exact 按 total；lower_bound/缺失 + has_more 至少多一页
        assertEquals(2, pageCountForScope(4, 2, "exact", true, 2))
        assertEquals(3, pageCountForScope(4, 2, "lower_bound", true, 2))
        assertEquals(3, pageCountForScope(4, 2, null, true, 2))
        assertEquals(2, pageCountForScope(4, 2, "lower_bound", false, 1))
        assertEquals(2, pageCountForScope(4, 2, "lower_bound", false, 2))
    }

    private fun pageEnvelope(
        items: List<Any>,
        total: Int,
        count: Int,
        limit: Int,
        offset: Int,
        hasMore: Boolean,
        scope: String?,
    ): ApiEnvelope<List<Any>> = ApiEnvelope(
        code = 0,
        msg = "ok",
        data = items,
        meta = buildJsonObject {
            put("total", JsonPrimitive(total))
            put("count", JsonPrimitive(count))
            put("limit", JsonPrimitive(limit))
            put("offset", JsonPrimitive(offset))
            put("has_more", JsonPrimitive(hasMore))
            if (scope != null) put("total_scope", JsonPrimitive(scope))
        },
    )

    @Test
    fun errorEdges_headerWinsOverBody_canaryFiltered_businessCodeAnd405Classified() {
        val now = parseIsoMillis("2026-12-31T08:00:00.000Z")!!
        // 响应头 Retry-After=3 与 body retry_after_seconds=10 / retry_after_at=+10s 冲突：头优先
        val body = """{"code":50301,"msg":"服务繁忙，请稍后重试","data":null,"error":{"code":"llm_paused","status":503,"message":"服务繁忙，请稍后重试","retryable":true,"retry_after_seconds":10,"retry_after_at":"2026-12-31T08:00:10.000Z"}}"""
        val ex = parseApiError(json, 503, okhttp3.Headers.headersOf("Retry-After", "3"), body, now)
        assertEquals(3L, ex.retryAfterSeconds)
        assertEquals("retry_wait", classifyRecovery(ex))

        // 错误过滤 canary：内部/provider/SQL/URL 不透出
        val canary = ApiException(
            code = 50001,
            message = "Traceback: SQLSTATE provider http://internal.secret/x",
            httpStatus = 500,
            retryable = true,
        )
        val safe = UiCopy.userSafeMessage(canary, "服务暂时不可用")
        assertTrue(safe.isNotBlank())
        for (token in listOf("Traceback", "SQLSTATE", "provider", "http://", "internal.secret")) {
            assertFalse("leaked $token in $safe", safe.contains(token))
        }
        val safeText = UiCopy.errorText(canary, "失败")
        for (token in listOf("Traceback", "SQLSTATE", "provider", "internal.secret")) {
            assertFalse("leaked $token in $safeText", safeText.contains(token))
        }
        val safe422 = UiCopy.userSafeMessage(
            ApiException(code = 42201, message = "SQL syntax error near secret_column", httpStatus = 422),
            "参数有误",
        )
        assertFalse(safe422.contains("SQL"))
        assertFalse(safe422.contains("secret_column"))

        // HTTP 200 旧 envelope 仅带业务码时也按业务码分类
        assertEquals(
            "conflict",
            classifyRecovery(parseApiError(json, 200, null, """{"code":40904,"msg":"幂等键已用于不同的请求","data":null}""")),
        )
        assertEquals(
            "validation",
            classifyRecovery(parseApiError(json, 200, null, """{"code":42203,"msg":"批量操作最多 100 条","data":null}""")),
        )
        assertEquals(
            "not_found",
            classifyRecovery(parseApiError(json, 200, null, """{"code":40402,"msg":"该文章没有申报准备清单","data":null}""")),
        )
        // 405/413 与 Web 对齐归 validation；404 归 not_found
        assertEquals("validation", classifyRecovery(parseApiError(json, 405, null, null)))
        assertEquals("validation", classifyRecovery(parseApiError(json, 413, null, null)))
        assertEquals("not_found", classifyRecovery(parseApiError(json, 404, null, null)))
        assertEquals("validation", classifyRecovery(ApiException(40501, "方法不允许", httpStatus = 405)))
    }

    @Test
    fun profilePagination_historyHeaderAndMissingScopePages_areConservative() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val prefs = Prefs(FakeSharedPreferences().prefs)
            prefs.saveSession("tok", TestSupport.user(), json)
            val api = TestSupport.apiProxy { name, args ->
                when (name) {
                    "me" -> TestSupport.ok(TestSupport.user())
                    "favorites" -> {
                        val offset = args!![1] as Int
                        if (offset == 0) {
                            pageEnvelope(
                                listOf(TestSupport.favorite("f1"), TestSupport.favorite("f2")),
                                total = 2, count = 2, limit = 20, offset = 0, hasMore = true, scope = null,
                            )
                        } else {
                            pageEnvelope(
                                listOf(TestSupport.favorite("f3")),
                                total = 3, count = 1, limit = 20, offset = offset, hasMore = false, scope = null,
                            )
                        }
                    }
                    "history" -> {
                        val offset = args!![1] as Int
                        if (offset == 0) {
                            pageEnvelope(
                                listOf(
                                    HistoryItem(articleId = "h1", viewedAt = "2026-12-31 10:00:00", title = "h1"),
                                    HistoryItem(articleId = "h2", viewedAt = "2026-12-31 09:00:00", title = "h2"),
                                ),
                                total = 3, count = 2, limit = 20, offset = 0, hasMore = true, scope = "lower_bound",
                            )
                        } else {
                            pageEnvelope(
                                listOf(HistoryItem(articleId = "h3", viewedAt = "2026-12-31 08:00:00", title = "h3")),
                                total = 3, count = 1, limit = 20, offset = offset, hasMore = false, scope = "lower_bound",
                            )
                        }
                    }
                    else -> error("unexpected $name")
                }
            }
            val vm = ProfileViewModel(
                meRepo = com.xmsb.app.data.repo.MeRepository(api, json),
                authRepo = com.xmsb.app.data.repo.AuthRepository(api, prefs, json),
                prefs = prefs,
                scopeProvider = { scope },
            )
            TestSupport.awaitUntil {
                vm.state.value.favItems.size == 2 && !vm.state.value.favLoading &&
                    vm.state.value.histItems.size == 2 && !vm.state.value.histLoading
            }
            var st = vm.state.value
            // favorites 缺失 total_scope：不得显示“共 2 条”；has_more 允许翻到下一页
            assertNull(st.favTotalScope)
            assertEquals(true, st.favHasMore)
            assertEquals("至少 2 条", vm.totalLabelText(st.favTotal, st.favTotalScope))
            assertEquals(2, vm.pageCountFor(st.favTotal, st.favPageSize, st.favTotalScope, st.favHasMore, st.favPage))
            assertFalse(vm.totalLabelText(st.favTotal, st.favTotalScope).contains("共"))

            // history 显式 lower_bound：头部与分页器同一口径
            assertEquals("lower_bound", st.histTotalScope)
            assertEquals(true, st.histHasMore)
            val header = vm.historyHeaderText(st.histTotal, st.histTotalScope)
            assertEquals("最近浏览：至少 3 条（按时间倒序）", header)
            assertFalse(header.contains("共 3 条"))
            assertEquals("最近浏览：共 2 条（按时间倒序）", vm.historyHeaderText(2, "exact"))
            assertEquals("最近浏览：至少 2 条（按时间倒序）", vm.historyHeaderText(2, null))

            // lower_bound + has_more 可翻到 total 推导之外? 这里 total=3,size=20 -> 至少允许第 2 页
            vm.changeHistPage(2)
            TestSupport.awaitUntil {
                vm.state.value.histPage == 2 && vm.state.value.histItems.size == 1 && !vm.state.value.histLoading
            }
            st = vm.state.value
            assertEquals("最近浏览：至少 3 条（按时间倒序）", vm.historyHeaderText(st.histTotal, st.histTotalScope))
            assertFalse(st.histHasMore == true)

            vm.changeFavPage(2)
            TestSupport.awaitUntil {
                vm.state.value.favPage == 2 && vm.state.value.favItems.size == 1 && !vm.state.value.favLoading
            }
            st = vm.state.value
            assertEquals("至少 3 条", vm.totalLabelText(st.favTotal, st.favTotalScope))
            assertFalse(vm.totalLabelText(st.favTotal, st.favTotalScope).contains("共"))
        } finally {
            scope.cancel()
        }
    }

    // ---- 3. 搜索契约（WP1 additive 字段 + UI 展示断言） ----

    @Test
    fun search_contractV2_parseAndUiNoticesMatchExpectations() = runBlocking {
        val entries = expectations.arr("search")
        assertTrue(entries.size >= 6)
        for (element in entries) {
            val entry = element.jsonObject
            val file = entry.text("file")
            val root = TestFixtures.v2Obj(file)
            val data = root.obj("data")
            val payload = json.decodeFromString(SearchPayload.serializer(), data.toString())

            assertEquals(file, entry.text("mode"), payload.mode)
            assertEquals(file, entry.text("semantic_status"), payload.semanticStatus)
            assertEquals(file, entry.textOrNull("fallback_reason").orEmpty(), payload.fallbackReason.orEmpty())
            assertEquals(file, entry.textOrNull("fallback_message").orEmpty(), payload.fallbackMessage.orEmpty())
            assertEquals(file, entry.bool("truncated"), payload.truncated)
            assertEquals(file, entry.bool("semantic_candidates_truncated"), payload.semanticCandidatesTruncated)
            assertEquals(file, entry.text("total_scope"), payload.totalScope)
            assertEquals(file, entry.bool("has_more"), payload.hasMore)
            assertEquals(file, entry.int("total"), payload.total)
            assertEquals(file, entry.int("count"), payload.count)

            val expectedCoverage = entry.obj("embedding_coverage")
            val coverage: EmbeddingCoverage? = payload.embeddingCoverage
            assertNotNull(file + " embedding_coverage", coverage)
            assertEquals(file, expectedCoverage.text("model"), coverage!!.model)
            assertEquals(file, expectedCoverage.int("missing"), coverage.missing)
            assertEquals(file, expectedCoverage.int("retryable"), coverage.retryable)
            assertEquals(file, expectedCoverage.text("index_state"), coverage.indexState)
            assertEquals(file, expectedCoverage.bool("runtime_available"), coverage.runtimeAvailable)

            val expectedSemantic = entry["semantic"]?.takeIf { it is JsonObject }?.jsonObject
            if (expectedSemantic != null) {
                val semantic = payload.semantic
                assertNotNull(file + " payload.semantic", semantic)
                expectedSemantic.forEach { (key, value) ->
                    when (key) {
                        "reranked" -> assertEquals(file + " semantic.$key", value.boolOrNull(), semantic!!.reranked)
                        "candidates_truncated" -> assertEquals(file + " semantic.$key", value.boolOrNull(), semantic!!.candidatesTruncated)
                        "keyword_truncated" -> assertEquals(file + " semantic.$key", value.boolOrNull(), semantic!!.keywordTruncated)
                        "keyword_complement_candidates" -> assertEquals(file + " semantic.$key", value.longOrNull()?.toInt(), semantic!!.keywordComplementCandidates)
                        "keyword_complement_truncated" -> assertEquals(file + " semantic.$key", value.boolOrNull(), semantic!!.keywordComplementTruncated)
                        "fallback_code" -> assertEquals(file + " semantic.$key", value.textOrNull(), semantic!!.fallbackCode)
                        "fallback_message" -> assertEquals(file + " semantic.$key", value.textOrNull(), semantic!!.fallbackMessage)
                        "embedding_model" -> assertEquals(file + " semantic.$key", value.textOrNull(), semantic!!.embeddingModel)
                        "keyword_candidates" -> assertEquals(file + " semantic.$key", value.longOrNull()?.toInt(), semantic!!.keywordCandidates)
                    }
                }
            }
            val retrievalExpected = entry["retrieval_present"]?.takeIf { it is JsonArray }?.jsonArray
                ?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
            if (retrievalExpected.isNotEmpty()) {
                val actualRetrieval = payload.groups.flatMap { it.items }.mapNotNull { it.retrieval }.toSet()
                assertTrue(file + " retrieval=$actualRetrieval expected=$retrievalExpected", actualRetrieval.containsAll(retrievalExpected))
            }

            // 用真实 SearchViewModel 验证派生 UI 文案
            val scope = TestSupport.newScope()
            try {
                val prefs = Prefs(FakeSharedPreferences().prefs)
                val api = TestSupport.apiProxy { name, _ ->
                    when (name) {
                        "tags", "sources", "industries" -> TestSupport.ok(emptyList<Any>())
                        "search" -> TestSupport.ok(payload)
                        else -> error("unexpected $name")
                    }
                }
                val repo = ArticleRepository(api, api, json)
                val vm = SearchViewModel(repo, prefs, json, SavedStateHandle(), { scope }, { 0L })
                vm.submit(payload.query.ifBlank { "项目" })
                TestSupport.awaitUntil { !vm.state.value.loading && vm.state.value.payload != null }
                val s = vm.state.value
                val expectedTruncated = entry.bool("truncated") ||
                    entry.bool("semantic_candidates_truncated") ||
                    expectedSemantic?.get("candidates_truncated")?.boolOrNull() == true ||
                    expectedSemantic?.get("keyword_truncated")?.boolOrNull() == true
                val expectedLower = expectedTruncated || entry.text("total_scope") == "lower_bound"
                assertEquals(file, expectedLower, vm.totalIsLowerBound(s))
                assertEquals(file, expectedTruncated, vm.isTruncated(s))
                assertEquals(file, entry.int("total"), vm.totalCount(s))
                assertEquals(file, entry.int("count"), vm.serverReturnedCount(s))
                if (expectedLower) {
                    assertTrue(file + " headline=" + vm.headline(s), vm.headline(s).startsWith("至少找到 ${entry.int("total")} 条结果"))
                    assertTrue(file + " status=" + vm.statusText(s), vm.statusText(s).contains("至少找到"))
                } else if (entry.int("total") > 0) {
                    assertEquals(file, "共找到 ${entry.int("total")} 条结果", vm.headline(s))
                    assertFalse(file, vm.headline(s).contains("至少找到"))
                }
                if (entry.text("semantic_status") == "fallback") {
                    val notice = vm.fallbackNotice(s)
                    assertEquals(file, entry.text("fallback_message"), notice)
                    assertTrue(file + " status", vm.statusText(s).contains(entry.text("fallback_message")))
                    assertTrue(file + " modeLabel=" + vm.modeLabel(s), vm.modeLabel(s).contains("已回退"))
                    assertFalse(file + " fallback is not failure", vm.headline(s).contains("失败"))
                }
                if (expectedCoverage.text("index_state") == "updating") {
                    assertTrue(file + " embeddingNotice", vm.embeddingNotice(s).contains("语义索引更新中"))
                    assertTrue(file + " status", vm.statusText(s).contains("语义索引更新中"))
                }
                if ("keyword_complement" in retrievalExpected) {
                    assertTrue(file + " retrievalNotice=" + vm.retrievalNotice(s), vm.retrievalNotice(s).contains("关键词补集"))
                    assertTrue(file + " status", vm.statusText(s).contains("关键词补集"))
                }
                if (entry.bool("semantic_candidates_truncated")) {
                    assertTrue(file + " scope=" + vm.resultScopeText(s), vm.resultScopeText(s).contains("语义候选已截断"))
                }
                if (entry.text("mode") == "hybrid" && expectedSemantic?.get("keyword_truncated")?.boolOrNull() == true) {
                    assertTrue(file + " scope=" + vm.resultScopeText(s), vm.resultScopeText(s).contains("关键词候选已截断"))
                    assertFalse(file + " keyword truncation is not semantic candidate truncation", vm.resultScopeText(s).contains("语义候选已截断"))
                }
            } finally {
                scope.cancel()
            }
        }
    }

    // ---- 4. 批量收藏删除契约 ----

    @Test
    fun batchDelete_contractV2_fixturesAndInvariantsMatchExpectations() {
        val batch = expectations.obj("batch_delete")
        assertEquals("POST /v1/me/favorites/batch-delete", batch.text("endpoint"))
        assertEquals(100, batch.int("max_batch"))
        assertEquals(batch.int("max_batch"), ProfileViewModel.MAX_BATCH_SIZE)
        val fixtures = batch.arr("fixtures")
        assertTrue(fixtures.size >= 2)
        for (element in fixtures) {
            val entry = element.jsonObject
            val file = entry.text("file")
            val root = TestFixtures.v2Obj(file)
            assertEquals(0, root.int("code"))
            assertEquals("ok", root.text("msg"))
            val envelope = json.decodeFromString(ApiEnvelope.serializer(BatchDeleteResponse.serializer()), root.toString())
            val data = envelope.data!!
            val expected = entry.obj("expected")
            val meta = root.obj("meta")
            assertEquals(file, expected.int("requested_count"), data.requestedCount)
            assertEquals(file, expected.int("unique_count"), data.uniqueCount)
            assertEquals(file, expected.int("removed_count"), data.removedCount)
            assertEquals(file, expected.int("not_removed_count"), data.notRemovedCount)
            assertEquals(file, expected.int("failed_count"), data.failedCount)
            assertEquals(file, expected.int("favorite_total"), data.favoriteTotal)
            assertEquals(file, expected.int("meta_favorite_total"), meta.int("favorite_total"))
            assertEquals(file, expected.int("meta_count"), meta.int("count"))
            assertEquals(file, entry.bool("idempotent_replay"), data.idempotentReplay)
            val results = data.results
            assertNotNull(file + " results", results)
            results!!
            assertEquals(file + " results.length == unique_count", data.uniqueCount, results.size)
            assertEquals(
                file,
                expected.arr("result_statuses").map { it.jsonPrimitive.content },
                results.map { it.status },
            )
            assertEquals(
                file,
                expected.arr("removed_article_ids").map { it.jsonPrimitive.content },
                results.filter { it.removed == true }.map { it.articleId },
            )
            assertEquals(
                file,
                expected.arr("not_removed_article_ids").map { it.jsonPrimitive.content },
                results.filter { it.removed != true }.map { it.articleId },
            )
            assertEquals(file, data.uniqueCount, (data.removedCount ?: 0) + (data.notRemovedCount ?: 0))
            assertEquals(file, data.removedCount, results.sumOf { it.removedCount ?: 0 })
            assertEquals(file, data.failedCount, results.count { it.status == "failed" })
            val reqIds = entry.obj("request_example").arr("article_ids").map { it.jsonPrimitive.content }
            val uniqueIds = reqIds.distinct()
            assertEquals(file, reqIds.size, data.requestedCount)
            assertEquals(file, uniqueIds.size, data.uniqueCount)
            assertEquals(file, uniqueIds, results.map { it.articleId })
            if (entry.bool("idempotent_replay")) {
                assertEquals(file + " Idempotent-Replayed header", "true", entry.obj("headers").text("Idempotent-Replayed"))
            }
        }
        val errorFixture = batch.text("error_fixture")
        val fx = TestFixtures.v2Error(errorFixture)
        val now = parseIsoMillis("2026-12-31T08:00:00.000Z")!!
        val ex = parseApiError(json, fx.status, fx.headers, fx.body, now)
        assertEquals(503, ex.httpStatus)
        assertEquals("db_busy", ex.machineCode)
        assertEquals(true, ex.retryable)
        assertEquals(1L, ex.retryAfterSeconds)
        assertEquals("retry_wait", classifyRecovery(ex))
        assertEquals("数据库繁忙，请稍后重试", ex.message)
    }

    // ---- 5. Job 契约 ----

    @Test
    fun jobs_contractV2_viewStateRecoveryAndUiMatchExpectations() {
        val entries = expectations.arr("jobs")
        val parsedById = mutableMapOf<String, JobInfo>()
        for (element in entries) {
            val entry = element.jsonObject
            val file = entry.text("file")
            val root = TestFixtures.v2Obj(file)
            assertEquals(0, root.int("code"))
            val data = root.obj("data")
            val job = json.decodeFromString(JobInfo.serializer(), data.toString())
            parsedById[file] = job
            assertEquals(file, entry.text("source_status"), job.status)
            assertEquals(file, entry.text("expected_view_state"), deriveJobViewState(job))
            assertEquals(file, entry.text("expected_view_state"), JobPollingPolicy.viewState(job))
            assertEquals(file, entry.bool("expected_partial"), job.partial)
            assertEquals(file, entry.bool("expected_degraded"), job.degraded)
            assertEquals(file, entry.textOrNull("expected_error_category"), job.errorCategory)
            assertEquals(file, entry["expected_retry_after_seconds"].longOrNull(), job.retryAfterSeconds)
            val expectedIdem = entry["expected_idempotent_replay"]
            if (expectedIdem != null && expectedIdem !is JsonNull) {
                assertEquals(file, entry.bool("expected_idempotent_replay"), job.idempotentReplay)
            }

            val recovery = job.recovery
            assertNotNull(file + " recovery", recovery)
            for ((key, expectedValue) in entry.obj("expected_recovery")) {
                val actual = when (key) {
                    "state" -> recovery!!.state
                    "paused" -> recovery!!.paused
                    "reason_code" -> recovery!!.reasonCode
                    "next_action" -> recovery!!.nextAction
                    "resume_available" -> recovery!!.resumeAvailable
                    "auto_resume" -> recovery!!.autoResume
                    "auto_resume_enabled" -> recovery!!.autoResumeEnabled
                    "auto_resume_attempts" -> recovery!!.autoResumeAttempts
                    "auto_resume_max_attempts" -> recovery!!.autoResumeMaxAttempts
                    "auto_resume_exhausted" -> recovery!!.autoResumeExhausted
                    else -> error("unknown expected_recovery key: $key")
                }
                assertEquals(file + " recovery.$key", expectedValue, jsonPrimitive(actual))
            }

            val assertions = entry.obj("assertions")
            if (assertions["terminal"]?.boolOrNull() == true) {
                assertTrue(file + " terminal", JobPollingPolicy.isTerminal(job))
            }
            if (assertions["not_terminal"]?.boolOrNull() == true) {
                assertFalse(file + " not_terminal", JobPollingPolicy.isTerminal(job))
            }
            if (assertions["polling_allowed"]?.boolOrNull() == true) {
                assertFalse(file, JobPollingPolicy.isTerminal(job))
            }
            if (assertions["polling_should_stop"]?.boolOrNull() == true) {
                assertTrue(file, JobPollingPolicy.isTerminal(job))
            }
            if (assertions["progress_present"]?.boolOrNull() == true) assertNotNull(job.progress)
            if (assertions["attempts_present"]?.boolOrNull() == true) assertNotNull(job.attempts)
            val label = JobPollingPolicy.statusLabel(job)
            when (entry.text("expected_view_state")) {
                "partial" -> {
                    assertTrue(file + " label=$label", label.contains("部分完成"))
                    assertFalse(file, label == "已完成")
                }
                "degraded" -> {
                    assertTrue(file + " label=$label", label.contains("已降级完成"))
                    assertTrue(file + " label=$label", label.contains("功能受限"))
                }
                "paused" -> {
                    assertTrue(file + " label=$label", label.contains("已暂停"))
                    assertTrue(file + " label=$label", label.contains("预算限制") || label.contains("模型服务熔断"))
                    val notice = JobPollingPolicy.recoveryNotice(job)
                    assertTrue(file + " notice=$notice", notice.isNotBlank())
                }
                "failed" -> {
                    assertTrue(file + " error=" + job.error, job.error!!.contains("分析失败"))
                    for (bad in listOf("Traceback", "SQLSTATE", "provider")) {
                        assertFalse(file + " must not leak $bad", job.error.contains(bad))
                    }
                }
                "cancelled" -> assertTrue(file + " label=$label", label.contains("已取消"))
            }
            if (assertions["ui_must_show_pause_reason_and_next_action"]?.boolOrNull() == true) {
                assertTrue(file + " label=$label", label.contains("预算限制"))
                val notice = JobPollingPolicy.recoveryNotice(job)
                assertTrue(file + " notice=$notice", notice.contains("自动恢复"))
            }
            if (assertions["ui_must_not_show_fake_auto_countdown"]?.boolOrNull() == true) {
                assertFalse(file + " label=$label", label.contains("预计"))
                assertFalse(file + " label=$label", label.contains("后可继续"))
                assertFalse(file + " label=$label", label.contains("后可恢复"))
            }
            if (assertions["ui_must_offer_manual_resume"]?.boolOrNull() == true) {
                val notice = JobPollingPolicy.recoveryNotice(job)
                assertTrue(file + " notice=$notice", notice.contains("手动恢复"))
                assertTrue(file, JobPollingPolicy.isPaused(job))
            }
            assertNotNull(file + " recoveryNotice", JobPollingPolicy.recoveryNotice(job))
        }
        val accepted = parsedById["jobs-submit-accepted.json"]!!
        val replay = parsedById["jobs-submit-replay.json"]!!
        assertEquals("job-demo-0002", accepted.id)
        assertEquals(accepted.id, replay.id)
        assertEquals(false, accepted.idempotentReplay)
        assertEquals(true, replay.idempotentReplay)
        val acceptedEntry = expectations.arr("jobs").first { it.jsonObject.text("file") == "jobs-submit-accepted.json" }.jsonObject
        assertEquals(202, acceptedEntry.int("http_status"))
        // 旧服务缺失 recovery/idempotent_replay 不崩溃；字段兜底派生 paused
        val legacy = JobInfo(id = "legacy", status = "queued", errorCategory = "budget", retryAfterSeconds = 57)
        assertEquals("paused", deriveJobViewState(legacy))
        assertNull(legacy.recovery)
        assertNull(legacy.idempotentReplay)
        assertEquals("unknown", deriveJobViewState(null))
        assertEquals("unknown", deriveJobViewState(JobInfo(id = "x", status = "future_state")))
        // changeFingerprint 必须覆盖 recovery 变化，避免仅 recovery 更新时轮询退避不重置
        val pausedBase = parsedById["jobs-paused-budget.json"]!!
        val pausedChanged = pausedBase.copy(
            recovery = pausedBase.recovery!!.copy(nextAction = "manual_resume", autoResume = false, autoResumeAttempts = 1),
        )
        assertTrue(
            "recovery-only change must alter fingerprint",
            JobPollingPolicy.changeFingerprint(pausedBase) != JobPollingPolicy.changeFingerprint(pausedChanged),
        )
        assertEquals(
            JobPollingPolicy.changeFingerprint(pausedBase),
            JobPollingPolicy.changeFingerprint(pausedBase.copy()),
        )
        // 客户端停止轮询不生成 cancelled（纯策略）
        val session = com.xmsb.app.data.job.JobPollingSession()
        session.start(legacy)
        session.stopPolling()
        assertEquals("queued", session.job?.status)
        assertEquals("paused", deriveJobViewState(session.job))
    }

    @Test
    fun jobsViewModel_contractV2_pausedGuidance_noFakeCountdown_stopDoesNotCancel() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val budget = json.decodeFromString(
                JobInfo.serializer(), TestFixtures.v2Obj("jobs-paused-budget.json").obj("data").toString(),
            )
            val circuit = json.decodeFromString(
                JobInfo.serializer(), TestFixtures.v2Obj("jobs-paused-circuit.json").obj("data").toString(),
            )
            var current = budget
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("getJob", name)
                TestSupport.ok(current)
            }
            val session = JobPollingSession(
                JobPollingConfig(
                    initialIntervalMs = 5L,
                    maxIntervalMs = 10L,
                    maxServerWaitMs = 20L,
                    networkBackoffMs = List(6) { 2L },
                ),
            )
            val repo = JobRepository(api, json)
            val runner = JobPollingRunner(session, { id -> repo.get(id) })
            val vm = JobsViewModel(repo, session, runner, { scope })
            vm.selectJob("job-demo-0001")
            TestSupport.awaitUntil { vm.state.value.job != null && !vm.state.value.inFlight }
            var st = vm.state.value
            assertEquals("paused", st.viewState)
            assertTrue("status=" + st.statusLabel, st.statusLabel.contains("已暂停"))
            assertTrue("status=" + st.statusLabel, st.statusLabel.contains("预算限制"))
            assertTrue("retry=" + st.retryText, st.retryText.contains("自动恢复"))
            assertTrue("warning=" + st.pausedWarning, st.pausedWarning.contains("预算"))
            assertTrue("warning=" + st.pausedWarning, st.pausedWarning.contains("自动恢复"))
            assertFalse("paused is not failure", st.statusLabel.contains("失败"))

            vm.stopPolling()
            st = vm.state.value
            assertEquals("queued", st.job?.status) // 停止轮询不伪造 cancelled
            assertFalse(st.statusLabel.contains("已取消"))
            assertTrue("retry=" + st.retryText, st.retryText.contains("已停止自动刷新"))

            current = circuit
            vm.selectJob("job-demo-0001")
            TestSupport.awaitUntil { vm.state.value.job?.errorCategory == "circuit_open" }
            st = vm.state.value
            assertEquals("paused", st.viewState)
            assertTrue("status=" + st.statusLabel, st.statusLabel.contains("模型服务熔断"))
            assertFalse("must not show fake auto countdown: " + st.statusLabel, st.statusLabel.contains("预计"))
            assertTrue("retry=" + st.retryText, st.retryText.contains("手动恢复"))
            assertTrue("warning=" + st.pausedWarning, st.pausedWarning.contains("手动恢复"))
            assertTrue(st.pausedWarning.contains("模型服务熔断"))
        } finally {
            scope.cancel()
        }
    }

    // ---- 6. 历史单写 owner 与详情 fixture ----

    @Test
    fun historyWriteOwner_andArticleDetailFixture_matchExpectations() {
        val owner = expectations.obj("history_write_owner")
        assertEquals("server_detail_get_is_single_owner", owner.text("decision"))
        assertEquals("GET /v1/articles/{article_id} 成功后由后端自动记录历史（已登录用户）", owner.text("owner"))
        val rules = owner.obj("client_rules")
        assertTrue(rules.text("android").contains("不得"))
        assertTrue(rules.text("web").contains("不得"))
        assertTrue(owner.text("opt_out").contains("record_history=false"))

        val detailRoot = TestFixtures.v2Obj("article-detail.json")
        assertEquals(0, detailRoot.int("code"))
        val detail = json.decodeFromString(ArticleDetail.serializer(), detailRoot.obj("data").toString())
        assertEquals("demo-art-0001", detail.articleId)
        assertTrue(detail.isFavorite)
        val plain = detail.body?.takeIf { it.isNotBlank() } ?: detail.content
        assertNotNull("content/body present", plain)
        assertTrue(plain!!.isNotBlank())
        assertNotNull("body_html present", detail.bodyHtml)
        val payload = buildArticlePayload(
            detail = detail,
            tagDefs = emptyList(),
            related = emptyList(),
            checklist = buildChecklistPayload(
                checklist = null, applicable = false, canGenerate = false,
                fetching = false, loading = false, error = null, isAdmin = false,
            ),
            favorited = true,
        )
        assertTrue(payload.bodyHtml.isNotBlank())
    }
}
