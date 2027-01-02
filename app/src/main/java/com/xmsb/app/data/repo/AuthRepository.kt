package com.xmsb.app.data.repo

import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.ChangePasswordRequest
import com.xmsb.app.data.model.LoginRequest
import com.xmsb.app.data.model.User
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.remote.AuthSession
import com.xmsb.app.data.remote.apiCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

class AuthRepository(
    private val api: ApiService,
    private val prefs: Prefs,
    private val json: Json,
) {

    /** 后台撤销旧 token 的进程级 scope；不阻塞登出 UI，失败静默（离线语义） */
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 所有会话读写（token/user/epoch）都在此锁内串行，避免 401 与登录/登出交错 */
    private val sessionLock = Any()
    /** 会话代数：登录、登出、清会话、401 失效时递增 */
    private var sessionEpoch = 0L
    /** 用户快照版本：仅 updateCachedUser 递增，用于丢弃改密后迟到的 /me 旧快照 */
    private var userRevision = 0L

    private data class ResumeGuard(val token: String?, val sessionEpoch: Long, val userRevision: Long)

    private companion object {
        /** 客户端专用：请求期间会话已更换，可安全重试；不映射为服务端 401/403。 */
        const val CODE_SESSION_CHANGED = 40903
    }

    val isLoggedIn: Boolean get() = !prefs.token.isNullOrBlank()

    fun currentUser(): User? = prefs.readUser(json)

    /** 供网络拦截器原子读取 token 与当前会话代数。 */
    fun sessionSnapshot(): AuthSession = synchronized(sessionLock) {
        AuthSession(prefs.token, sessionEpoch)
    }

    private fun clearSessionIfCurrent(token: String, epoch: Long): Boolean = synchronized(sessionLock) {
        if (prefs.token == token && sessionEpoch == epoch) {
            sessionEpoch++
            prefs.clearSession()
            true
        } else {
            false
        }
    }

    /** 401 回调：仅当仍是同一 token 且会话代数未变时才清会话并返回 true。 */
    fun invalidateSession(token: String, epoch: Long): Boolean = clearSessionIfCurrent(token, epoch)

    /** 用本地 token 调 /v1/auth/me 校验会话并刷新用户快照；401 自动清会话。 */
    suspend fun resumeSession(): Result<User> {
        val guard = synchronized(sessionLock) {
            ResumeGuard(prefs.token, sessionEpoch, userRevision)
        }
        val token = guard.token.orEmpty()
        if (token.isBlank()) return Result.failure(ApiException(BizCode.UNAUTHORIZED, "未登录"))
        val result = apiCall(json) { api.me() }
        val fetched = result.getOrNull()
        if (fetched != null) {
            var sessionChanged = false
            var storageFailed = false
            var effective: User = fetched
            synchronized(sessionLock) {
                if (prefs.token != token || sessionEpoch != guard.sessionEpoch) {
                    sessionChanged = true
                } else if (userRevision == guard.userRevision) {
                    if (!prefs.saveSession(token, fetched, json)) {
                        // saveSession 已清理会话；不能返回 success 让界面误以为仍登录
                        storageFailed = true
                    }
                } else {
                    // 改密等已更新本地用户快照：丢弃迟到的旧 /me 用户，返回较新的本地快照
                    effective = prefs.readUser(json) ?: fetched
                }
            }
            return when {
                storageFailed -> Result.failure(
                    ApiException(BizCode.SERVER_ERROR, "设备安全存储初始化失败，请重新登录"),
                )
                sessionChanged -> // 客户端专用可重试码：不代表 401/403，管理台留在门禁页重试
                    Result.failure(ApiException(CODE_SESSION_CHANGED, "会话已更新，请重试"))
                else -> Result.success(effective)
            }
        }
        if (result.isSuccess) {
            // code=0 但 data:null（204/空响应）：没有可信用户，按未登录/会话失效处理并清理当前会话
            clearSessionIfCurrent(token, guard.sessionEpoch)
            return Result.failure(
                ApiException(BizCode.UNAUTHORIZED, "登录状态已失效，请重新登录"),
            )
        }
        val e = result.exceptionOrNull()
        if (e is ApiException && (e.code == BizCode.UNAUTHORIZED || e.httpStatus == 401)) {
            clearSessionIfCurrent(token, guard.sessionEpoch)
        }
        return Result.failure(e ?: ApiException(BizCode.SERVER_ERROR, "会话校验失败"))
    }

    suspend fun login(username: String, password: String): Result<User> {
        val result = apiCall(json) { api.login(LoginRequest(username.trim(), password)) }
        val resp = result.getOrNull()
        if (resp == null) {
            // code=0 但 data:null（204/空响应）或原请求失败：按登录失败处理，不写任何会话
            return Result.failure(
                result.exceptionOrNull() ?: ApiException(BizCode.SERVER_ERROR, "登录响应缺少会话信息"),
            )
        }
        if (resp.token.isBlank() || resp.user.username.isBlank()) {
            // 缺少 token 或用户快照：不能建立半截会话，按未通过认证/失败处理
            return Result.failure(ApiException(BizCode.UNAUTHORIZED, "登录响应缺少会话信息"))
        }
        val saved = synchronized(sessionLock) {
            sessionEpoch++
            // 新会话不复用上一位用户的设备级搜索历史（含未走 logout 的异常残留）
            prefs.clearSearchHistory()
            // saveSession 失败时会完整清理会话（不残留明文/token/user）
            prefs.saveSession(resp.token, resp.user, json)
        }
        if (!saved) {
            return Result.failure(
                ApiException(BizCode.SERVER_ERROR, "设备安全存储初始化失败，请重试登录"),
            )
        }
        return Result.success(resp.user)
    }

    /** 登出：本地立即清理，旧 token 在后台尽力撤销（离线时不阻塞 UI）。 */
    suspend fun logout(): Result<Unit> {
        val token = synchronized(sessionLock) {
            val old = prefs.token
            sessionEpoch++
            prefs.clearSession()
            old
        }
        if (!token.isNullOrBlank()) {
            cleanupScope.launch {
                runCatching { apiCall(json) { api.logout("Bearer $token") } }
            }
        }
        return Result.success(Unit)
    }

    suspend fun changePassword(current: String, new: String): Result<Unit> =
        apiCall(json) { api.changePassword(ChangePasswordRequest(current, new)) }.map { }

    fun clearSession() {
        synchronized(sessionLock) {
            sessionEpoch++
            prefs.clearSession()
        }
    }

    /** 改密成功后同步本地用户快照（后端会清 must_change_password）。 */
    fun updateCachedUser(user: User) {
        synchronized(sessionLock) {
            // 先自增 userRevision 再写快照：并发 /me 的迟到响应会因 revision 不匹配被丢弃
            userRevision++
            prefs.saveUser(user, json)
        }
    }
}
