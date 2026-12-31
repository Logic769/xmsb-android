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
    /** 语义检索命中相似度；keyword_complement 项为 null。 */
    @SerialName("semantic_score") val semanticScore: Double? = null,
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
    /** 结果来源：semantic / keyword / keyword_complement（旧服务缺失为 null）。 */
    val retrieval: String? = null,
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
data class SearchSemanticInfo(
    @SerialName("embedding_model") val embeddingModel: String? = null,
    val reranked: Boolean? = null,
    @SerialName("rerank_model") val rerankModel: String? = null,
    val candidates: Int? = null,
    @SerialName("keyword_candidates") val keywordCandidates: Int? = null,
    @SerialName("fallback_reason") val fallbackReason: String? = null,
    @SerialName("candidates_truncated") val candidatesTruncated: Boolean? = null,
    @SerialName("keyword_truncated") val keywordTruncated: Boolean? = null,
    @SerialName("keyword_complement_candidates") val keywordComplementCandidates: Int? = null,
    @SerialName("keyword_complement_truncated") val keywordComplementTruncated: Boolean? = null,
    @SerialName("fallback_code") val fallbackCode: String? = null,
    @SerialName("fallback_message") val fallbackMessage: String? = null,
)

/** WP1 additive：语义索引覆盖/更新状态；旧服务缺失时不崩溃。 */
@Serializable
data class EmbeddingCoverage(
    val model: String? = null,
    val total: Int? = null,
    val covered: Int? = null,
    val missing: Int? = null,
    val coverage: Double? = null,
    val retryable: Int? = null,
    @SerialName("index_state") val indexState: String? = null,
    @SerialName("runtime_available") val runtimeAvailable: Boolean? = null,
)

@Serializable
data class SearchPayload(
    val query: String = "",
    @SerialName("matched_tags") val matchedTags: List<String> = emptyList(),
    val terms: List<String> = emptyList(),
    val total: Int = 0,
    /** 服务端按每类封顶后实际返回的条数（与 total 不同）。 */
    val count: Int? = null,
    /** 与 count 同义的线上字段；兼容旧响应只返回该字段的情况。 */
    val returned: Int? = null,
    /** keyword / semantic / hybrid；旧响应缺失时为 null。 */
    val mode: String? = null,
    /** 冻结契约：exact（精确总数）| lower_bound（下界）；兼容旧值 candidate（候选集内计数，has_more=true 时为下界）。 */
    @SerialName("total_scope") val totalScope: String? = null,
    @SerialName("has_more") val hasMore: Boolean? = null,
    /** 服务端候选上限（若响应提供）；keyword 路径为 2000，semantic 为每类上限。 */
    @SerialName("candidate_limit") val candidateLimit: Int? = null,
    /** ok / fallback / not_requested；回退是可用的关键词结果而非失败。 */
    @SerialName("semantic_status") val semanticStatus: String? = null,
    /** 安全枚举：embedding_backend_disabled / local_model_unavailable / ...，不含堆栈/provider 细节。 */
    @SerialName("fallback_reason") val fallbackReason: String? = null,
    @SerialName("fallback_message") val fallbackMessage: String? = null,
    @SerialName("embedding_coverage") val embeddingCoverage: EmbeddingCoverage? = null,
    @SerialName("semantic_candidates_truncated") val semanticCandidatesTruncated: Boolean? = null,
    val semantic: SearchSemanticInfo? = null,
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
