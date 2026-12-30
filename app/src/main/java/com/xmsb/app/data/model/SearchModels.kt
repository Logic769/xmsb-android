package com.xmsb.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 单条检索结果的查询命中明细（GET /v1/search 的 item.relevance；查询匹配分不对外展示）。 */
@Serializable
data class SearchRelevance(
    val score: Double = 0.0,
    @SerialName("tag_confidence") val tagConfidence: Double? = null,
    @SerialName("title_hits") val titleHits: Int = 0,
    @SerialName("body_hits") val bodyHits: Int = 0,
    @SerialName("matched_tags") val matchedTags: List<String> = emptyList(),
    @SerialName("matched_terms") val matchedTerms: List<String> = emptyList(),
)

/** 检索结果里的命中标签（比列表接口多 evidence；字段可空以兼容旧数据）。 */
@Serializable
data class SearchTag(
    val tag: String = "",
    val confidence: Double? = null,
    val evidence: String? = null,
    val engine: String? = null,
)

/** GET /v1/search 的 groups[].items[] 项（与 /v1/articles 的 ArticleSummary 形状不同）。 */
@Serializable
data class SearchItem(
    @SerialName("article_id") val articleId: String = "",
    val source: String? = null,
    val url: String? = null,
    val title: String = "",
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("published_at_utc") val publishedAtUtc: String? = null,
    @SerialName("content_length") val contentLength: Int? = null,
    val category: String? = null,
    @SerialName("category_confidence") val categoryConfidence: Double? = null,
    val industry: String? = null,
    @SerialName("industry_confidence") val industryConfidence: Double? = null,
    val tags: List<SearchTag> = emptyList(),
    val relevance: SearchRelevance = SearchRelevance(),
    /** 旧版文章级分数（0-1）；v2 客户端优先 value_score，缺失时回退该字段 */
    @SerialName("relevance_score") val relevanceScore: Double? = null,
    @SerialName("relevance_engine") val relevanceEngine: String? = null,
    @SerialName("relevance_reason") val relevanceReason: String? = null,
    @SerialName("value_score") val valueScore: Double? = null,
    @SerialName("value_band") val valueBand: String? = null,
    @SerialName("category_fit") val categoryFit: Double? = null,
    @SerialName("score_version") val scoreVersion: String? = null,
)

@Serializable
data class SearchGroup(
    val category: String = "",
    /** 该大类在候选库里的命中总数（items 可能被 per_category 截断） */
    val count: Int = 0,
    val items: List<SearchItem> = emptyList(),
)

/** GET /v1/search 的 data。 */
@Serializable
data class SearchPayload(
    val query: String = "",
    @SerialName("matched_tags") val matchedTags: List<String> = emptyList(),
    val terms: List<String> = emptyList(),
    val total: Int = 0,
    val groups: List<SearchGroup> = emptyList(),
    val sort: String? = null,
    /** 候选集是否打满 2000 条（true 时 total 只是下界） */
    val truncated: Boolean = false,
    @SerialName("undated_excluded") val undatedExcluded: Int = 0,
)

/** GET /v1/tags 的 data 项。 */
@Serializable
data class TagDef(
    val id: String = "",
    val name: String = "",
    val group: String? = null,
    val keywords: List<String> = emptyList(),
    @SerialName("article_count") val articleCount: Int = 0,
)
