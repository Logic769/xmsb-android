package com.xmsb.app.data.local

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.xmsb.app.data.model.User
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * 本地会话与设置（对齐 IT之家：SharedPreferences）。
 * 只存 token 与用户快照，不存密码/密钥。
 *
 * Token 安全存储（ISSUE-04）：
 * - 生产构造 [Prefs]`(context)` 固定注入 [KeystoreTokenCipher]；`auth.token` 落盘为 `enc:v1:` 密文，不存明文。
 * - 读取到旧版明文 token 时返回原文并同步加密回写迁移；加密或 commit 失败 fail-closed：
 *   不返回/不保留明文，完整清理会话。
 * - 密文损坏/密钥明确永久失效时读取返回 null 并完整清理会话；
 *   瞬态解密异常（[TokenCipherException]）返回 null 但保留密文与 user，等待下次读取重试。
 * - 新写入加密失败同样 fail-closed：绝不落明文，完整清理会话。
 * - 会话读写/迁移/清理由同一把 [lock] 串行化，避免并发覆盖或清理误删新会话。
 * - [Prefs]`(sp)` / [Prefs]`(sp, cipher)` 仅用于 JVM 单测注入，生产代码不得调用。
 */
class Prefs internal constructor(
    private val sp: SharedPreferences,
    private val cipher: TokenCipher,
) {
    /** 覆盖完整 token 读取-迁移-清理-写入事务以及会话/user 读写，避免并发竞态。 */
    private val lock = Any()

    /** 兼容既有 JVM 单测（不触碰 Android Keystore）；仅测试使用，生产路径必须走 [Prefs]`(context)`。 */
    @VisibleForTesting
    internal constructor(sp: SharedPreferences) : this(sp, PlaintextTestTokenCipher)

    /** 生产构造：token 始终经 Android Keystore 加密后落盘。 */
    constructor(context: Context) : this(
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE),
        KeystoreTokenCipher(context.applicationContext ?: context),
    )

    var token: String?
        get() = synchronized(lock) { readTokenLocked() }
        set(value) = synchronized(lock) {
            if (value == null) {
                sp.edit().remove(KEY_TOKEN).apply()
                return@synchronized
            }
            val encrypted = encryptForStorage(value)
            if (encrypted == null) {
                // 新写入加密失败：fail-closed，绝不落明文且完整清理会话
                clearSessionLocked()
                return@synchronized
            }
            sp.edit().putString(KEY_TOKEN, encrypted).apply()
        }

    /**
     * 保存会话：加密失败或落盘 commit 失败时返回 false 并完整清理会话（绝不落明文）。
     * 成功时用 commit() 同步落盘，确保调用方收到 true 后会话已持久化。
     */
    fun saveSession(token: String, user: User, json: Json): Boolean = synchronized(lock) {
        val encrypted = encryptForStorage(token)
        if (encrypted == null) {
            // 加密不可用：不写明文、不写半个会话，并完整清理旧会话
            clearSessionLocked()
            return@synchronized false
        }
        val saved = sp.edit()
            .putString(KEY_TOKEN, encrypted)
            .putString(KEY_USER, json.encodeToString(User.serializer(), user))
            .commit()
        if (!saved) {
            // commit 失败（真实 SharedPreferences 可能已先更新内存）：清理，避免半截/明文残留
            clearSessionLocked()
            return@synchronized false
        }
        true
    }

    private fun readTokenLocked(): String? {
        val raw = sp.getString(KEY_TOKEN, null) ?: return null
        if (!TokenCipherFormat.isEncrypted(raw)) {
            // 旧版明文 token：fail-closed 迁移。加密失败或 commit 失败都不能继续保留/返回明文。
            // 注意真实 SharedPreferences.commit 会先更新内存再写盘，返回 false 时内存可能已是密文，
            // 因此失败后统一走完整 clearSession 清理，避免残留任何形态的凭据。
            val encrypted = encryptForStorage(raw)
            if (encrypted == null) {
                logTokenError("旧版明文 token 加密失败，fail-closed 清理会话")
                clearSessionLocked()
                return null
            }
            if (!sp.edit().putString(KEY_TOKEN, encrypted).commit()) {
                logTokenError("token 密文回写失败，fail-closed 清理会话")
                clearSessionLocked()
                return null
            }
            return raw
        }
        val plain = try {
            cipher.decrypt(raw)
        } catch (e: TokenCipherException) {
            // 瞬态/系统错误：保留密文与 user，返回 null，下次读取重试
            logTokenError("token 解密暂时失败，保留密文等待重试", e)
            return null
        }
        if (plain == null) {
            // 密文损坏/密钥明确永久失效：完整清理会话与用户域数据
            logTokenError("token 密文损坏或密钥永久失效，清理会话")
            clearSessionLocked()
            return null
        }
        return plain
    }

    /** 加密并确保返回值带版本前缀；失败返回 null（调用方不得回退明文）。 */
    private fun encryptForStorage(plaintext: String): String? {
        return try {
            val encrypted = cipher.encrypt(plaintext)
            if (!TokenCipherFormat.isEncrypted(encrypted)) {
                logTokenError("token 加密结果缺少版本前缀，拒绝写入")
                null
            } else {
                encrypted
            }
        } catch (e: TokenCipherException) {
            logTokenError("token 加密失败", e)
            null
        }
    }

    private fun logTokenError(message: String, error: Throwable? = null) {
        // 纯 JVM 单测里 android.util.Log 未实现（会抛 not mocked）；日志只做尽力输出，不影响主流程。
        runCatching { Log.w(TAG, message, error) }
    }

    fun readUser(json: Json): User? = synchronized(lock) {
        val raw = sp.getString(KEY_USER, null) ?: return@synchronized null
        runCatching { json.decodeFromString(User.serializer(), raw) }.getOrNull()
    }

    fun clearSession() = synchronized(lock) { clearSessionLocked() }

    private fun clearSessionLocked() {
        sp.edit()
            .remove(KEY_TOKEN)
            .remove(KEY_USER)
            // 搜索历史属于用户作用域数据：显式退出 / 会话失效 / 清理损坏会话时一并清理
            .remove(KEY_SEARCH_HISTORY)
            .remove(KEY_NOTIFY_LAST_UNREAD)
            .remove(KEY_NOTIFY_LAST_ID)
            .remove(KEY_NOTIFY_PERM_ASKED)
            .remove(KEY_PUSH_ENABLED)
            .remove(KEY_MAIN_TAB)
            .apply()
    }

    /** 更新本地用户快照（如改密后 must_change_password 置 false）。 */
    fun saveUser(user: User, json: Json) = synchronized(lock) {
        if (readTokenLocked().isNullOrBlank()) return@synchronized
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
        const val TAG = "Prefs"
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

/**
 * 仅供 [Prefs] 旧单测兼容构造使用：只用前缀标记“已包装”，不提供真实机密性。
 * 生产路径 [Prefs]`(context)` 始终使用 [KeystoreTokenCipher]；切勿在应用代码中注入本对象。
 */
private object PlaintextTestTokenCipher : TokenCipher {
    override fun encrypt(plaintext: String): String = TokenCipherFormat.PREFIX + plaintext

    override fun decrypt(ciphertext: String): String? =
        if (TokenCipherFormat.isEncrypted(ciphertext)) ciphertext.removePrefix(TokenCipherFormat.PREFIX) else null
}
