package com.xmsb.app.ui.article

import com.xmsb.app.constants.Categories
import com.xmsb.app.constants.SourceNames
import com.xmsb.app.data.model.ArticleChecklist
import com.xmsb.app.data.model.ArticleDetail
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.DetailTag
import com.xmsb.app.data.model.TagDef
import com.xmsb.app.util.displayPublishedAt
import com.xmsb.app.util.formatDateTime
import com.xmsb.app.util.formatRelativeTime
import com.xmsb.app.util.isHighValue
import com.xmsb.app.util.scorePercent
import com.xmsb.app.util.valuePercent
import kotlinx.serialization.Serializable

/** 详情页整页渲染载荷（Kotlin → JS：window.XmsbArticle.render(payload)）。 */
@Serializable
data class ArticlePayload(
    val title: String,
    val sourceName: String,
    val publishedText: String,
    val wordCount: Int,
    val categoryName: String? = null,
    val scorePercent: Int? = null,
    /** 服务端价值档位（high / medium / low）；为空时 WebView 模板按百分比阈值分档 */
    val valueBand: String? = null,
    val categoryConfidencePercent: Int? = null,
    /** 仅高价值（优先 value_band=high，缺失时回退 ≥80 分）且理由非空时非空 */
    val aiSummary: String? = null,
    val fields: List<FieldPayload> = emptyList(),
    val tags: List<TagPayload> = emptyList(),
    val checklist: ChecklistPayload,
    /** 正文 HTML：优先后端清洗过的 body_html，缺失时用转义后的纯文本回退 */
    val bodyHtml: String = "",
    val bodyEmpty: Boolean = true,
    val related: List<RelatedPayload> = emptyList(),
    val favorited: Boolean = false,
    /** 原文链接（详情页正文头部「原文链接」行，点击走 openExternal 打开）；后端可能为空 */
    val url: String = "",
)

@Serializable
data class FieldPayload(
    val label: String,
    val value: String,
    val displayValue: String,
    val truncated: Boolean,
    val verified: Boolean,
    val confidencePercent: Int,
)

@Serializable
data class TagPayload(
    val name: String,
    val percent: Int,
    val evidence: String? = null,
)

@Serializable
data class RelatedPayload(
    val articleId: String,
    val title: String,
    val meta: String,
)

/** 清单区块状态（首屏随主载荷下发，之后用 window.XmsbArticle.setChecklist(obj) 增量更新）。 */
@Serializable
data class ChecklistPayload(
    val checklist: ArticleChecklist? = null,
    val applicable: Boolean,
    val canGenerate: Boolean,
    val has: Boolean,
    val fetching: Boolean,
    val loading: Boolean,
    val error: String? = null,
    val isAdmin: Boolean,
    /** 本轮渲染刚由管理员生成成功：清单弹窗自动打开（对齐网页 checklistOpen = true）。 */
    val justGenerated: Boolean = false,
)

/** 与后端 checklist_service 的适用条件一致：分类明确时只看分类，分类缺失才回退标签。 */
fun isChecklistApplicable(detail: ArticleDetail): Boolean {
    val category = detail.category?.trim().orEmpty()
    if (category.isNotEmpty()) return category == "project_application"
    return detail.tags.any { it.tag == "project_application" }
}

/** 对齐网页端 canGenerateChecklist：适用 + 有 project_application 抽取块（对象存在即可，网页 Boolean({}) 为 true）+ 有纯文本正文。 */
fun canGenerateChecklist(detail: ArticleDetail, applicable: Boolean): Boolean =
    applicable &&
        detail.extractions.containsKey("project_application") &&
        !(detail.body ?: detail.content).isNullOrBlank()

fun buildTagLabel(tagId: String, tagDefs: List<TagDef>): String =
    tagDefs.firstOrNull { it.id == tagId }?.name?.takeIf { it.isNotBlank() } ?: tagId

fun buildTagPayloads(tags: List<DetailTag>, tagDefs: List<TagDef>): List<TagPayload> = tags.map { tag ->
    TagPayload(
        name = buildTagLabel(tag.tag, tagDefs),
        percent = scorePercent(tag.confidence) ?: 0,
        evidence = tag.evidence,
    )
}

fun buildRelatedPayloads(related: List<ArticleSummary>): List<RelatedPayload> = related.map { item ->
    val meta = listOfNotNull(
        Categories.name(item.category).takeIf { it.isNotEmpty() },
        SourceNames.name(item.source),
        formatRelativeTime(displayPublishedAt(item.publishedAt, item.publishedAtUtc)),
    ).joinToString(" · ")
    RelatedPayload(articleId = item.articleId, title = item.title.ifBlank { "（无标题）" }, meta = meta)
}

fun buildChecklistPayload(
    checklist: ArticleChecklist?,
    applicable: Boolean,
    canGenerate: Boolean,
    fetching: Boolean,
    loading: Boolean,
    error: String?,
    isAdmin: Boolean,
    justGenerated: Boolean = false,
): ChecklistPayload = ChecklistPayload(
    checklist = checklist,
    applicable = applicable,
    canGenerate = canGenerate,
    has = checklist != null,
    fetching = fetching,
    loading = loading,
    error = error,
    isAdmin = isAdmin,
    justGenerated = justGenerated,
)

fun buildArticlePayload(
    detail: ArticleDetail,
    tagDefs: List<TagDef>,
    related: List<ArticleSummary>,
    checklist: ChecklistPayload,
    favorited: Boolean,
): ArticlePayload {
    val score = valuePercent(detail.valueScore, detail.relevanceScore)
    val reason = detail.relevanceReason?.trim().orEmpty()
    // AI 要素摘要：优先 value_band=high，缺失时回退百分制 ≥80；且理由非空
    val aiSummary = if (isHighValue(score, detail.valueBand) && reason.isNotEmpty()) reason else null
    val rawHtml = detail.bodyHtml?.trim().orEmpty()
    val bodyText = detail.body?.takeIf { it.isNotBlank() } ?: detail.content.orEmpty()
    val bodyHtml = if (rawHtml.isNotEmpty()) rawHtml else fallbackBodyHtml(bodyText)
    return ArticlePayload(
        title = detail.title.ifBlank { "（无标题）" },
        sourceName = SourceNames.name(detail.source),
        publishedText = formatDateTime(displayPublishedAt(detail.publishedAt, detail.publishedAtUtc)),
        wordCount = detail.contentLength,
        categoryName = detail.category?.takeIf { it.isNotBlank() }?.let { Categories.name(it) },
        scorePercent = score,
        valueBand = detail.valueBand,
        categoryConfidencePercent = scorePercent(detail.categoryConfidence),
        aiSummary = aiSummary,
        fields = buildFields(detail.category, detail.extractions).map { row ->
            FieldPayload(
                label = row.label,
                value = row.value,
                displayValue = row.displayValue,
                truncated = row.truncated,
                verified = row.verified,
                confidencePercent = row.confidencePercent,
            )
        },
        tags = buildTagPayloads(detail.tags, tagDefs),
        checklist = checklist,
        bodyHtml = bodyHtml,
        bodyEmpty = bodyHtml.isBlank(),
        related = buildRelatedPayloads(related),
        favorited = favorited,
        url = detail.url.trim(),
    )
}
