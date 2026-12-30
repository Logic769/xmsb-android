package com.xmsb.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class TagScore(
    val tag: String = "",
    val confidence: Double? = null,
    val engine: String? = null,
)

/**
 * 列表项：GET /v1/articles 的 data 项，也是 GET /v1/recommendations 的 data 项。
 * 列表没有正文与 extractions；只有 relevance_reason（高价值时可作 AI 摘要）。
 */
@Serializable
data class ArticleSummary(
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
    @SerialName("relevance_score") val relevanceScore: Double? = null,
    @SerialName("relevance_engine") val relevanceEngine: String? = null,
    @SerialName("relevance_reason") val relevanceReason: String? = null,
    /** v2 价值分（0-1）；legacy 模式为 null，客户端需回退 relevance_score */
    @SerialName("value_score") val valueScore: Double? = null,
    /** v2 价值档位：high / medium / low；legacy 为 null */
    @SerialName("value_band") val valueBand: String? = null,
    @SerialName("category_fit") val categoryFit: Double? = null,
    @SerialName("score_version") val scoreVersion: String? = null,
    /** 个性化推荐综合分（/v1/articles 登录态也会带） */
    val relevance: Double? = null,
    @SerialName("profile_reason") val profileReason: String? = null,
    val tags: List<TagScore> = emptyList(),
)
