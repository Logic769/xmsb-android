package com.xmsb.app.data.repo

import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.ArticleChecklist
import com.xmsb.app.data.model.ArticleDetail
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.CategoryDef
import com.xmsb.app.data.model.CategoryStat
import com.xmsb.app.data.model.ChecklistGenerateRequest
import com.xmsb.app.data.model.FavoriteRequest
import com.xmsb.app.data.model.FavoriteResponse
import com.xmsb.app.data.model.HistoryRequest
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.PageMeta
import com.xmsb.app.data.model.PageScopes
import com.xmsb.app.data.model.SearchPayload
import com.xmsb.app.data.model.normalizeTotalScope
import com.xmsb.app.data.model.parsePageMeta
import com.xmsb.app.data.model.SourceStat
import com.xmsb.app.data.model.TagDef
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.remote.apiCall
import com.xmsb.app.data.remote.apiCallRetry
import com.xmsb.app.data.remote.apiCallWithRetry
import com.xmsb.app.data.remote.requireData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull

data class ArticleQuery(
    val category: String? = null,
    val sources: List<String> = emptyList(),
    val industry: String? = null,
    val publishedFrom: String? = null,
    val publishedTo: String? = null,
    /** high / medium / low；仅传非空值 */
    val valueBand: String? = null,
    val sort: String = "published_desc",
    val limit: Int = 10,
    val offset: Int = 0,
)

data class ArticlePage(
    val items: List<ArticleSummary>,
    val total: Int,
    val limit: Int,
    val offset: Int,
    val undatedExcluded: Int,
    /** 契约 v2 分页口径：exact | lower_bound；缺失 scope 视为未声明精确总数。 */
    val totalScope: String? = null,
    val count: Int? = null,
    val hasMore: Boolean? = null,
    val asOf: String? = null,
) {
    val pageMeta: PageMeta
        get() = PageMeta(
            total = total,
            count = count,
            limit = limit,
            offset = offset,
            hasMore = hasMore,
            totalScope = totalScope,
            asOf = asOf,
        )

    /** 仅显式 exact 为精确总数；lower_bound/未知/缺失均保守。 */
    fun isLowerBound(): Boolean = normalizeTotalScope(totalScope) != PageScopes.EXACT

    fun effectiveHasMore(): Boolean? = pageMeta.effectiveHasMore(count ?: items.size)
}

data class RecommendationResult(
    val items: List<ArticleSummary>,
    val personalized: Boolean,
)

data class TodoResult(
    val items: List<TodoItem>,
    val total: Int,
)

/** 检索参数（GET /v1/search，只放非空列表；空列表即不传，避免后端把空串当筛选值）。 */
data class SearchQuery(
    val q: String,
    val categories: List<String> = emptyList(),
    val sources: List<String> = emptyList(),
    val industries: List<String> = emptyList(),
    val publishedFrom: String? = null,
    val publishedTo: String? = null,
    /** high / medium / low；仅传非空值 */
    val valueBand: String? = null,
    val sort: String = "relevance",
    val perCategory: Int = 100,
    val includeBody: Boolean = false,
)

const val VALUE_BAND_HIGH = "high"

/** 检索请求参数：仅高价值筛选改发 value_band=high（不再发送 min_relevance）。 */
fun buildSearchQuery(
    q: String,
    categories: List<String> = emptyList(),
    sources: List<String> = emptyList(),
    industries: List<String> = emptyList(),
    publishedFrom: String? = null,
    publishedTo: String? = null,
    highValueOnly: Boolean = false,
    sort: String = "relevance",
    perCategory: Int = 100,
    includeBody: Boolean = false,
): SearchQuery = SearchQuery(
    q = q,
    categories = categories,
    sources = sources,
    industries = industries,
    publishedFrom = publishedFrom,
    publishedTo = publishedTo,
    valueBand = if (highValueOnly) VALUE_BAND_HIGH else null,
    sort = sort,
    perCategory = perCategory,
    includeBody = includeBody,
)

/** 内容域仓库：首页统计/推荐/待办 + 分类列表 + 筛选词表 + 检索。 */
class ArticleRepository(
    private val api: ApiService,
    private val longApi: ApiService,
    private val json: Json,
) {

    suspend fun listArticles(query: ArticleQuery): Result<ArticlePage> {
        val result = apiCallWithRetry(json) {
            api.listArticles(
                category = query.category,
                tag = null,
                sources = query.sources,
                industry = query.industry,
                publishedFrom = query.publishedFrom,
                publishedTo = query.publishedTo,
                valueBand = query.valueBand,
                sort = query.sort,
                limit = query.limit,
                offset = query.offset,
            )
        }
        return result.map { env ->
            val items = env.data ?: emptyList()
            val meta = parsePageMeta(env.meta)
            ArticlePage(
                items = items,
                total = meta.total,
                limit = meta.limit ?: query.limit,
                offset = meta.offset ?: query.offset,
                undatedExcluded = env.meta.intOr("undated_excluded", 0),
                totalScope = meta.totalScope,
                count = meta.count ?: items.size,
                hasMore = meta.hasMore,
                asOf = meta.asOf,
            )
        }
    }

    suspend fun recommendations(limit: Int = 10): Result<RecommendationResult> =
        apiCallWithRetry(json) { api.recommendations(limit) }.map { env ->
            RecommendationResult(
                items = env.data ?: emptyList(),
                personalized = env.meta.boolOr("personalized", false),
            )
        }

    suspend fun todos(limit: Int = 5): Result<TodoResult> =
        apiCallWithRetry(json) { api.todos(limit) }.map { env ->
            TodoResult(
                items = env.data ?: emptyList(),
                total = env.meta.intOr("total", env.data?.size ?: 0),
            )
        }

    suspend fun categories(): Result<List<CategoryDef>> =
        apiCallRetry(json) { api.categories() }.map { it ?: emptyList() }

    suspend fun categoryStats(): Result<List<CategoryStat>> =
        apiCallRetry(json) { api.categoryStats() }.map { it ?: emptyList() }

    suspend fun sources(): Result<List<SourceStat>> =
        apiCallRetry(json) { api.sources() }.map { it ?: emptyList() }

    suspend fun industries(): Result<List<IndustryDef>> =
        apiCallRetry(json) { api.industries() }.map { it ?: emptyList() }

    suspend fun tags(): Result<List<TagDef>> =
        apiCallRetry(json) { api.tags() }.map { it ?: emptyList() }

    suspend fun search(query: SearchQuery): Result<SearchPayload> = apiCallRetry(json) {
        api.search(
            q = query.q,
            perCategory = query.perCategory,
            includeBody = query.includeBody,
            categories = query.categories.takeIf { it.isNotEmpty() },
            industries = query.industries.takeIf { it.isNotEmpty() },
            sources = query.sources.takeIf { it.isNotEmpty() },
            publishedFrom = query.publishedFrom,
            publishedTo = query.publishedTo,
            valueBand = query.valueBand,
            sort = query.sort,
        )
    }.requireData("服务端未返回检索结果")

    // ---- M4：公告详情 / 清单 / 收藏 ----

    suspend fun articleDetail(articleId: String): Result<ArticleDetail> =
        apiCallRetry(json) { api.articleDetail(articleId) }
            .requireData("服务端未返回文章详情")

    /** 无清单时后端返回 404（checklist_not_found）：按「没有清单」处理，不算失败。 */
    suspend fun checklist(articleId: String): Result<ArticleChecklist?> {
        val result = apiCallWithRetry(json) { api.checklist(articleId) }
        val error = result.exceptionOrNull()
        // 只有明确的「清单不存在」（40402 / checklist_not_found）才当成没有清单；
        // 40401 文章不存在、裸 404 等其它 404 必须继续作为失败抛出（不吞成空清单）。
        if (error is ApiException && error.httpStatus == 404 &&
            (error.code == BizCode.CHECKLIST_NOT_FOUND || error.machineCode == "checklist_not_found")
        ) {
            return Result.success(null)
        }
        if (error != null) {
            return Result.failure(error as? ApiException ?: ApiException(BizCode.SERVER_ERROR, "请求失败"))
        }
        val data = result.getOrNull()?.data
        return if (data != null) {
            Result.success(data)
        } else {
            Result.failure(ApiException(BizCode.SERVER_ERROR, "服务端未返回清单"))
        }
    }

    suspend fun generateChecklist(articleId: String, force: Boolean): Result<ArticleChecklist> =
        apiCall(json) { longApi.generateChecklist(articleId, ChecklistGenerateRequest(force)) }
            .requireData("服务端未返回申报清单")

    // 收藏/取消收藏属于写操作：204/空 data 视为成功（回退为本地请求状态，不按失败处理）
    suspend fun addFavorite(articleId: String): Result<FavoriteResponse> =
        apiCall(json) { api.addFavorite(FavoriteRequest(articleId)) }
            .map { it ?: FavoriteResponse(articleId = articleId, favorite = true) }

    suspend fun removeFavorite(articleId: String): Result<FavoriteResponse> =
        apiCall(json) { api.removeFavorite(articleId) }
            .map { it ?: FavoriteResponse(articleId = articleId, favorite = false, removed = null) }

    /** 打开详情时静默记录浏览历史：失败不影响阅读，不向上暴露错误。 */
    suspend fun recordHistory(articleId: String) {
        if (articleId.isBlank()) return
        apiCall(json) { api.recordHistory(HistoryRequest(articleId)) }
    }
}

private fun JsonObject?.intOr(key: String, def: Int): Int {
    val primitive = this?.get(key) as? JsonPrimitive ?: return def
    return if (primitive.isString) {
        primitive.content.toIntOrNull() ?: def
    } else {
        primitive.intOrNull ?: def
    }
}

private fun JsonObject?.boolOr(key: String, def: Boolean): Boolean {
    val primitive = this?.get(key) as? JsonPrimitive ?: return def
    return primitive.booleanOrNull ?: def
}
