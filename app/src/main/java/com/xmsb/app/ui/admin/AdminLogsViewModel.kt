package com.xmsb.app.ui.admin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.model.OperationLog
import com.xmsb.app.data.repo.AdminRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 操作日志 VM（只读）：
 * - action / username / date_from / date_to 为草稿，仅 applyFilters() 应用并回第 1 页；
 * - 起止日期倒置（yyyy-MM-dd 字典序 from > to）在本地直接拦截，不发请求；
 * - 固定 limit=20，分页按 offset 计算；总数回退时自动夹回最后一页。
 */
class AdminLogsViewModel(private val repo: AdminRepository) : ViewModel() {

    data class UiState(
        val loading: Boolean = true,
        val error: String? = null,
        val items: List<OperationLog> = emptyList(),
        val total: Int = 0,
        val page: Int = 1,
        val draftAction: String? = null,
        val draftUsername: String = "",
        val draftDateFrom: String = "",
        val draftDateTo: String = "",
        val appliedAction: String? = null,
        val appliedUsername: String = "",
        val appliedDateFrom: String = "",
        val appliedDateTo: String = "",
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var appliedAction: String? = null
    private var appliedUsername = ""
    private var appliedDateFrom = ""
    private var appliedDateTo = ""
    private var currentPage = 1
    private var seq = 0
    private var job: Job? = null

    fun setDraftAction(action: String?) {
        val safe = action?.takeIf { key -> AdminText.ACTIONS.any { it.first == key } }
        _state.update { if (it.draftAction == safe) it else it.copy(draftAction = safe) }
    }

    fun setDraftUsername(value: String) {
        _state.update { if (it.draftUsername == value) it else it.copy(draftUsername = value) }
    }

    fun setDraftDateFrom(value: String) {
        _state.update { if (it.draftDateFrom == value) it else it.copy(draftDateFrom = value) }
    }

    fun setDraftDateTo(value: String) {
        _state.update { if (it.draftDateTo == value) it else it.copy(draftDateTo = value) }
    }

    /** 查询：草稿合法才应用并回第 1 页；起止倒置返回 false 且不发请求。 */
    fun applyFilters(): Boolean {
        val st = _state.value
        val from = st.draftDateFrom.trim()
        val to = st.draftDateTo.trim()
        if (from.isNotEmpty() && to.isNotEmpty() && from > to) return false
        appliedAction = st.draftAction
        appliedUsername = st.draftUsername.trim()
        appliedDateFrom = from
        appliedDateTo = to
        currentPage = 1
        _state.update {
            it.copy(
                draftUsername = appliedUsername,
                draftDateFrom = from,
                draftDateTo = to,
                appliedAction = appliedAction,
                appliedUsername = appliedUsername,
                appliedDateFrom = from,
                appliedDateTo = to,
                page = 1,
            )
        }
        fetch()
        return true
    }

    /** 重置：清空草稿与已应用条件，回第 1 页并立即请求无筛选数据。 */
    fun resetFilters() {
        appliedAction = null
        appliedUsername = ""
        appliedDateFrom = ""
        appliedDateTo = ""
        currentPage = 1
        _state.update {
            it.copy(
                draftAction = null,
                draftUsername = "",
                draftDateFrom = "",
                draftDateTo = "",
                appliedAction = null,
                appliedUsername = "",
                appliedDateFrom = "",
                appliedDateTo = "",
                page = 1,
            )
        }
        fetch()
    }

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
        val page = currentPage
        val offset = (page - 1) * PAGE_SIZE
        val currentSeq = ++seq
        job?.cancel()
        _state.update { it.copy(loading = true, error = null, page = page) }
        job = viewModelScope.launch {
            val result = repo.operationLogs(
                action = appliedAction,
                username = appliedUsername.takeIf { it.isNotBlank() },
                dateFrom = appliedDateFrom.takeIf { it.isNotBlank() },
                dateTo = appliedDateTo.takeIf { it.isNotBlank() },
                limit = PAGE_SIZE,
                offset = offset,
            )
            if (currentSeq != seq) return@launch
            result.fold(
                onSuccess = { pg ->
                    val pages = totalPages(pg.total)
                    if (page > pages) {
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
                            )
                        }
                    }
                },
                onFailure = { e ->
                    when (val failure = e.toAdminFailure("加载操作日志失败")) {
                        is AdminFailure.Message -> _state.update { it.copy(loading = false, error = failure.text) }
                        else -> _state.update { it.copy(loading = true, error = null) }
                    }
                },
            )
        }
    }

    override fun onCleared() {
        job?.cancel()
        job = null
        super.onCleared()
    }

    companion object {
        const val PAGE_SIZE = 20

        fun totalPages(total: Int): Int = if (total <= 0) 1 else (total + PAGE_SIZE - 1) / PAGE_SIZE

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { AdminLogsViewModel(container.adminRepository) }
        }
    }
}
