package com.xmsb.app.ui.admin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.model.User
import com.xmsb.app.data.repo.AdminRepository
import com.xmsb.app.data.repo.AdminWriteResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

/** 账号管理的一次性事件（Channel.UNLIMITED 缓冲，停止时排队，恢复后交付一次）：Toast / 一次性临时密码 / 表单内错误 / 列表操作错误弹窗。 */
sealed class AdminUsersEvent {
    /** 列表操作（角色/状态/重置密码）成功：Toast（列表已由 VM 刷新）。 */
    data class Toast(val message: String) : AdminUsersEvent()
    /** 新增账号成功且服务端未返回临时密码（管理员自设了初始密码）：关闭表单并 Toast。 */
    data class Created(val message: String) : AdminUsersEvent()
    /** 一次性临时密码：新增（服务端生成）或重置密码后弹「临时密码（仅显示一次）」弹窗。 */
    data class TempPassword(
        val username: String,
        val password: String,
        val fromCreate: Boolean,
    ) : AdminUsersEvent()
    /** 新增账号表单失败：在 UserCreateSheet 内显示且不关闭。 */
    data class FormError(val message: String) : AdminUsersEvent()
    /** 列表操作失败：错误弹窗。 */
    data class ActionError(val message: String) : AdminUsersEvent()
    /** 401/403：保持权限/会话失效状态，关闭表单并提示，不把按钮恢复成可重试假象。 */
    data class AccessBlocked(val access: AdminAccess) : AdminUsersEvent()
}

/**
 * 账号管理 VM（M6 第二批）：
 * - q / role / status 先写入草稿，只有 applyFilters()（查询）才应用并回第 1 页；固定 limit=10；
 * - 查询 job 与写入 job 分离（mutationJobs + inFlight key 集合），刷新不会取消写入，同 key 防重复点击；
 * - 成功/失败/临时密码为一次性事件（Channel.UNLIMITED 缓冲，无丢失），写失败不写 state.error、不替换整个列表；
 * - selfUserId：当前登录管理员 id，用于禁止重置自己的密码（卡片隐藏 + VM 兜底拒绝）。
 */
class AdminUsersViewModel(
    private val repo: AdminRepository,
    val selfUserId: Int,
    private val scopeProvider: (() -> CoroutineScope)? = null,
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    data class UiState(
        val loading: Boolean = true,
        val error: String? = null,
        val items: List<User> = emptyList(),
        val total: Int = 0,
        val page: Int = 1,
        val draftQuery: String = "",
        val draftRole: String? = null,
        val draftStatus: String? = null,
        val appliedQuery: String = "",
        val appliedRole: String? = null,
        val appliedStatus: String? = null,
        val inFlight: Set<String> = emptySet(),
        val accessBlocked: AdminAccess = AdminAccess.NONE,
        /** 查询失败但保留旧列表：写操作必须先刷新成功对账。 */
        val stale: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** UNLIMITED 缓冲：界面 STOPPED 时不收集也不丢事件，恢复 STARTED 后按序交付一次。 */
    private val _events = Channel<AdminUsersEvent>(Channel.UNLIMITED)
    val events: Flow<AdminUsersEvent> = _events.receiveAsFlow()

    private var appliedQuery = ""
    private var appliedRole: String? = null
    private var appliedStatus: String? = null
    private var currentPage = 1
    private var seq = 0
    private var job: Job? = null
    private val mutationJobs = mutableMapOf<String, Job>()
    private val inFlight = mutableSetOf<String>()

    fun setDraftQuery(value: String) {
        _state.update { if (it.draftQuery == value) it else it.copy(draftQuery = value) }
    }

    fun setDraftRole(role: String?) {
        val safe = role?.takeIf { it == ROLE_ADMIN || it == ROLE_USER }
        _state.update { if (it.draftRole == safe) it else it.copy(draftRole = safe) }
    }

    fun setDraftStatus(status: String?) {
        val safe = status?.takeIf { it == STATUS_ACTIVE || it == STATUS_DISABLED }
        _state.update { if (it.draftStatus == safe) it else it.copy(draftStatus = safe) }
    }

    /** 查询：应用当前草稿并回到第 1 页。 */
    fun applyFilters() {
        if (_state.value.accessBlocked.blocked) return
        val st = _state.value
        appliedQuery = st.draftQuery.trim()
        appliedRole = st.draftRole
        appliedStatus = st.draftStatus
        currentPage = 1
        _state.update {
            it.copy(
                draftQuery = appliedQuery,
                appliedQuery = appliedQuery,
                appliedRole = appliedRole,
                appliedStatus = appliedStatus,
                page = 1,
            )
        }
        fetch()
    }

    /** 切 Tab 刷新当前已应用条件与页码。 */
    fun refresh() {
        fetch()
    }

    fun retry() {
        fetch()
    }

    fun previousPage() {
        if (_state.value.loading || currentPage <= 1) return
        currentPage -= 1
        _state.update { it.copy(page = currentPage) }
        fetch()
    }

    fun nextPage() {
        val st = _state.value
        if (st.loading) return
        val pages = totalPages(st.total)
        if (currentPage >= pages) return
        currentPage += 1
        _state.update { it.copy(page = currentPage) }
        fetch()
    }

    private fun fetch() {
        if (_state.value.accessBlocked.blocked) return
        val page = currentPage
        val offset = (page - 1) * PAGE_SIZE
        val currentSeq = ++seq
        job?.cancel()
        _state.update { it.copy(loading = true, error = null, page = page) }
        job = scope().launch {
            val result = repo.users(
                q = appliedQuery.takeIf { it.isNotBlank() },
                role = appliedRole,
                status = appliedStatus,
                limit = PAGE_SIZE,
                offset = offset,
            )
            if (currentSeq != seq) return@launch
            result.fold(
                onSuccess = { pg ->
                    val pages = totalPages(pg.total)
                    if (page > pages) {
                        // 数据被删除/筛选后总量变小：夹回最后一页再取一次，避免停在越界空页。
                        currentPage = pages
                        _state.update { it.copy(page = currentPage) }
                        fetch()
                    } else {
                        _state.update {
                            it.copy(
                                loading = false,
                                error = null,
                                items = pg.items,
                                total = pg.total,
                                page = page,
                                stale = false,
                            )
                        }
                    }
                },
                onFailure = { e ->
                    when (val failure = e.toAdminFailure("加载账号失败")) {
                        is AdminFailure.Message -> _state.update {
                            it.copy(loading = false, error = failure.text, stale = true)
                        }
                        else -> {
                            val access = failure.toAdminAccess()
                            _state.update { it.copy(loading = false, error = null, accessBlocked = access, stale = false) }
                            _events.trySend(AdminUsersEvent.AccessBlocked(access))
                        }
                    }
                },
            )
        }
    }

    // ---- M6 第二批：写入（与查询 job 分离） ----

    /** 统一写入条件：!loading && !stale && !accessBlocked.blocked；401/403 文案优先。 */
    private fun writeBlockedMessage(): String? {
        val st = _state.value
        return when {
            st.accessBlocked.blocked -> st.accessBlocked.message()
            st.loading || st.stale -> STALE_WRITE_MESSAGE
            else -> null
        }
    }

    /** 行内写操作拦截：权限态保持静默（由 AccessBlocked 事件统一处理），loading/stale 弹旧数据提示。 */
    private fun rejectRowWrite(): Boolean {
        val st = _state.value
        if (st.accessBlocked.blocked) return true
        if (st.loading || st.stale) {
            _events.trySend(AdminUsersEvent.ActionError(STALE_WRITE_MESSAGE))
            return true
        }
        return false
    }

    /** 角色切换：PATCH {role}；角色未变化直接忽略。 */
    fun changeRole(user: User, role: String) {
        if (rejectRowWrite()) return
        val target = role.trim().lowercase(Locale.ROOT)
        if (target != ROLE_ADMIN && target != ROLE_USER) return
        if (target == user.role.trim().lowercase(Locale.ROOT)) return
        val key = roleKey(user.id)
        if (key in inFlight) return
        launchMutation(key) {
            val result = repo.updateUserRole(user.id, target)
            deliver(
                result = result,
                onSuccess = {
                    refresh()
                    _events.trySend(
                        AdminUsersEvent.Toast("已更新 ${userLabel(user)} 的角色为${AdminText.roleLabel(target)}"),
                    )
                },
                onFailure = { message -> _events.trySend(AdminUsersEvent.ActionError(message)) },
            )
        }
    }

    /** 启用/禁用：PATCH {status}（active <-> disabled）。 */
    fun toggleStatus(user: User) {
        if (rejectRowWrite()) return
        val active = user.status.trim().lowercase(Locale.ROOT) == STATUS_ACTIVE
        val target = if (active) STATUS_DISABLED else STATUS_ACTIVE
        val key = statusKey(user.id)
        if (key in inFlight) return
        launchMutation(key) {
            val result = repo.updateUserStatus(user.id, target)
            deliver(
                result = result,
                onSuccess = {
                    refresh()
                    _events.trySend(
                        AdminUsersEvent.Toast(
                            if (target == STATUS_ACTIVE) "已启用账号 ${userLabel(user)}" else "已禁用账号 ${userLabel(user)}",
                        ),
                    )
                },
                onFailure = { message -> _events.trySend(AdminUsersEvent.ActionError(message)) },
            )
        }
    }

    /** 重置密码：禁止重置当前登录管理员自己；成功后刷新、Toast，并把一次性临时密码作为事件交给 UI。 */
    fun resetPassword(user: User) {
        if (rejectRowWrite()) return
        if (user.id == selfUserId) {
            _events.trySend(AdminUsersEvent.ActionError("不能重置当前登录账号的密码"))
            return
        }
        val key = resetKey(user.id)
        if (key in inFlight) return
        launchMutation(key) {
            val result = repo.resetPassword(user.id)
            deliver(
                result = result,
                onSuccess = { response ->
                    refresh()
                    _events.trySend(AdminUsersEvent.Toast("已重置账号 ${userLabel(user)} 的密码"))
                    val temp = response.temporaryPassword
                    if (temp.isNotEmpty()) {
                        _events.trySend(
                            AdminUsersEvent.TempPassword(
                                username = userLabel(user),
                                password = temp,
                                fromCreate = false,
                            ),
                        )
                    }
                },
                onFailure = { message -> _events.trySend(AdminUsersEvent.ActionError(message)) },
            )
        }
    }

    /**
     * 提交新增账号表单。
     * @return 校验失败文案（同步返回，由表单显示且不关闭）；null 表示校验通过、写入已发起（结果走 events）。
     */
    internal fun submitCreateUser(form: AdminUserForm): String? {
        writeBlockedMessage()?.let { return it }
        val check = AdminWriteRules.checkUser(form)
        if (check is UserFormCheck.Invalid) return check.message
        val value = (check as UserFormCheck.Valid).value
        if (KEY_CREATE in inFlight) return null
        launchMutation(KEY_CREATE) {
            val result = repo.createUser(
                username = value.username,
                displayName = value.displayName,
                department = value.department,
                role = value.role,
                password = value.password.ifEmpty { null },
            )
            deliver(
                result = result,
                onSuccess = { created ->
                    refresh()
                    val temp = created.temporaryPassword
                    if (temp.isNullOrEmpty()) {
                        _events.trySend(
                            AdminUsersEvent.Created("账号已创建；新账号可能在后页，可搜索用户名查看"),
                        )
                    } else {
                        _events.trySend(
                            AdminUsersEvent.TempPassword(
                                username = created.username.ifBlank { value.username },
                                password = temp,
                                fromCreate = true,
                            ),
                        )
                    }
                },
                onFailure = { message -> _events.trySend(AdminUsersEvent.FormError(message)) },
            )
        }
        return null
    }

    /** AdminWriteResult 统一分发：403/401 已由仓库层 toAdminFailure 走总线路由，这里只处理可展示文案。 */
    private fun <T> deliver(
        result: AdminWriteResult<T>,
        onSuccess: (T) -> Unit,
        onFailure: (String) -> Unit,
    ) {
        when (result) {
            is AdminWriteResult.Success -> onSuccess(result.value)
            is AdminWriteResult.Failure -> when (val failure = result.failure) {
                is AdminFailure.Message -> onFailure(failure.text)
                AdminFailure.Forbidden, AdminFailure.Unauthorized -> {
                    val access = failure.toAdminAccess()
                    _state.update { it.copy(accessBlocked = access) }
                    _events.trySend(AdminUsersEvent.AccessBlocked(access))
                }
            }
        }
    }

    /** 写入任务：独立于查询 job；按 key 防重复点击；不同 key 可并行。 */
    private fun launchMutation(key: String, block: suspend () -> Unit) {
        if (key in inFlight) return
        inFlight.add(key)
        syncInFlight()
        val mutation = scope().launch(start = CoroutineStart.LAZY) {
            try {
                block()
            } finally {
                inFlight.remove(key)
                mutationJobs.remove(key)
                syncInFlight()
            }
        }
        // 先登记 map 再 start：即使注入的立即调度器同步执行完 finally 清表，也不会被写回已完成 Job
        mutationJobs[key] = mutation
        mutation.start()
    }

    private fun syncInFlight() {
        _state.update { it.copy(inFlight = inFlight.toSet()) }
    }

    private fun userLabel(user: User): String =
        user.username.ifBlank { if (user.id != 0) "ID ${user.id}" else "该账号" }

    override fun onCleared() {
        job?.cancel()
        job = null
        mutationJobs.values.forEach { it.cancel() }
        mutationJobs.clear()
        inFlight.clear()
        super.onCleared()
    }

    companion object {
        const val STALE_WRITE_MESSAGE = "当前显示的是旧数据，请先刷新成功后再操作"
        const val PAGE_SIZE = 10
        const val ROLE_ADMIN = "admin"
        const val ROLE_USER = "user"
        const val STATUS_ACTIVE = "active"
        const val STATUS_DISABLED = "disabled"

        const val KEY_CREATE = "user:create"
        fun roleKey(userId: Int): String = "user:role:$userId"
        fun statusKey(userId: Int): String = "user:status:$userId"
        fun resetKey(userId: Int): String = "user:reset:$userId"

        fun totalPages(total: Int): Int = if (total <= 0) 1 else (total + PAGE_SIZE - 1) / PAGE_SIZE

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                AdminUsersViewModel(
                    repo = container.adminRepository,
                    selfUserId = container.authRepository.currentUser()?.id ?: -1,
                )
            }
        }
    }
}
