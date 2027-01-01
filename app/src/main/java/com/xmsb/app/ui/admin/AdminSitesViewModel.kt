package com.xmsb.app.ui.admin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.model.AdminSite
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

/** 站点管理的一次性事件（Channel.UNLIMITED 缓冲，停止时排队，恢复后交付一次）：成功 Toast / 表单内错误 / 列表操作错误弹窗。 */
sealed class AdminSitesEvent {
    /** 新增/编辑保存成功：关闭表单并 Toast（列表已由 VM 刷新）。 */
    data class Saved(val message: String) : AdminSitesEvent()
    /** 启停/删除成功：Toast（列表已由 VM 刷新）。 */
    data class Completed(val message: String) : AdminSitesEvent()
    /** 表单保存失败：在 SiteEditSheet 内显示且不关闭；表单已关时由 Fragment 回退成错误弹窗。 */
    data class FormError(val message: String) : AdminSitesEvent()
    /** 启停/删除失败：错误弹窗。 */
    data class ActionError(val message: String) : AdminSitesEvent()
    /** 401/403：保持权限/会话失效状态，关闭表单并提示，不把按钮恢复成可重试假象。 */
    data class AccessBlocked(val access: AdminAccess) : AdminSitesEvent()
}

/**
 * 站点管理 VM（M6 第二批）：
 * - 查询：refresh() 用独立 job + seq，切 Tab / 写入成功后刷新；
 * - 写入：与查询 job 分离（mutationJobs + inFlight key 集合），刷新不会取消写入，同 key 防重复点击；
 * - 成功/失败为一次性事件（Channel.UNLIMITED 缓冲，无丢失），写失败不写 state.error、不替换整个列表。
 */
class AdminSitesViewModel(
    private val repo: AdminRepository,
    private val scopeProvider: (() -> CoroutineScope)? = null,
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    data class UiState(
        val loading: Boolean = true,
        val error: String? = null,
        val sites: List<AdminSite> = emptyList(),
        val total: Int = 0,
        val inFlight: Set<String> = emptySet(),
        val accessBlocked: AdminAccess = AdminAccess.NONE,
        /** 刷新失败但保留旧列表：写操作必须先刷新成功对账，避免对旧数据误写。 */
        val stale: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** UNLIMITED 缓冲：界面 STOPPED 时不收集也不丢事件，恢复 STARTED 后按序交付一次。 */
    private val _events = Channel<AdminSitesEvent>(Channel.UNLIMITED)
    val events: Flow<AdminSitesEvent> = _events.receiveAsFlow()

    private var seq = 0
    private var job: Job? = null
    private val mutationJobs = mutableMapOf<String, Job>()
    private val inFlight = mutableSetOf<String>()

    /** 查询刷新（只取消上一次查询 job，不触碰写入任务）。 */
    fun refresh() {
        if (_state.value.accessBlocked.blocked) return
        val currentSeq = ++seq
        job?.cancel()
        _state.update { it.copy(loading = true, error = null) }
        job = scope().launch {
            val result = repo.sites()
            if (currentSeq != seq) return@launch
            result.fold(
                onSuccess = { page ->
                    _state.update {
                        it.copy(
                            loading = false,
                            error = null,
                            sites = page.items,
                            total = page.total,
                            stale = false,
                        )
                    }
                },
                onFailure = { e ->
                    when (val failure = e.toAdminFailure("加载站点失败")) {
                        is AdminFailure.Message -> _state.update {
                            it.copy(loading = false, error = failure.text, stale = true)
                        }
                        else -> {
                            val access = failure.toAdminAccess()
                            _state.update { it.copy(loading = false, error = null, accessBlocked = access, stale = false) }
                            _events.trySend(AdminSitesEvent.AccessBlocked(access))
                        }
                    }
                },
            )
        }
    }

    /**
     * 提交站点表单（新增/编辑）。
     * @return 校验失败文案（同步返回，由表单显示且不关闭）；null 表示校验通过、写入已发起（成功/失败走 events）。
     */
    internal fun submitSite(form: AdminSiteForm, editing: AdminSite?): String? {
        writeBlockedMessage()?.let { return it }
        val check = AdminWriteRules.checkSite(form, editing)
        if (check is SiteFormCheck.Invalid) return check.message
        val value = (check as SiteFormCheck.Valid).value
        val key = if (editing == null) KEY_CREATE else saveKey(editing.name)
        if (key in inFlight) return null
        launchMutation(key) {
            val result = if (editing == null) {
                repo.createSite(
                    name = value.name,
                    listUrl = value.listUrl,
                    category = value.category,
                    region = value.region,
                    timezone = value.timezone,
                    render = value.render,
                    enabled = value.enabled,
                    itemXpath = value.itemXpath,
                    titleXpath = value.titleXpath,
                    urlXpath = value.urlXpath,
                    dateXpath = value.dateXpath,
                )
            } else {
                repo.updateSite(
                    name = editing.name,
                    hasApi = editing.hasApi,
                    listUrl = value.listUrl,
                    category = value.category,
                    region = value.region,
                    timezone = value.timezone,
                    render = value.render,
                    enabled = value.enabled,
                    itemXpath = value.itemXpath,
                    titleXpath = value.titleXpath,
                    urlXpath = value.urlXpath,
                    dateXpath = value.dateXpath,
                )
            }
            deliver(
                result = result,
                onSuccess = {
                    refresh()
                    _events.trySend(AdminSitesEvent.Saved(if (editing == null) "站点已新增" else "站点已保存"))
                },
                onFailure = { message -> _events.trySend(AdminSitesEvent.FormError(message)) },
            )
        }
        return null
    }

    /** 启停：直接 PATCH {enabled: !enabled}（只带 enabled，不带其他字段）。 */
    fun toggleSite(site: AdminSite) {
        if (rejectRowWrite()) return
        val key = toggleKey(site.name)
        if (key in inFlight) return
        val target = !site.enabled
        launchMutation(key) {
            val result = repo.setSiteEnabled(site.name, target)
            deliver(
                result = result,
                onSuccess = {
                    refresh()
                    _events.trySend(
                        AdminSitesEvent.Completed(
                            if (target) "已启用站点「${site.name}」" else "已停用站点「${site.name}」",
                        ),
                    )
                },
                onFailure = { message -> _events.trySend(AdminSitesEvent.ActionError(message)) },
            )
        }
    }

    /** 删除站点（确认弹窗在 Fragment；这里只负责请求、刷新与事件）。 */
    fun deleteSite(site: AdminSite) {
        if (rejectRowWrite()) return
        val key = deleteKey(site.name)
        if (key in inFlight) return
        launchMutation(key) {
            val result = repo.deleteSite(site.name)
            deliver(
                result = result,
                onSuccess = {
                    refresh()
                    _events.trySend(AdminSitesEvent.Completed("已删除站点「${site.name}」"))
                },
                onFailure = { message -> _events.trySend(AdminSitesEvent.ActionError(message)) },
            )
        }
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
                    _events.trySend(AdminSitesEvent.AccessBlocked(access))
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
            _events.trySend(AdminSitesEvent.ActionError(STALE_WRITE_MESSAGE))
            return true
        }
        return false
    }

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
        const val KEY_CREATE = "site:create"
        fun saveKey(name: String): String = "site:save:$name"
        fun toggleKey(name: String): String = "site:toggle:$name"
        fun deleteKey(name: String): String = "site:delete:$name"

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { AdminSitesViewModel(container.adminRepository) }
        }
    }
}
