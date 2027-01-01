package com.xmsb.app.ui.notification

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.data.repo.MeRepository
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.UiPhase
import kotlinx.coroutines.CoroutineScope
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
    private val scopeProvider: (() -> CoroutineScope)? = null,
    private val savedState: SavedStateHandle? = null,
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    data class UiEvent(val id: Long, val text: String)

    data class UiState(
        val loading: Boolean = true,
        val refreshing: Boolean = false,
        val error: String? = null,
        val errorPhase: UiPhase? = null,
        val items: List<NotificationItem> = emptyList(),
        val total: Int = 0,
        val unread: Int = 0,
        val readAllBusy: Boolean = false,
        /** 逐条乐观已读的在途 ID 与失败文案（失败回滚后可单独重试）。 */
        val pendingReadIds: Set<Long> = emptySet(),
        val readFailures: Map<Long, String> = emptyMap(),
        val event: UiEvent? = null,
        /** 列表滚动位置（SavedStateHandle 保存，旋转/进程重建后恢复）。 */
        val scrollPosition: Int = 0,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var seq = 0
    private var job: Job? = null
    private var eventSeq = 0L
    /** 最近一次服务端确认已读的 ID（刷新或写成功）；失败回调据此判断是否需要回滚。 */
    private val serverReadIds = mutableSetOf<Long>()

    init {
        savedState?.get<Int>(KEY_SCROLL)?.takeIf { it > 0 }?.let { pos ->
            _state.value = _state.value.copy(scrollPosition = pos)
        }
        load()
    }

    fun setScrollPosition(position: Int) {
        val safe = position.coerceAtLeast(0)
        if (_state.value.scrollPosition == safe) return
        _state.update { it.copy(scrollPosition = safe) }
        savedState?.set(KEY_SCROLL, safe)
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
                errorPhase = if (showLoading || pull) null else it.errorPhase,
            )
        }
        job = scope().launch {
            val result = repo.notifications(limit = LIMIT, unreadOnly = false)
            if (current != seq) return@launch
            result.fold(
                onSuccess = { page ->
                    serverReadIds.clear()
                    serverReadIds.addAll(page.items.filter { it.read }.map { it.id })
                    val pending = _state.value.pendingReadIds
                    val pendingUnread = page.items.filter { it.id in pending && !it.read }
                    val displayedItems = if (pendingUnread.isEmpty()) page.items else page.items.map {
                        if (it.id in pending && !it.read) it.copy(read = true) else it
                    }
                    val displayedUnread = (page.unread - pendingUnread.size).coerceAtLeast(0)
                    // 前台已看到最新未读数与最新通知 id：同步后台轮询基线，避免对已知消息重复发本地通知
                    prefs.notifyLastUnread = displayedUnread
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
                            errorPhase = null,
                            items = displayedItems,
                            total = page.total,
                            unread = displayedUnread,
                            readFailures = it.readFailures.filterKeys { id ->
                                displayedItems.any { item -> item.id == id && !item.read }
                            },
                        )
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            error = UiCopy.errorText(e, "加载消息失败"),
                            errorPhase = UiCopy.phaseOf(e),
                        )
                    }
                },
            )
        }
    }

    /** 点击通知：未读则乐观标已读（本地先改，再按 repository 的实际 Result 对账/回滚）。 */
    fun markRead(item: NotificationItem) {
        val cur = _state.value
        val current = cur.items.firstOrNull { it.id == item.id } ?: item
        if (current.id <= 0L || current.read || current.id in cur.pendingReadIds) return
        val nextUnread = (cur.unread - 1).coerceAtLeast(0)
        prefs.notifyLastUnread = nextUnread
        _state.update { st ->
            st.copy(
                unread = nextUnread,
                items = st.items.map { if (it.id == current.id) it.copy(read = true) else it },
                pendingReadIds = st.pendingReadIds + current.id,
                readFailures = st.readFailures - current.id,
            )
        }
        val target = current
        scope().launch {
            repo.markRead(target.id).fold(
                onSuccess = { server ->
                    if (server.read) serverReadIds.add(target.id) else serverReadIds.remove(target.id)
                    _state.update { st ->
                        val pending = st.pendingReadIds - target.id
                        val failures = st.readFailures - target.id
                        if (server.read) {
                            val items = st.items.map {
                                if (it.id == target.id) {
                                    it.copy(read = true, readAt = server.readAt ?: it.readAt)
                                } else {
                                    it
                                }
                            }
                            st.copy(items = items, pendingReadIds = pending, readFailures = failures)
                        } else {
                            // 服务端对账仍为未读：回滚乐观状态并恢复未读数
                            val wasOptimisticRead = st.items.any { it.id == target.id && it.read }
                            val items = st.items.map {
                                if (it.id == target.id) it.copy(read = false, readAt = null) else it
                            }
                            val unread = if (wasOptimisticRead) st.unread + 1 else st.unread
                            prefs.notifyLastUnread = unread
                            st.copy(
                                items = items,
                                unread = unread.coerceAtLeast(0),
                                pendingReadIds = pending,
                                // 成功响应但服务端未确认已读：同样给出逐条失败/重试提示
                                readFailures = failures + (
                                    target.id to "服务端未确认已读，点击重试"
                                    ),
                            )
                        }
                    }
                },
                onFailure = { e ->
                    _state.update { st ->
                        val pending = st.pendingReadIds - target.id
                        if (target.id in serverReadIds) {
                            // 刷新/其它请求已确认服务端已读：不必回滚，只清理在途态
                            st.copy(pendingReadIds = pending, readFailures = st.readFailures - target.id)
                        } else {
                            val wasOptimisticRead = st.items.any { it.id == target.id && it.read }
                            val items = st.items.map {
                                if (it.id == target.id) it.copy(read = false, readAt = null) else it
                            }
                            val unread = (if (wasOptimisticRead) st.unread + 1 else st.unread).coerceAtLeast(0)
                            prefs.notifyLastUnread = unread
                            st.copy(
                                items = items,
                                unread = unread,
                                pendingReadIds = pending,
                                readFailures = st.readFailures + (target.id to UiCopy.errorText(e, "标记已读失败")),
                            )
                        }
                    }
                },
            )
        }
    }

    /** 单条失败重试：只重发失败的已读请求，不重复点开文章/不重复扣未读。 */
    fun retryMarkRead(notificationId: Long) {
        val cur = _state.value
        if (notificationId in cur.pendingReadIds) return
        val item = cur.items.firstOrNull { it.id == notificationId } ?: return
        if (item.read && notificationId !in cur.readFailures) return
        markRead(item.copy(read = false))
    }

    fun markAllRead() {
        val st = _state.value
        if (st.readAllBusy || st.unread <= 0) return
        _state.update { it.copy(readAllBusy = true) }
        scope().launch {
            repo.markAllRead().fold(
                onSuccess = {
                    serverReadIds.addAll(_state.value.items.map { it.id })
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
                    emitEvent("操作失败：${UiCopy.errorText(e, "请稍后重试")}")
                },
            )
        }
    }

    private fun emitEvent(text: String) {
        _state.update { it.copy(event = UiEvent(++eventSeq, text)) }
    }

    companion object {
        private const val LIMIT = 50
        private const val KEY_SCROLL = "notifications_scroll_position"

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                NotificationsViewModel(
                    container.meRepository,
                    container.prefs,
                    savedState = createSavedStateHandle(),
                )
            }
        }
    }
}
