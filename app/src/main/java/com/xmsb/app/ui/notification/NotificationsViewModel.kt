package com.xmsb.app.ui.notification

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.data.repo.MeRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 消息中心 VM（对齐 insight-web AppNav 铃铛列表逻辑，移动端改为整页）：
 * - GET /v1/notifications?limit=50，meta.unread 为当前用户未读数
 * - 点某条未读：先本地乐观标已读并减未读，再 POST /{id}/read（失败不回滚，与网页一致）
 * - 全部已读：POST /read-all，成功后全部置已读、未读清零；失败给出事件提示
 */
class NotificationsViewModel(
    private val repo: MeRepository,
    private val prefs: Prefs,
) : ViewModel() {

    data class UiEvent(val id: Long, val text: String)

    data class UiState(
        val loading: Boolean = true,
        val refreshing: Boolean = false,
        val error: String? = null,
        val items: List<NotificationItem> = emptyList(),
        val total: Int = 0,
        val unread: Int = 0,
        val readAllBusy: Boolean = false,
        val event: UiEvent? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var seq = 0
    private var job: Job? = null
    private var eventSeq = 0L

    init {
        load()
    }

    /** 首次进入 / 回到前台静默刷新 / 错误后重试（列表为空时显示整页 loading）。 */
    fun load() {
        startFetch(showLoading = _state.value.items.isEmpty(), pull = false)
    }

    /** 下拉刷新。 */
    fun refresh() {
        if (_state.value.refreshing) return
        startFetch(showLoading = false, pull = true)
    }

    private fun startFetch(showLoading: Boolean, pull: Boolean) {
        seq++
        val current = seq
        job?.cancel()
        _state.update {
            it.copy(
                loading = showLoading,
                refreshing = pull,
                error = if (showLoading || pull) null else it.error,
            )
        }
        job = viewModelScope.launch {
            val result = repo.notifications(limit = LIMIT, unreadOnly = false)
            if (current != seq) return@launch
            result.fold(
                onSuccess = { page ->
                    // 前台已看到最新未读数与最新通知 id：同步后台轮询基线，避免对已知消息重复发本地通知
                    prefs.notifyLastUnread = page.unread
                    val newestId = page.items.maxOfOrNull { it.id } ?: 0L
                    // -1 表示已建基线且当时无通知：空列表不能把基线写回 0（0 会被 Worker 当成未建基线）
                    if (newestId > 0L && newestId > prefs.notifyLastId) {
                        prefs.notifyLastId = newestId
                    } else if (newestId == 0L && prefs.notifyLastId == 0L) {
                        prefs.notifyLastId = -1L
                    }
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            error = null,
                            items = page.items,
                            total = page.total,
                            unread = page.unread,
                        )
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            error = e.message ?: "加载消息失败",
                        )
                    }
                },
            )
        }
    }

    /** 点击通知：未读则乐观标已读（本地先改，再请求后端；失败不回滚，与网页一致）。 */
    fun markRead(item: NotificationItem) {
        if (item.read) return
        val nextUnread = (_state.value.unread - 1).coerceAtLeast(0)
        prefs.notifyLastUnread = nextUnread
        _state.update { st ->
            st.copy(
                unread = nextUnread,
                items = st.items.map { if (it.id == item.id) it.copy(read = true) else it },
            )
        }
        viewModelScope.launch { repo.markRead(item.id) }
    }

    fun markAllRead() {
        val st = _state.value
        if (st.readAllBusy || st.unread <= 0) return
        _state.update { it.copy(readAllBusy = true) }
        viewModelScope.launch {
            repo.markAllRead().fold(
                onSuccess = {
                    prefs.notifyLastUnread = 0
                    _state.update { cur ->
                        cur.copy(
                            readAllBusy = false,
                            unread = 0,
                            items = cur.items.map { if (it.read) it else it.copy(read = true) },
                        )
                    }
                },
                onFailure = { e ->
                    _state.update { it.copy(readAllBusy = false) }
                    emitEvent("操作失败：${e.message ?: "请稍后重试"}")
                },
            )
        }
    }

    private fun emitEvent(text: String) {
        _state.update { it.copy(event = UiEvent(++eventSeq, text)) }
    }

    companion object {
        private const val LIMIT = 50

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                NotificationsViewModel(container.meRepository, container.prefs)
            }
        }
    }
}
