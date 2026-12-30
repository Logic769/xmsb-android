package com.xmsb.app.data.repo

import com.xmsb.app.data.model.ApiException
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
import com.xmsb.app.data.model.SearchPayload
import com.xmsb.app.data.model.SourceStat
import com.xmsb.app.data.model.TagDef
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.remote.apiCall
import com.xmsb.app.data.remote.apiCallFull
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
)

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
        val result = apiCallFull(json) {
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
            val meta = env.meta
            ArticlePage(
                items = env.data ?: emptyList(),
                total = meta.intOr("total", 0),
                limit = meta.intOr("limit", query.limit),
                offset = meta.intOr("offset", query.offset),
                undatedExcluded = meta.intOr("undated_excluded", 0),
            )
        }
    }

    suspend fun recommendations(limit: Int = 10): Result<RecommendationResult> =
        apiCallFull(json) { api.recommendations(limit) }.map { env ->
            RecommendationResult(
                items = env.data ?: emptyList(),
                personalized = env.meta.boolOr("personalized", false),
            )
        }

    suspend fun todos(limit: Int = 5): Result<TodoResult> =
        apiCallFull(json) { api.todos(limit) }.map { env ->
            TodoResult(
                items = env.data ?: emptyList(),
                total = env.meta.intOr("total", env.data?.size ?: 0),
            )
        }

    suspend fun categories(): Result<List<CategoryDef>> = apiCall(json) { api.categories() }

    suspend fun categoryStats(): Result<List<CategoryStat>> = apiCall(json) { api.categoryStats() }

    suspend fun sources(): Result<List<SourceStat>> = apiCall(json) { api.sources() }

    suspend fun industries(): Result<List<IndustryDef>> = apiCall(json) { api.industries() }

    suspend fun tags(): Result<List<TagDef>> = apiCall(json) { api.tags() }

    suspend fun search(query: SearchQuery): Result<SearchPayload> = apiCall(json) {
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
    }

    // ---- M4：公告详情 / 清单 / 收藏 ----

    suspend fun articleDetail(articleId: String): Result<ArticleDetail> =
        apiCall(json) { api.articleDetail(articleId) }

    /** 无清单时后端返回 404（checklist_not_found）：按「没有清单」处理，不算失败。 */
    suspend fun checklist(articleId: String): Result<ArticleChecklist?> {
        val result = apiCallFull(json) { api.checklist(articleId) }
        val error = result.exceptionOrNull()
        if (error is ApiException && error.httpStatus == 404) return Result.success(null)
        return result.map { it.data as ArticleChecklist }
    }

    suspend fun generateChecklist(articleId: String, force: Boolean): Result<ArticleChecklist> =
        apiCall(json) { longApi.generateChecklist(articleId, ChecklistGenerateRequest(force)) }

    suspend fun addFavorite(articleId: String): Result<FavoriteResponse> =
        apiCall(json) { api.addFavorite(FavoriteRequest(articleId)) }

    suspend fun removeFavorite(articleId: String): Result<FavoriteResponse> =
        apiCall(json) { api.removeFavorite(articleId) }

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
