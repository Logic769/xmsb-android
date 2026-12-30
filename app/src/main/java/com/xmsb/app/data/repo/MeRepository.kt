package com.xmsb.app.data.repo

import com.xmsb.app.data.model.FavoriteItem
import com.xmsb.app.data.model.HistoryItem
import com.xmsb.app.data.model.HistoryRequest
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.data.model.Preferences
import com.xmsb.app.data.model.PreferencesRequest
import com.xmsb.app.data.model.ReadAllResponse
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.remote.apiCall
import com.xmsb.app.data.remote.apiCallFull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

data class MePage<T>(
    val items: List<T>,
    val total: Int,
)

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
        apiCallFull(json) { api.favorites(limit, offset) }.map { env ->
            MePage(env.data ?: emptyList(), env.meta.intOr("total", 0))
        }

    suspend fun removeFavorite(articleId: String): Result<Unit> =
        apiCall(json) { api.removeFavorite(articleId) }.map { }

    suspend fun history(limit: Int, offset: Int): Result<MePage<HistoryItem>> =
        apiCallFull(json) { api.history(limit, offset) }.map { env ->
            MePage(env.data ?: emptyList(), env.meta.intOr("total", 0))
        }

    /** 打开公告详情时静默记录浏览历史（失败不影响阅读）。 */
    suspend fun recordHistory(articleId: String): Result<Unit> =
        apiCall(json) { api.recordHistory(HistoryRequest(articleId)) }.map { }

    suspend fun clearHistory(): Result<Int> =
        apiCall(json) { api.clearHistory() }.map { it.cleared }

    suspend fun preferences(): Result<Preferences> =
        apiCall(json) { api.preferences() }

    suspend fun savePreferences(
        industries: List<String>,
        pushEnabled: Boolean,
        digestTime: String,
    ): Result<Preferences> =
        apiCall(json) { api.savePreferences(PreferencesRequest(industries, pushEnabled, digestTime)) }

    suspend fun industries(): Result<List<IndustryDef>> =
        apiCall(json) { api.industries() }

    suspend fun notifications(limit: Int, unreadOnly: Boolean = false): Result<NotificationPage> =
        apiCallFull(json) { api.notifications(limit, unreadOnly) }.map { env ->
            val meta = env.meta
            NotificationPage(
                items = env.data ?: emptyList(),
                total = meta.intOr("total", 0),
                unread = meta.intOr("unread", 0),
            )
        }

    suspend fun markRead(notificationId: Long): Result<NotificationItem> =
        apiCall(json) { api.markNotificationRead(notificationId) }

    suspend fun markAllRead(): Result<ReadAllResponse> =
        apiCall(json) { api.markAllNotificationsRead() }
}

private fun JsonObject?.intOr(key: String, def: Int): Int {
    val primitive = this?.get(key) as? JsonPrimitive ?: return def
    return if (primitive.isString) {
        primitive.content.toIntOrNull() ?: def
    } else {
        primitive.intOrNull ?: def
    }
}
