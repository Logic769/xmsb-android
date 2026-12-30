package com.xmsb.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** GET /v1/todos 的 data 项：项目申报类公告中尚未到期的截止日期。 */
@Serializable
data class TodoItem(
    @SerialName("article_id") val articleId: String = "",
    @SerialName("deadline_raw") val deadlineRaw: String? = null,
    val title: String = "",
    val source: String? = null,
    val url: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    val category: String? = null,
    @SerialName("category_confidence") val categoryConfidence: Double? = null,
    val deadline: String = "",
    @SerialName("days_left") val daysLeft: Int = 0,
)

@Serializable
data class CategoryDef(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    @SerialName("article_count") val articleCount: Int = 0,
)

@Serializable
data class CategoryStat(
    val category: String = "",
    val count: Int = 0,
    @SerialName("avg_confidence") val avgConfidence: Double? = null,
)

/** GET /v1/schemas 的 data 项：大类抽取 schema 的字段名与触发标签。 */
@Serializable
data class SchemaDef(
    @SerialName("schema_id") val schemaId: String = "",
    val name: String = "",
    val category: String = "",
    @SerialName("trigger_tags") val triggerTags: List<String> = emptyList(),
    val fields: List<String> = emptyList(),
)

@Serializable
data class SourceStat(
    val source: String = "",
    @SerialName("source_filter") val sourceFilter: String? = null,
    val count: Int = 0,
    @SerialName("avg_confidence") val avgConfidence: Double? = null,
    @SerialName("latest_published_at") val latestPublishedAt: String? = null,
) {
    /** 传给 GET /v1/articles?source= 的筛选值（空来源用后端给的 __unlabeled__）。 */
    val filterValue: String
        get() = sourceFilter?.takeIf { it.isNotBlank() } ?: source
}

@Serializable
data class IndustryDef(
    val id: String = "",
    val name: String = "",
    val description: String = "",
    @SerialName("article_count") val articleCount: Int = 0,
)
