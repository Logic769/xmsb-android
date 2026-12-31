package com.xmsb.app.data.local

import android.content.Context
import android.content.SharedPreferences
import com.xmsb.app.data.model.User
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * 本地会话与设置（对齐 IT之家：SharedPreferences）。
 * 只存 token 与用户快照，不存密码/密钥；后面可叠一层 Keystore 加密。
 */
class Prefs(private val sp: SharedPreferences) {

    constructor(context: Context) : this(context.getSharedPreferences(NAME, Context.MODE_PRIVATE))

    var token: String?
        get() = sp.getString(KEY_TOKEN, null)
        set(value) {
            sp.edit().putString(KEY_TOKEN, value).apply()
        }

    private var userJson: String?
        get() = sp.getString(KEY_USER, null)
        set(value) {
            sp.edit().putString(KEY_USER, value).apply()
        }

    fun saveSession(token: String, user: User, json: Json) {
        sp.edit()
            .putString(KEY_TOKEN, token)
            .putString(KEY_USER, json.encodeToString(User.serializer(), user))
            .apply()
    }

    fun readUser(json: Json): User? {
        val raw = userJson ?: return null
        return runCatching { json.decodeFromString(User.serializer(), raw) }.getOrNull()
    }

    fun clearSession() {
        sp.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_USER)
            // 搜索历史属于用户作用域数据：显式退出 / 401 会话失效 / 切换账号时一并清理
            .remove(KEY_SEARCH_HISTORY)
            .remove(KEY_NOTIFY_LAST_UNREAD)
            .remove(KEY_NOTIFY_LAST_ID)
            .remove(KEY_NOTIFY_PERM_ASKED)
            .remove(KEY_PUSH_ENABLED)
            .remove(KEY_MAIN_TAB)
            .apply()
    }

    /** 更新本地用户快照（如改密后 must_change_password 置 false）。 */
    fun saveUser(user: User, json: Json) {
        if (token.isNullOrBlank()) return
        sp.edit().putString(KEY_USER, json.encodeToString(User.serializer(), user)).apply()
    }

    /** 后台通知轮询上次见到的未读数（WorkManager 用它与新未读数比较判断是否有新消息）。 */
    var notifyLastUnread: Int
        get() = sp.getInt(KEY_NOTIFY_LAST_UNREAD, 0)
        set(value) {
            sp.edit().putInt(KEY_NOTIFY_LAST_UNREAD, value.coerceAtLeast(0)).apply()
        }

    /**
     * 后台通知轮询基线：0 = 尚未建立基线；-1 = 已建立基线且当时没有任何通知；
     * >0 = 已见到的最大通知 id（首次建立基线不补发历史通知）。
     */
    var notifyLastId: Long
        get() = sp.getLong(KEY_NOTIFY_LAST_ID, 0L)
        set(value) {
            sp.edit().putLong(KEY_NOTIFY_LAST_ID, value.coerceAtLeast(-1L)).apply()
        }

    /** Android 13+ 通知权限是否已经弹过一次系统授权框（避免每次进主壳都弹）。 */
    var notifyPermissionAsked: Boolean
        get() = sp.getBoolean(KEY_NOTIFY_PERM_ASKED, false)
        set(value) {
            sp.edit().putBoolean(KEY_NOTIFY_PERM_ASKED, value).apply()
        }

    /** 本地镜像「消息推送」偏好（设置页读取/保存时同步），后台轮询据此决定是否发本地通知。 */
    var pushEnabled: Boolean
        get() = sp.getBoolean(KEY_PUSH_ENABLED, true)
        set(value) {
            sp.edit().putBoolean(KEY_PUSH_ENABLED, value).apply()
        }

    /** 手动静/深色模式：-1 跟随系统，0 浅色，1 深色（默认 -1）。 */
    var darkMode: Int
        get() = sp.getInt(KEY_DARK_MODE, -1).let { if (it == 0 || it == 1) it else -1 }
        set(value) {
            sp.edit().putInt(KEY_DARK_MODE, if (value == 0 || value == 1) value else -1).apply()
        }

    /** 首页频道本地记忆：0 最新 / 1 推荐 / 2 概览（默认 0）；用于进程重建/再次启动恢复上次频道。 */
    var homeTab: Int
        get() = sp.getInt(KEY_HOME_TAB, 0).coerceIn(0, 2)
        set(value) {
            sp.edit().putInt(KEY_HOME_TAB, value.coerceIn(0, 2)).apply()
        }

    /** 底部主 Tab 本地记忆：0 首页 / 1 分类 / 2 待办 / 3 我的（默认 0）；clearSession 时清除，重新登录回首页。 */
    var mainTab: Int
        get() = sp.getInt(KEY_MAIN_TAB, 0).coerceIn(0, 3)
        set(value) {
            sp.edit().putInt(KEY_MAIN_TAB, value.coerceIn(0, 3)).apply()
        }

    /** 搜索历史（最多 10 条，JSON 字符串数组；损坏/非数组时返回空）。 */
    fun readSearchHistory(json: Json): List<String> {
        val raw = sp.getString(KEY_SEARCH_HISTORY, null) ?: return emptyList()
        val list = runCatching {
            json.decodeFromString(ListSerializer(String.serializer()), raw)
        }.getOrNull() ?: return emptyList()
        return list.filter { it.isNotBlank() }.take(10)
    }

    fun writeSearchHistory(history: List<String>, json: Json) {
        val text = runCatching {
            json.encodeToString(ListSerializer(String.serializer()), history.take(10))
        }.getOrNull() ?: return
        sp.edit().putString(KEY_SEARCH_HISTORY, text).apply()
    }

    /** 清空本地搜索历史；clearSession() 也会移除，确保 401/切换账号不残留上一位用户数据。 */
    fun clearSearchHistory() {
        sp.edit().remove(KEY_SEARCH_HISTORY).apply()
    }

    private companion object {
        const val NAME = "xmsb_prefs"
        const val KEY_TOKEN = "auth.token"
        const val KEY_USER = "auth.user"
        const val KEY_SEARCH_HISTORY = "search.history"
        const val KEY_NOTIFY_LAST_UNREAD = "notify.last_unread"
        const val KEY_NOTIFY_LAST_ID = "notify.last_id"
        const val KEY_NOTIFY_PERM_ASKED = "notify.perm_asked"
        const val KEY_PUSH_ENABLED = "notify.push_enabled"
        const val KEY_DARK_MODE = "theme.dark_mode"
        const val KEY_HOME_TAB = "home.tab"
        const val KEY_MAIN_TAB = "main.tab"
    }
}
