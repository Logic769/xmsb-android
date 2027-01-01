package com.xmsb.app.ui.todo

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.UiPhase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

/**
 * 待办申报 VM：
 * - 请求 generation + 取消：快速刷新/重复进入只接受最新请求，迟到响应丢弃；
 * - 失败保留旧列表并标 stale（可读但不伪装最新成功），错误文案统一 UiCopy user-safe；
 * - SavedStateHandle 恢复上次成功列表/总数/更新时间/滚动位置（进程重建后先显示旧数据再刷新）。
 */
class TodoViewModel(
    private val repo: ArticleRepository,
    private val handle: SavedStateHandle? = null,
    private val json: Json = Json { ignoreUnknownKeys = true; coerceInputValues = true },
    private val scopeProvider: (() -> CoroutineScope)? = null,
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    data class UiState(
        val items: List<TodoItem> = emptyList(),
        val total: Int = 0,
        val loading: Boolean = false,
        val refreshing: Boolean = false,
        val loadedOnce: Boolean = false,
        val error: String? = null,
        val errorPhase: UiPhase? = null,
        val stale: Boolean = false,
        val updatedAt: String? = null,
        val scrollPosition: Int = 0,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var seq = 0
    private var job: Job? = null

    init {
        restore()
    }

    private fun restore() {
        val h = handle ?: return
        val raw = h.get<String>(KEY_ITEMS_JSON).orEmpty()
        val restoredItems = if (raw.isBlank()) emptyList() else runCatching {
            json.decodeFromString<List<TodoItem>>(raw)
        }.getOrDefault(emptyList())
        val restoredTotal = h.get<Int>(KEY_TOTAL) ?: restoredItems.size
        val restoredAt = h.get<String>(KEY_UPDATED_AT)
        val scroll = (h.get<Int>(KEY_SCROLL) ?: 0).coerceAtLeast(0)
        _state.value = UiState(
            items = restoredItems,
            total = restoredTotal,
            loadedOnce = restoredItems.isNotEmpty(),
            updatedAt = restoredAt,
            scrollPosition = scroll,
        )
    }

    private fun persistSuccess(items: List<TodoItem>, total: Int, updatedAt: String) {
        val h = handle ?: return
        h[KEY_ITEMS_JSON] = runCatching {
            json.encodeToString(kotlinx.serialization.builtins.ListSerializer(TodoItem.serializer()), items)
        }.getOrDefault("")
        h[KEY_TOTAL] = total
        h[KEY_UPDATED_AT] = updatedAt
    }

    fun setScrollPosition(position: Int) {
        val safe = position.coerceAtLeast(0)
        if (_state.value.scrollPosition == safe) return
        _state.update { it.copy(scrollPosition = safe) }
        handle?.set(KEY_SCROLL, safe)
    }

    /** 加载待办：showLoading=true 且无旧数据时显示整页加载；保留旧列表时标 refreshing。 */
    fun load(showLoading: Boolean = true) {
        job?.cancel()
        val currentSeq = ++seq
        val showInitial = showLoading && _state.value.items.isEmpty()
        _state.update {
            it.copy(
                loading = showInitial,
                refreshing = !showInitial,
                error = null,
                errorPhase = null,
            )
        }
        job = scope().launch {
            val result = repo.todos(LIMIT)
            if (currentSeq != seq) return@launch
            result.fold(
                onSuccess = { res ->
                    val at = clockText()
                    _state.update {
                        it.copy(
                            items = res.items,
                            total = res.total,
                            loading = false,
                            refreshing = false,
                            loadedOnce = true,
                            error = null,
                            errorPhase = null,
                            stale = false,
                            updatedAt = at,
                        )
                    }
                    persistSuccess(res.items, res.total, at)
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            loading = false,
                            refreshing = false,
                            loadedOnce = true,
                            error = UiCopy.errorText(e, "加载待办失败"),
                            errorPhase = UiCopy.phaseOf(e) ?: UiPhase.ERROR,
                            stale = it.items.isNotEmpty(),
                        )
                    }
                },
            )
        }
    }

    private fun clockText(): String =
        java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA).format(java.util.Date())

    companion object {
        const val LIMIT = 50
        private const val KEY_ITEMS_JSON = "todo_items_json"
        private const val KEY_TOTAL = "todo_total"
        private const val KEY_UPDATED_AT = "todo_updated_at"
        private const val KEY_SCROLL = "todo_scroll"

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                TodoViewModel(
                    repo = container.articleRepository,
                    handle = createSavedStateHandle(),
                    json = container.json,
                )
            }
        }
    }
}
