package com.xmsb.app.data.repo

import com.xmsb.app.data.model.BatchDeleteRequest
import com.xmsb.app.data.model.BatchDeleteResponse
import com.xmsb.app.data.model.FavoriteItem
import com.xmsb.app.data.model.FavoriteResponse
import com.xmsb.app.data.model.HistoryItem
import com.xmsb.app.data.model.PageMeta
import com.xmsb.app.data.model.parsePageMeta
import com.xmsb.app.data.model.HistoryRequest
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.data.model.Preferences
import com.xmsb.app.data.model.PreferencesRequest
import com.xmsb.app.data.model.ReadAllResponse
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.remote.apiCall
import com.xmsb.app.data.remote.apiCallRetry
import com.xmsb.app.data.remote.apiCallWithRetry
import com.xmsb.app.data.remote.requireData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

data class MePage<T>(
    val items: List<T>,
    val total: Int,
    val count: Int? = null,
    val limit: Int? = null,
    val offset: Int? = null,
    val hasMore: Boolean? = null,
    val totalScope: String? = null,
    val asOf: String? = null,
) {
    val pageMeta: PageMeta
        get() = PageMeta(
            total = total,
            count = count,
            limit = limit,
            offset = offset,
            hasMore = hasMore,
            totalScope = totalScope,
            asOf = asOf,
        )

    /** 下界/未知口径时页面不得显示为精确总数。 */
    fun isLowerBound(): Boolean = pageMeta.isLowerBound()
}

data class NotificationPage(
    val items: List<NotificationItem>,
    val total: Int,
    val unread: Int,
)

/** 个人中心 + 站内通知仓库（对齐 insight-web api/account.ts、api/notifications.ts）。 */
class MeRepository(
    private val api: ApiService,
    private val json: Json,
) {

    suspend fun favorites(limit: Int, offset: Int): Result<MePage<FavoriteItem>> =
        apiCallWithRetry(json) { api.favorites(limit, offset) }.map { env ->
            val items = env.data ?: emptyList()
            val meta = parsePageMeta(env.meta)
            MePage(
                items = items,
                total = meta.total,
                count = meta.count ?: items.size,
                limit = meta.limit,
                offset = meta.offset,
                hasMore = meta.hasMore,
                totalScope = meta.totalScope,
                asOf = meta.asOf,
            )
        }

    suspend fun removeFavorite(articleId: String): Result<FavoriteResponse> =
        apiCall(json) { api.removeFavorite(articleId) }.map { response ->
            // 204/空 data：写操作成功，但 removed 未知（null），调用方不得据此扣减总数
            response ?: FavoriteResponse(articleId = articleId, favorite = false, removed = null)
        }

    /**
     * WP9 批量删除收藏（POST /v1/me/favorites/batch-delete）。
     * 同 key 同 body 重放原响应；409/503 由调用方按 recovery 分类处理。
     * data 缺失视为失败（不猜测成功）；results 缺失由调用方按“未确认”处理。
     */
    suspend fun batchDeleteFavorites(
        articleIds: List<String>,
        idempotencyKey: String,
    ): Result<BatchDeleteResponse> =
        apiCall(json) { api.batchDeleteFavorites(BatchDeleteRequest(articleIds), idempotencyKey) }
            .requireData("服务端未返回批量删除结果")

    suspend fun history(limit: Int, offset: Int): Result<MePage<HistoryItem>> =
        apiCallWithRetry(json) { api.history(limit, offset) }.map { env ->
            val items = env.data ?: emptyList()
            val meta = parsePageMeta(env.meta)
            MePage(
                items = items,
                total = meta.total,
                count = meta.count ?: items.size,
                limit = meta.limit,
                offset = meta.offset,
                hasMore = meta.hasMore,
                totalScope = meta.totalScope,
                asOf = meta.asOf,
            )
        }

    /** 打开公告详情时静默记录浏览历史（失败不影响阅读）。 */
    suspend fun recordHistory(articleId: String): Result<Unit> =
        apiCall(json) { api.recordHistory(HistoryRequest(articleId)) }.map { }

    suspend fun clearHistory(): Result<Int> =
        // 204/空 data：清空已成功，返回 0 条（不把 null 当失败或解引用 NPE）
        apiCall(json) { api.clearHistory() }.map { it?.cleared ?: 0 }

    suspend fun preferences(): Result<Preferences> =
        apiCallRetry(json) { api.preferences() }
            .requireData("服务端未返回个性化设置")

    suspend fun savePreferences(
        industries: List<String>,
        pushEnabled: Boolean,
        digestTime: String,
    ): Result<Preferences> =
        // 写操作 204/空 data 视为保存成功，回退为本次提交的值
        apiCall(json) { api.savePreferences(PreferencesRequest(industries, pushEnabled, digestTime)) }
            .map { saved ->
                saved ?: Preferences(
                    industries = industries,
                    pushEnabled = pushEnabled,
                    digestTime = digestTime,
                )
            }

    suspend fun industries(): Result<List<IndustryDef>> =
        apiCallRetry(json) { api.industries() }.map { it ?: emptyList() }

    suspend fun notifications(limit: Int, unreadOnly: Boolean = false): Result<NotificationPage> =
        apiCallWithRetry(json, maxRetries = 0) { api.notifications(limit, unreadOnly) }.map { env ->
            val meta = env.meta
            NotificationPage(
                items = env.data ?: emptyList(),
                total = meta.intOr("total", 0),
                unread = meta.intOr("unread", 0),
            )
        }

    suspend fun markRead(notificationId: Long): Result<NotificationItem> =
        // 204/空 data：标已读写操作视为成功，回退为本地已读条目
        apiCall(json) { api.markNotificationRead(notificationId) }
            .map { it ?: NotificationItem(id = notificationId, read = true) }

    suspend fun markAllRead(): Result<ReadAllResponse> =
        // 204/空 data：全部已读写操作视为成功，回退默认计数
        apiCall(json) { api.markAllNotificationsRead() }.map { it ?: ReadAllResponse() }
}

private fun JsonObject?.intOr(key: String, def: Int): Int {
    val primitive = this?.get(key) as? JsonPrimitive ?: return def
    return if (primitive.isString) {
        primitive.content.toIntOrNull() ?: def
    } else {
        primitive.intOrNull ?: def
    }
}
