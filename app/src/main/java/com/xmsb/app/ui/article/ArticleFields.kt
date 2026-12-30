package com.xmsb.app.ui.article

import com.xmsb.app.data.model.ExtractionField
import com.xmsb.app.util.scorePercent
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/** 关键信息一行（对应网页端 ArticleView 的 FieldRow）。 */
data class FieldRow(
    val key: String,
    val label: String,
    /** 原始值；空串表示没抽到 */
    val value: String,
    /** 超过 120 字的截断展示值 */
    val displayValue: String,
    val truncated: Boolean,
    val verified: Boolean,
    val confidencePercent: Int,
)

/** 抽取字段中文名（照 insight-web ArticleView FIELD_LABELS 移植；未登记的 key 原样显示）。 */
val FIELD_LABELS: Map<String, String> = mapOf(
    // 项目申报
    "program_name" to "项目名称",
    "issuing_authority" to "发布单位",
    "eligible_applicants" to "申报主体",
    "materials" to "申报材料",
    "deadline" to "截止日期",
    "deadline_raw" to "截止时间原文",
    "funding_amount" to "资助额度",
    "focus_areas" to "重点领域",
    "application_channel" to "申报渠道",
    "contact" to "联系方式",
    // 行业政策
    "policy_name" to "政策名称",
    "document_number" to "文号",
    "policy_type" to "政策类型",
    "effective_date" to "施行日期",
    "validity_period" to "有效期",
    "applicable_scope" to "适用范围",
    "key_measures" to "主要举措",
    "target_industries" to "涉及行业",
    // 人才申报
    "talent_program_name" to "人才计划/项目",
    "talent_targets" to "人才类别/对象",
    "talent_eligibility" to "申报条件",
    "benefits" to "支持措施",
    // 企业资质申报
    "certification_name" to "资质名称",
    "certification_level" to "资质等级/类别",
    "eligible_entities" to "申报主体",
    "certification_conditions" to "认定条件",
    "review_requirement" to "复审要求",
    // 资金补贴
    "subsidy_name" to "补贴项目名称",
    "funding_type" to "资金类型",
    "funding_standard" to "补助标准",
    "subsidy_conditions" to "申报条件",
)

/** 每个大类自己的标准要素（照 insight-web CATEGORY_FIELD_ORDER 移植）。 */
val CATEGORY_FIELD_ORDER: Map<String, List<String>> = mapOf(
    "project_application" to listOf(
        "program_name", "issuing_authority", "eligible_applicants", "materials", "deadline",
        "deadline_raw", "funding_amount", "focus_areas", "application_channel", "contact",
    ),
    "industry_policy" to listOf(
        "policy_name", "issuing_authority", "document_number", "policy_type", "effective_date",
        "validity_period", "applicable_scope", "key_measures", "target_industries",
    ),
    "talent_application" to listOf(
        "talent_program_name", "issuing_authority", "talent_targets", "talent_eligibility",
        "benefits", "funding_amount", "deadline", "deadline_raw", "materials",
        "application_channel", "contact",
    ),
    "enterprise_certification" to listOf(
        "certification_name", "issuing_authority", "certification_level", "eligible_entities",
        "certification_conditions", "materials", "deadline", "deadline_raw", "validity_period",
        "review_requirement", "benefits", "application_channel",
    ),
    "funding_subsidy" to listOf(
        "subsidy_name", "issuing_authority", "funding_type", "funding_amount", "funding_standard",
        "eligible_entities", "subsidy_conditions", "deadline", "deadline_raw", "materials",
        "application_channel", "contact",
    ),
)

/** 关键信息是摘要：超过该长度截断展示（完整值放在 title 里）。 */
const val FIELD_VALUE_MAX_CHARS = 120

/** 抽取字段值 → 文本（数组用「；」连接；null → 空串）。 */
fun fieldValueOf(raw: JsonElement?): String {
    if (raw == null || raw is JsonNull) return ""
    if (raw is JsonArray) {
        return raw.map { e ->
            when {
                e is JsonNull -> ""
                e is JsonPrimitive -> e.content.trim()
                else -> e.toString().trim()
            }
        }.filter { it.isNotBlank() }.joinToString("；")
    }
    if (raw is JsonPrimitive) return raw.content.trim()
    return raw.toString().trim()
}

/** 折叠空白并截断到 120 字以内；返回 (展示值, 是否截断)。 */
fun compactFieldValue(raw: String): Pair<String, Boolean> {
    val text = raw.replace(Regex("\\s+"), " ").trim()
    if (text.length <= FIELD_VALUE_MAX_CHARS) return text to false
    val cut = text.substring(0, FIELD_VALUE_MAX_CHARS - 1).trimEnd() + "…"
    return cut to true
}

/**
 * 按大类 schema 铺满关键信息（照 ArticleView.fields 规则）：
 * - 大类明确时只看同名抽取块；只有分类缺失的旧数据才回退第一个块
 * - 标准要素始终出全行，缺值 → value=""（界面标「未提取到」）
 * - 抽取块里多出的 key 追加在末尾
 */
fun buildFields(
    category: String?,
    extractions: Map<String, Map<String, ExtractionField>>,
): List<FieldRow> {
    val cat = category?.trim().orEmpty()
    val schemaKey = if (cat.isNotEmpty()) {
        if (extractions.containsKey(cat)) cat else ""
    } else {
        extractions.keys.firstOrNull() ?: ""
    }
    val schema = if (schemaKey.isNotEmpty()) extractions[schemaKey] ?: emptyMap() else emptyMap()
    val order = CATEGORY_FIELD_ORDER[cat] ?: CATEGORY_FIELD_ORDER[schemaKey] ?: emptyList()
    val keys = LinkedHashSet<String>()
    keys.addAll(order)
    keys.addAll(schema.keys)
    val rows = keys.map { key ->
        val field = schema[key]
        val value = fieldValueOf(field?.value)
        val (display, overLength) = compactFieldValue(value)
        FieldRow(
            key = key,
            label = FIELD_LABELS[key] ?: key,
            value = value,
            displayValue = display,
            // 与网页端一致：展示值与原值有差异（折叠空白或截断）就提供全文提示
            truncated = display != value || overLength,
            verified = field?.verified ?: false,
            confidencePercent = scorePercent(field?.confidence ?: 0.0) ?: 0,
        )
    }
    return rows.sortedBy { row ->
        val index = order.indexOf(row.key)
        if (index < 0) order.size else index
    }
}

/**
 * 无 body_html 时的正文回退：把纯文本按空行分段、单换行转 <br>，并转义 HTML 特殊字符
 * （对齐网页端 MarkdownIt html:false 的「转义后渲染」语义；不引入 JS 侧 Markdown 库）。
 */
fun fallbackBodyHtml(body: String): String {
    val text = body.trim()
    if (text.isEmpty()) return ""
    val escaped = text
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
    val paragraphs = escaped.split(Regex("\\n\\s*\\n"))
    val sb = StringBuilder()
    for (p in paragraphs) {
        val lines = p.split('\n').map { it.trim() }
        if (lines.all { it.isEmpty() }) continue
        sb.append("<p>").append(lines.joinToString("<br>")).append("</p>")
    }
    return sb.toString()
}
