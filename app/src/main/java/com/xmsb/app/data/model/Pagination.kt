package com.xmsb.app.data.model

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** 契约 v2 分页口径：exact（精确总数）| lower_bound（下界/可能更多）。 */
object PageScopes {
    const val EXACT = "exact"
    const val LOWER_BOUND = "lower_bound"
    /** 旧 v1 search 的兼容别名。 */
    const val CANDIDATE = "candidate"
}

/**
 * 列表分页 meta（GET /v1/articles、/v1/me/favorites、/v1/me/history 等）。
 * 缺失字段按旧服务兼容处理（null），不崩溃。
 */
data class PageMeta(
    val total: Int = 0,
    val count: Int? = null,
    val limit: Int? = null,
    val offset: Int? = null,
    val hasMore: Boolean? = null,
    val totalScope: String? = null,
    val asOf: String? = null,
) {
    /**
     * 归一化口径：仅显式 exact 返回 exact；lower_bound/旧 candidate 别名/未知值返回 lower_bound；
     * 旧服务缺失 total_scope 返回 null 以标识“未声明”，但 isLowerBound/totalScopeLabel/pageCountForScope
     * 均把缺失按保守下界处理（不得宣称精确“共 N 条”）。
     */
    fun normalizedScope(): String? = normalizeTotalScope(totalScope)

    /**
     * 只有显式 total_scope=exact 才是精确总数；lower_bound/candidate/未知值，以及旧服务缺失 total_scope，
     * 均按保守口径处理（新客户端不得宣称“共 N 条”）。
     */
    fun isLowerBound(): Boolean = normalizedScope() != PageScopes.EXACT

    /** 是否还有下一页：优先服务端 has_more；否则 exact/旧服务用 offset+count<total 推算。 */
    fun effectiveHasMore(fallbackCount: Int? = null): Boolean? {
        hasMore?.let { return it }
        val c = count ?: fallbackCount ?: return null
        val o = offset ?: 0
        return when (normalizedScope()) {
            PageScopes.LOWER_BOUND -> o + c < total || total == 0
            else -> o + c < total
        }
    }
}

/** null/空白 = 旧服务缺失；exact；lower_bound（含旧 candidate 别名）；其他未知值按 lower_bound 保守。 */
fun normalizeTotalScope(raw: String?): String? {
    val value = raw?.trim()?.lowercase().orEmpty()
    if (value.isEmpty()) return null
    return when (value) {
        PageScopes.EXACT -> PageScopes.EXACT
        PageScopes.LOWER_BOUND, PageScopes.CANDIDATE -> PageScopes.LOWER_BOUND
        else -> PageScopes.LOWER_BOUND
    }
}

/**
 * 分页总数用户文案（契约 v2 legacy_missing_scope）：
 * - 仅显式 total_scope=exact 显示“共 N 条”；
 * - lower_bound / candidate / 未知值 / 旧服务缺失 scope 一律保守显示“至少 N 条”，不得宣称精确总数。
 */
fun totalScopeLabel(total: Int, scope: String?): String =
    if (normalizeTotalScope(scope) == PageScopes.EXACT) "共 $total 条" else "至少 $total 条"

/**
 * 分页页数：仅显式 exact 由 total 推导；lower_bound/未知/缺失 scope 且 has_more=true 时
 * 至少允许比 total 推导多翻一页（服务端可能还有更多）。
 */
fun pageCountForScope(total: Int, pageSize: Int, scope: String?, hasMore: Boolean?, currentPage: Int): Int {
    if (pageSize <= 0) return 1
    val base = maxOf(1, (total + pageSize - 1) / pageSize)
    if (normalizeTotalScope(scope) == PageScopes.EXACT) return base
    // 非 exact：has_more 时至少多一页；已显示页（currentPage）不因 total 只是下界而收缩
    return if (hasMore == true) maxOf(base, currentPage + 1) else maxOf(base, currentPage)
}

fun parsePageMeta(meta: JsonObject?): PageMeta {
    if (meta == null) return PageMeta()
    return PageMeta(
        total = meta.intValue("total") ?: 0,
        count = meta.intValue("count"),
        limit = meta.intValue("limit"),
        offset = meta.intValue("offset"),
        hasMore = meta.boolValue("has_more"),
        totalScope = meta.stringValue("total_scope"),
        asOf = meta.stringValue("as_of"),
    )
}

fun JsonObject?.intValue(key: String): Int? {
    val primitive = this?.get(key) as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.contentOrNull?.toIntOrNull() else primitive.intOrNull
}

fun JsonObject?.longValue(key: String): Long? {
    val primitive = this?.get(key) as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.contentOrNull?.toLongOrNull() else primitive.intOrNull?.toLong()
}

fun JsonObject?.boolValue(key: String): Boolean? {
    val primitive = this?.get(key) as? JsonPrimitive ?: return null
    return if (primitive.isString) primitive.contentOrNull?.lowercase()?.let {
        when (it) {
            "true", "1" -> true
            "false", "0" -> false
            else -> null
        }
    } else {
        primitive.booleanOrNull
    }
}

fun JsonObject?.stringValue(key: String): String? {
    val primitive = this?.get(key) as? JsonPrimitive ?: return null
    return primitive.contentOrNull
}
