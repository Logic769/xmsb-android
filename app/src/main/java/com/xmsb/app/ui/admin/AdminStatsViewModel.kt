package com.xmsb.app.ui.admin

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.model.AdminStats
import com.xmsb.app.data.repo.AdminRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** 统计看板 VM：7/30/90 天切换 + 请求序号/取消旧 Job 防串。 */
class AdminStatsViewModel(private val repo: AdminRepository) : ViewModel() {

    data class UiState(
        val days: Int = DEFAULT_DAYS,
        val loading: Boolean = true,
        val error: String? = null,
        val stats: AdminStats? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var seq = 0
    private var job: Job? = null

    /** 切 Tab 刷新一次；保留当前所选天数。 */
    fun refresh() {
        load(_state.value.days)
    }

    fun retry() {
        load(_state.value.days)
    }

    /** 切换时间范围：同一天数且已有正常数据时不重复请求；其余情况立即加载。 */
    fun selectDays(days: Int) {
        if (days !in DAY_OPTIONS) return
        val st = _state.value
        if (st.days == days && st.stats != null && st.error == null && !st.loading) return
        load(days)
    }

    private fun load(days: Int) {
        val safeDays = if (days in DAY_OPTIONS) days else DEFAULT_DAYS
        val currentSeq = ++seq
        job?.cancel()
        _state.update { it.copy(days = safeDays, loading = true, error = null) }
        job = viewModelScope.launch {
            val result = repo.stats(safeDays)
            if (currentSeq != seq) return@launch
            result.fold(
                onSuccess = { stats ->
                    _state.update { it.copy(loading = false, error = null, stats = stats) }
                },
                onFailure = { e ->
                    when (val failure = e.toAdminFailure("加载统计数据失败")) {
                        is AdminFailure.Message -> _state.update { it.copy(loading = false, error = failure.text) }
                        // 401/403 保持加载态，等待 Activity 统一跳登录 / 提示并关闭，避免闪空态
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
        const val DEFAULT_DAYS = 7
        val DAY_OPTIONS: List<Int> = listOf(7, 30, 90)

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { AdminStatsViewModel(container.adminRepository) }
        }
    }
}
