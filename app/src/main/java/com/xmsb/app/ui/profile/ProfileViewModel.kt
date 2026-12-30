package com.xmsb.app.ui.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.FavoriteItem
import com.xmsb.app.data.model.HistoryItem
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.User
import com.xmsb.app.data.repo.AuthRepository
import com.xmsb.app.data.repo.MeRepository
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 个人中心 VM（对齐 insight-web ProfileView.vue，移动端改为 4 个 IT之家式频道 tab）：
 * 0 我的收藏（分页 10/20/50、本页全选、批量/单条取消、空/错态）
 * 1 浏览历史（分页、清空）
 * 2 个性化设置（关注领域多选、消息推送开关、推送时间 HH:mm，保存即生效）
 * 3 修改密码（5 条复杂度规则、原密码校验；成功后同步本地用户快照 mustChangePassword=false）
 * 另含退出登录（清会话 → Fragment 跳登录页）。
 */
class ProfileViewModel(
    private val meRepo: MeRepository,
    private val authRepo: AuthRepository,
    private val prefs: Prefs,
) : ViewModel() {

    data class UiEvent(val id: Long, val text: String, val loggedOut: Boolean = false)

    data class UiState(
        val tab: Int = ProfileViewModel.TAB_FAVORITES,
        val panelOpen: Boolean = false,
        val user: User? = null,
        // 我的收藏
        val favItems: List<FavoriteItem> = emptyList(),
        val favTotal: Int = 0,
        val favPage: Int = 1,
        val favPageSize: Int = 20,
        val favLoading: Boolean = false,
        val favError: String? = null,
        val favSelected: Set<String> = emptySet(),
        val favBusy: Boolean = false,
        // 浏览历史
        val histItems: List<HistoryItem> = emptyList(),
        val histTotal: Int = 0,
        val histPage: Int = 1,
        val histPageSize: Int = 20,
        val histLoading: Boolean = false,
        val histError: String? = null,
        val histBusy: Boolean = false,
        // 个性化设置
        val industries: List<IndustryDef> = emptyList(),
        val industriesLoaded: Boolean = false,
        val industriesError: String? = null,
        val prefFields: List<String> = emptyList(),
        val prefPushEnabled: Boolean = true,
        val prefDigestTime: String = "09:00",
        val prefLoading: Boolean = false,
        val prefSaving: Boolean = false,
        val prefError: String? = null,
        val prefDirty: Boolean = false,
        val prefLoaded: Boolean = false,
        // 修改密码
        val oldPwd: String = "",
        val newPwd: String = "",
        val confirmPwd: String = "",
        val pwdError: String? = null,
        val pwdSubmitting: Boolean = false,
        // 一次性提示事件
        val event: UiEvent? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var favSeq = 0
    private var favJob: Job? = null
    private var histSeq = 0
    private var histJob: Job? = null
    private var prefSeq = 0
    private var industriesLoading = false
    private var eventSeq = 0L
    private var userEpoch = 0
    private var loggingOut = false
    private val backStack = ArrayDeque<Int>()
    private var userRefreshJob: Job? = null

    init {
        val user = authRepo.currentUser()
        val mustChange = user?.mustChangePassword == true
        backStack.clear()
        _state.value = UiState(
            tab = if (mustChange) TAB_PASSWORD else TAB_FAVORITES,
            panelOpen = mustChange,
            user = user,
        )
        // 临时密码账号后端只放行 auth/me|password|logout（其余 403）：锁定期间不拉收藏/历史
        if (!mustChange) {
            loadFavorites()
            loadHistory()
        }
        // 后台刷新一次用户信息（姓名 / 部门 / 创建时间可能被管理员改过）
        refreshUser()
    }

    /** 临时密码未修改：后端只放行改密相关接口，其它数据请求不发起。 */
    private fun locked(): Boolean = _state.value.user?.mustChangePassword == true

    /**
     * 回到「我的」/应用回前台时重新拉取 /me，同步管理员修改或强制改密状态。
     * 并发调用由 userRefreshJob 去重；迟到响应由 AuthRepository epoch 与本地 userEpoch 共同保护。
     */
    fun refreshUser() {
        if (userRefreshJob?.isActive == true) return
        val epochAtStart = userEpoch
        userRefreshJob = viewModelScope.launch {
            authRepo.resumeSession().onSuccess { fresh ->
                val cur = _state.value.user
                if (cur != null && cur.mustChangePassword != true && fresh.mustChangePassword == true &&
                    userEpoch != epochAtStart
                ) {
                    // 改密成功后才回来的旧 /auth/me 快照：丢弃并恢复本地快照，别把「必须改密」写回来
                    authRepo.updateCachedUser(cur)
                    return@onSuccess
                }
                val wasLocked = cur?.mustChangePassword == true
                val nowLocked = fresh.mustChangePassword == true
                if (wasLocked || nowLocked) backStack.clear()
                _state.update { st ->
                    st.copy(
                        user = fresh,
                        panelOpen = if (nowLocked) true else st.panelOpen,
                        tab = if (nowLocked) TAB_PASSWORD else st.tab,
                    )
                }
                if (wasLocked && !nowLocked) {
                    loadFavorites()
                    loadHistory()
                }
            }
        }
    }

    // ---------------- 通用 ----------------

    fun selectTab(index: Int, fromParent: Boolean = false) {
        if (index !in 0..TAB_ACCOUNT) return
        if (locked() && index != TAB_PASSWORD) {
            emitEvent("请先修改初始密码")
            return
        }
        val cur = _state.value
        if (cur.panelOpen && index == cur.tab) return
        if (cur.panelOpen && fromParent) {
            backStack.addLast(cur.tab)
        } else {
            backStack.clear()
        }
        _state.update { it.copy(tab = index, panelOpen = true) }
        when (index) {
            TAB_SETTINGS -> {
                loadPreferences()
                loadIndustries()
            }
            TAB_FAVORITES -> if (_state.value.favItems.isEmpty() && _state.value.favError != null && !_state.value.favLoading) {
                loadFavorites()
            }
            TAB_HISTORY -> if (_state.value.histItems.isEmpty() && _state.value.histError != null && !_state.value.histLoading) {
                loadHistory()
            }
        }
    }

    /** 关闭当前子面板回到「我的」首页；临时密码未改时不允许关闭。 */
    fun closePanel() {
        if (locked()) return
        if (backStack.isNotEmpty()) {
            val target = backStack.removeLast()
            _state.update { it.copy(tab = target, panelOpen = true) }
            if (target == TAB_SETTINGS) {
                loadPreferences()
                loadIndustries()
            }
            return
        }
        _state.update { it.copy(panelOpen = false) }
    }

    private fun emitEvent(text: String, loggedOut: Boolean = false) {
        _state.update { it.copy(event = UiEvent(++eventSeq, text, loggedOut)) }
    }

    companion object {
        const val TAB_FAVORITES = 0
        const val TAB_HISTORY = 1
        const val TAB_SETTINGS = 2
        const val TAB_PASSWORD = 3
        const val TAB_SOFTWARE = 4
        const val TAB_ACCOUNT = 5
        const val TAB_COUNT = 6
        val PAGE_SIZES = listOf(10, 20, 50)

        private val DIGEST_REGEX = Regex("^\\d{2}:\\d{2}$")

        fun totalPages(total: Int, pageSize: Int): Int =
            maxOf(1, (total + pageSize - 1) / pageSize)

        fun isValidDigest(value: String): Boolean {
            if (!DIGEST_REGEX.matches(value)) return false
            val h = value.substring(0, 2).toIntOrNull() ?: return false
            val m = value.substring(3, 5).toIntOrNull() ?: return false
            return h in 0..23 && m in 0..59
        }

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ProfileViewModel(container.meRepository, container.authRepository, container.prefs)
            }
        }
    }

    // ---------------- 我的收藏 ----------------

    fun loadFavorites() {
        if (locked()) return
        val s = _state.value
        favSeq++
        val seq = favSeq
        favJob?.cancel()
        _state.update { it.copy(favLoading = true, favError = null) }
        favJob = viewModelScope.launch {
            val result = meRepo.favorites(s.favPageSize, (s.favPage - 1) * s.favPageSize)
            if (seq != favSeq) return@launch
            result.fold(
                onSuccess = { page ->
                    val lastPage = totalPages(page.total, s.favPageSize)
                    if (page.items.isEmpty() && page.total > 0 && s.favPage > lastPage) {
                        // 删掉本页最后一条后页码越界：回最后一页重取
                        _state.update { it.copy(favPage = lastPage) }
                        loadFavorites()
                    } else {
                        _state.update { cur ->
                            val pageIds = page.items.map { it.articleId }.toSet()
                            cur.copy(
                                favItems = page.items,
                                favTotal = page.total,
                                favLoading = false,
                                favError = null,
                                favSelected = cur.favSelected.intersect(pageIds),
                            )
                        }
                    }
                },
                onFailure = { e ->
                    _state.update { it.copy(favLoading = false, favError = e.message ?: "加载收藏失败") }
                },
            )
        }
    }

    fun changeFavPage(page: Int) {
        val s = _state.value
        val pages = totalPages(s.favTotal, s.favPageSize)
        if (page < 1 || page > pages || page == s.favPage) return
        _state.update { it.copy(favPage = page, favSelected = emptySet()) }
        loadFavorites()
    }

    fun changeFavPageSize(size: Int) {
        val s = _state.value
        if (size !in PAGE_SIZES || size == s.favPageSize) return
        _state.update { it.copy(favPageSize = size, favPage = 1, favSelected = emptySet()) }
        loadFavorites()
    }

    fun toggleFavSelect(articleId: String) {
        _state.update { cur ->
            val next = cur.favSelected.toMutableSet()
            if (!next.add(articleId)) next.remove(articleId)
            cur.copy(favSelected = next)
        }
    }

    fun toggleFavSelectAll() {
        val cur = _state.value
        val ids = cur.favItems.map { it.articleId }.toSet()
        if (ids.isEmpty()) return
        val next = if (cur.favSelected.containsAll(ids)) emptySet() else ids
        _state.update { it.copy(favSelected = next) }
    }

    fun removeFavorite(articleId: String) = removeFavorites(listOf(articleId))

    fun removeSelectedFavorites() {
        val ids = _state.value.favItems.map { it.articleId }.filter { it in _state.value.favSelected }
        removeFavorites(ids)
    }

    fun removeFavorites(ids: List<String>) {
        if (ids.isEmpty() || _state.value.favBusy) return
        _state.update { it.copy(favBusy = true) }
        viewModelScope.launch {
            val removed = LinkedHashSet<String>()
            for (id in ids) {
                if (meRepo.removeFavorite(id).isSuccess) removed.add(id)
            }
            if (removed.isEmpty()) {
                _state.update { it.copy(favBusy = false) }
                emitEvent("取消收藏失败，请稍后重试")
                return@launch
            }
            _state.update { cur ->
                cur.copy(
                    favItems = cur.favItems.filter { it.articleId !in removed },
                    favTotal = (cur.favTotal - removed.size).coerceAtLeast(0),
                    favSelected = cur.favSelected - removed,
                    favBusy = false,
                )
            }
            val partial = if (removed.size < ids.size) "（部分失败）" else ""
            emitEvent("已取消收藏 ${removed.size} 条$partial")
            val after = _state.value
            // 本页被删空但还有其它页：重取当前页或回退，不能直接显示「还没有收藏」
            if (after.favItems.isEmpty() && after.favTotal > 0) {
                val lastPage = totalPages(after.favTotal, after.favPageSize)
                if (after.favPage > lastPage) _state.update { it.copy(favPage = lastPage) }
                loadFavorites()
            }
        }
    }

    // ---------------- 浏览历史 ----------------

    fun loadHistory() {
        if (locked()) return
        val s = _state.value
        histSeq++
        val seq = histSeq
        histJob?.cancel()
        _state.update { it.copy(histLoading = true, histError = null) }
        histJob = viewModelScope.launch {
            val result = meRepo.history(s.histPageSize, (s.histPage - 1) * s.histPageSize)
            if (seq != histSeq) return@launch
            result.fold(
                onSuccess = { page ->
                    val lastPage = totalPages(page.total, s.histPageSize)
                    if (page.items.isEmpty() && page.total > 0 && s.histPage > lastPage) {
                        _state.update { it.copy(histPage = lastPage) }
                        loadHistory()
                    } else {
                        _state.update {
                            it.copy(
                                histItems = page.items,
                                histTotal = page.total,
                                histLoading = false,
                                histError = null,
                            )
                        }
                    }
                },
                onFailure = { e ->
                    _state.update { it.copy(histLoading = false, histError = e.message ?: "加载历史失败") }
                },
            )
        }
    }

    fun changeHistPage(page: Int) {
        val s = _state.value
        val pages = totalPages(s.histTotal, s.histPageSize)
        if (page < 1 || page > pages || page == s.histPage) return
        _state.update { it.copy(histPage = page) }
        loadHistory()
    }

    fun changeHistPageSize(size: Int) {
        val s = _state.value
        if (size !in PAGE_SIZES || size == s.histPageSize) return
        _state.update { it.copy(histPageSize = size, histPage = 1) }
        loadHistory()
    }

    fun clearHistory() {
        if (_state.value.histBusy) return
        // 作废可能在途的历史列表请求，避免清空后旧响应把列表又写回来
        histSeq++
        _state.update { it.copy(histBusy = true) }
        viewModelScope.launch {
            meRepo.clearHistory().fold(
                onSuccess = {
                    _state.update {
                        it.copy(
                            histItems = emptyList(),
                            histTotal = 0,
                            histPage = 1,
                            histLoading = false,
                            histBusy = false,
                            histError = null,
                        )
                    }
                    emitEvent("浏览历史已清空")
                },
                onFailure = { e ->
                    _state.update { it.copy(histLoading = false, histBusy = false) }
                    emitEvent("清空失败：${e.message ?: "请稍后重试"}")
                },
            )
        }
    }

    // ---------------- 个性化设置 ----------------

    fun loadPreferences() {
        if (locked()) return
        val cur = _state.value
        if (cur.prefLoaded || cur.prefLoading) return
        prefSeq++
        val seq = prefSeq
        _state.update { it.copy(prefLoading = true, prefError = null) }
        viewModelScope.launch {
            val result = meRepo.preferences()
            if (seq != prefSeq) return@launch
            result.fold(
                onSuccess = { p ->
                    _state.update { s ->
                        val base = if (s.prefDirty) s else s.copy(
                            prefFields = p.industries,
                            prefPushEnabled = p.pushEnabled,
                            prefDigestTime = p.digestTime.ifBlank { "09:00" },
                        )
                        base.copy(prefLoading = false, prefError = null, prefLoaded = true)
                    }
                    if (!_state.value.prefDirty) prefs.pushEnabled = p.pushEnabled
                },
                onFailure = { e ->
                    val msg = "读取设置失败：${e.message ?: "请稍后重试"}"
                    _state.update { it.copy(prefLoading = false, prefError = msg) }
                    emitEvent(msg)
                },
            )
        }
    }

    fun loadIndustries() {
        if (locked()) return
        val cur = _state.value
        if (industriesLoading || cur.industriesLoaded) return
        industriesLoading = true
        viewModelScope.launch {
            meRepo.industries().fold(
                onSuccess = { list ->
                    _state.update {
                        it.copy(industries = list, industriesLoaded = true, industriesError = null)
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(industriesError = "关注领域加载失败：${e.message ?: "请稍后重试"}")
                    }
                },
            )
            industriesLoading = false
        }
    }

    fun togglePrefIndustry(id: String) {
        _state.update { cur ->
            val next = cur.prefFields.toMutableList()
            if (!next.remove(id)) next.add(id)
            cur.copy(prefFields = next, prefDirty = true)
        }
    }

    fun setPrefPushEnabled(enabled: Boolean) {
        _state.update { it.copy(prefPushEnabled = enabled, prefDirty = true) }
    }

    fun setPrefDigestTime(time: String) {
        _state.update { it.copy(prefDigestTime = time, prefDirty = true) }
    }

    fun savePreferences() {
        if (locked()) return
        val s = _state.value
        if (s.prefSaving) return
        val digest = s.prefDigestTime.trim()
        if (!isValidDigest(digest)) {
            emitEvent("保存失败：请选择推送时间")
            return
        }
        _state.update { it.copy(prefSaving = true) }
        viewModelScope.launch {
            meRepo.savePreferences(s.prefFields, s.prefPushEnabled, digest).fold(
                onSuccess = { saved ->
                    // 作废任何在途 GET，避免旧响应把刚保存的表单恢复成旧值
                    prefSeq++
                    prefs.pushEnabled = saved.pushEnabled
                    _state.update {
                        it.copy(
                            prefSaving = false,
                            prefLoading = false,
                            prefDirty = false,
                            prefLoaded = true,
                            prefError = null,
                            prefFields = saved.industries,
                            prefPushEnabled = saved.pushEnabled,
                            prefDigestTime = saved.digestTime.ifBlank { digest },
                        )
                    }
                    emitEvent("设置已保存，已即时生效")
                },
                onFailure = { e ->
                    _state.update { it.copy(prefSaving = false) }
                    emitEvent("保存失败：${e.message ?: "请稍后重试"}")
                },
            )
        }
    }

    // 修改密码

    fun onOldPwdChange(value: String) {
        _state.update { it.copy(oldPwd = value, pwdError = null) }
    }

    fun onNewPwdChange(value: String) {
        _state.update { it.copy(newPwd = value, pwdError = null) }
    }

    fun onConfirmPwdChange(value: String) {
        _state.update { it.copy(confirmPwd = value, pwdError = null) }
    }

    fun submitPassword() {
        val s = _state.value
        if (s.pwdSubmitting) return
        if (s.oldPwd.isEmpty()) {
            _state.update { it.copy(pwdError = "请输入原密码") }
            return
        }
        if (!PasswordRules.allOk(s.newPwd)) {
            _state.update { it.copy(pwdError = "新密码不符合复杂度要求") }
            return
        }
        if (s.newPwd == s.oldPwd) {
            _state.update { it.copy(pwdError = "新密码不能与原密码相同") }
            return
        }
        if (s.newPwd != s.confirmPwd) {
            _state.update { it.copy(pwdError = "两次输入的新密码不一致") }
            return
        }
        val wasLocked = s.user?.mustChangePassword == true
        _state.update { it.copy(pwdSubmitting = true, pwdError = null) }
        viewModelScope.launch {
            authRepo.changePassword(s.oldPwd, s.newPwd).fold(
                onSuccess = {
                    // 后端改密时清掉了 must_change_password：同步本地快照
                    val base = _state.value.user ?: authRepo.currentUser()
                    val updated = base?.copy(mustChangePassword = false)
                    if (updated != null) {
                        userEpoch++
                        authRepo.updateCachedUser(updated)
                    }
                    _state.update {
                        it.copy(
                            pwdSubmitting = false,
                            oldPwd = "",
                            newPwd = "",
                            confirmPwd = "",
                            pwdError = null,
                            user = updated ?: it.user,
                        )
                    }
                    // 临时密码锁定期间没拉过收藏/历史：解锁后立即补拉，别让入口显示成空列表
                    if (wasLocked) {
                        loadFavorites()
                        loadHistory()
                    }
                    emitEvent("密码修改成功，其他设备的登录已失效")
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(pwdSubmitting = false, pwdError = e.message ?: "修改密码失败")
                    }
                },
            )
        }
    }

    // ---------------- 退出登录 ----------------

    fun logout() {
        if (loggingOut) return
        loggingOut = true
        viewModelScope.launch {
            authRepo.logout()
            // 显式退出登录才清本设备搜索历史；入口角色不匹配/401 仍保留设备历史
            prefs.clearSearchHistory()
            prefs.notifyLastUnread = 0
            emitEvent("已退出登录", loggedOut = true)
            loggingOut = false
        }
    }
}
