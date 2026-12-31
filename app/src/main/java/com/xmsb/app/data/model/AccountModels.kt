package com.xmsb.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 我的收藏条目（GET /v1/me/favorites data[]，对齐 insight-web api/account.ts FavoriteItem）。 */
@Serializable
data class FavoriteItem(
    @SerialName("article_id") val articleId: String = "",
    @SerialName("favorited_at") val favoritedAt: String = "",
    val title: String = "",
    val source: String? = null,
    val url: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("published_at_utc") val publishedAtUtc: String? = null,
    val category: String? = null,
    @SerialName("category_confidence") val categoryConfidence: Double? = null,
    @SerialName("content_length") val contentLength: Int? = null,
)

/** 浏览历史条目（GET /v1/me/history data[]）。 */
@Serializable
data class HistoryItem(
    @SerialName("article_id") val articleId: String = "",
    @SerialName("viewed_at") val viewedAt: String = "",
    val title: String = "",
    val source: String? = null,
    val url: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
    @SerialName("published_at_utc") val publishedAtUtc: String? = null,
    val category: String? = null,
    @SerialName("category_confidence") val categoryConfidence: Double? = null,
    @SerialName("content_length") val contentLength: Int? = null,
)

@Serializable
data class HistoryRequest(
    @SerialName("article_id") val articleId: String,
)

@Serializable
data class RecordHistoryResponse(
    @SerialName("article_id") val articleId: String = "",
    val recorded: Boolean = true,
)

@Serializable
data class ClearHistoryResponse(
    val cleared: Int = 0,
)

/** 个性化设置（GET/PUT /v1/me/preferences data）。 */
@Serializable
data class Preferences(
    val industries: List<String> = emptyList(),
    @SerialName("push_enabled") val pushEnabled: Boolean = true,
    @SerialName("digest_time") val digestTime: String = "09:00",
    @SerialName("updated_at") val updatedAt: String? = null,
)

@Serializable
data class PreferencesRequest(
    val industries: List<String>,
    @SerialName("push_enabled") val pushEnabled: Boolean,
    @SerialName("digest_time") val digestTime: String,
)

/** 站内消息通知（GET /v1/notifications data[]）。 */
@Serializable
data class NotificationItem(
    val id: Long = 0,
    @SerialName("article_id") val articleId: String? = null,
    val kind: String = "",
    val title: String = "",
    val message: String = "",
    @SerialName("created_at") val createdAt: String = "",
    @SerialName("read_at") val readAt: String? = null,
    val read: Boolean = false,
    val url: String? = null,
    val source: String? = null,
    val category: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
)

@Serializable
data class ReadAllResponse(
    val updated: Int = 0,
    val unread: Int = 0,
)

/** WP9 契约 v2：收藏批量删除请求（POST /v1/me/favorites/batch-delete，1..100 个 ID）。 */
@Serializable
data class BatchDeleteRequest(
    @SerialName("article_ids") val articleIds: List<String>,
)

/** 批量删除逐项结果；字段可空以兼容缺失/旧服务，禁止在缺失时猜测成功。 */
@Serializable
data class BatchDeleteItem(
    @SerialName("article_id") val articleId: String = "",
    val status: String = "",
    val removed: Boolean? = null,
    @SerialName("removed_count") val removedCount: Int? = null,
    val code: String? = null,
    val retryable: Boolean? = null,
)

/** 批量删除顶层结果：removed_count 是唯一变更计数依据；favorite_total 是事务后服务端事实。 */
@Serializable
data class BatchDeleteResponse(
    @SerialName("requested_count") val requestedCount: Int? = null,
    @SerialName("unique_count") val uniqueCount: Int? = null,
    @SerialName("removed_count") val removedCount: Int? = null,
    @SerialName("not_removed_count") val notRemovedCount: Int? = null,
    @SerialName("failed_count") val failedCount: Int? = null,
    @SerialName("favorite_total") val favoriteTotal: Int? = null,
    @SerialName("idempotent_replay") val idempotentReplay: Boolean? = null,
    val results: List<BatchDeleteItem>? = null,
)

