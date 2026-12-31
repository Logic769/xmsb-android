package com.xmsb.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

/**
 * 详情抽取字段：GET /v1/articles/{id} 的 extractions[schema_id][field]。
 * value 形状不固定（字符串/数字/字符串数组），用 JsonElement 承接；raw_text 是原文片段。
 */
@Serializable
data class ExtractionField(
    val value: JsonElement? = null,
    @SerialName("raw_text") val rawText: String? = null,
    val confidence: Double? = null,
    val verified: Boolean = false,
)

/** 详情里的标签（比列表多 evidence，可为 null）。 */
@Serializable
data class DetailTag(
    val tag: String = "",
    val confidence: Double? = null,
    val evidence: String? = null,
    val engine: String? = null,
)

/** GET /v1/articles/{article_id} 的 data（见 docs/api/api-contract.md §文章详情）。 */
@Serializable
data class ArticleDetail(
    @SerialName("article_id") val articleId: String = "",
    val source: String = "",
    val url: String = "",
    val title: String = "",
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("published_at_utc") val publishedAtUtc: String? = null,
    @SerialName("content_length") val contentLength: Int = 0,
    val body: String? = null,
    /** 兼容部分响应/契约 fixture 使用 content 表示正文纯文本。 */
    val content: String? = null,
    @SerialName("body_html") val bodyHtml: String? = null,
    @SerialName("is_favorite") val isFavorite: Boolean = false,
    val category: String? = null,
    @SerialName("category_confidence") val categoryConfidence: Double? = null,
    @SerialName("category_engine") val categoryEngine: String? = null,
    val industry: String? = null,
    @SerialName("industry_confidence") val industryConfidence: Double? = null,
    @SerialName("industry_engine") val industryEngine: String? = null,
    @SerialName("tag_engine") val tagEngine: String? = null,
    @SerialName("extract_engine") val extractEngine: String? = null,
    @SerialName("relevance_score") val relevanceScore: Double? = null,
    @SerialName("relevance_engine") val relevanceEngine: String? = null,
    @SerialName("relevance_reason") val relevanceReason: String? = null,
    /** v2 价值分（0-1）；legacy 模式为 null，客户端需回退 relevance_score */
    @SerialName("value_score") val valueScore: Double? = null,
    @SerialName("value_band") val valueBand: String? = null,
    @SerialName("category_fit") val categoryFit: Double? = null,
    @SerialName("score_version") val scoreVersion: String? = null,
    @SerialName("analyzed_at") val analyzedAt: String = "",
    val tags: List<DetailTag> = emptyList(),
    /** schema_id（大类 id）→ 字段名 → 抽取结果 */
    val extractions: Map<String, Map<String, ExtractionField>> = emptyMap(),
)

@Serializable
data class ChecklistItem(
    val text: String = "",
    /** excerpt = 原文依据；suggested = 建议步骤 */
    val basis: String = "suggested",
    @SerialName("source_text") val sourceText: String? = null,
    val verified: Boolean = false,
)

/** GET/POST /v1/articles/{id}/checklist 的 data。 */
@Serializable
data class ArticleChecklist(
    @SerialName("article_id") val articleId: String = "",
    val title: String = "",
    val url: String = "",
    val engine: String = "",
    @SerialName("generated_at") val generatedAt: String = "",
    val items: List<ChecklistItem> = emptyList(),
)

@Serializable
data class ChecklistGenerateRequest(val force: Boolean = false)

@Serializable
data class FavoriteRequest(@SerialName("article_id") val articleId: String)

@Serializable
data class FavoriteResponse(
    @SerialName("article_id") val articleId: String = "",
    val favorite: Boolean = false,
    /** DELETE /v1/me/favorites/{id} 的实际变更标记：false 表示服务端原本就没有这条收藏。 */
    val removed: Boolean? = null,
    /** POST /v1/me/favorites 是否新建（已存在时为 false）。 */
    val created: Boolean? = null,
)
