package com.xmsb.app.ui.profile

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CoroutineScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BatchDeleteResponse
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.FavoriteItem
import com.xmsb.app.data.model.HistoryItem
import com.xmsb.app.data.model.IndustryDef
import com.xmsb.app.data.model.PageScopes
import com.xmsb.app.data.model.User
import com.xmsb.app.data.model.normalizeTotalScope
import com.xmsb.app.data.model.pageCountForScope
import com.xmsb.app.data.model.totalScopeLabel
import com.xmsb.app.data.repo.MePage
import com.xmsb.app.data.repo.AuthRepository
import com.xmsb.app.data.repo.MeRepository
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.UiPhase
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import java.util.UUID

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
    private val handle: SavedStateHandle? = null,
    /** 503 同 key 有界重试等待（测试可注入立即返回，生产按 Retry-After）。 */
    private val retrySleeper: suspend (Long) -> Unit = { delay(it) },
    /** 每个批量块/新动作独立 Idempotency-Key；超时/503 同块重试复用。 */
    private val idempotencyKeyFactory: () -> String = { UUID.randomUUID().toString() },
    private val scopeProvider: (() -> CoroutineScope)? = null,
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    data class UiEvent(val id: Long, val text: String, val loggedOut: Boolean = false)

    data class UiState(
        val tab: Int = ProfileViewModel.TAB_FAVORITES,
        val panelOpen: Boolean = false,
        val user: User? = null,
        // 我的收藏
        val favItems: List<FavoriteItem> = emptyList(),
        val favTotal: Int = 0,
        /** 服务端 total_scope（exact / lower_bound；null=旧服务缺失）。 */
        val favTotalScope: String? = null,
        val favHasMore: Boolean? = null,
        val favPage: Int = 1,
        val favPageSize: Int = 20,
        /** 正在请求、尚未确认成功的目标页（成功前不改显示页）。 */
        val favPendingPage: Int? = null,
        val favPendingPageSize: Int? = null,
        val favLoading: Boolean = false,
        val favError: String? = null,
        val favErrorPhase: UiPhase? = null,
        /** 失败后保留旧列表时的显式「旧页数据」标记。 */
        val favStale: Boolean = false,
        val favUpdatedAt: String? = null,
        val favSelected: Set<String> = emptySet(),
        val favBusy: Boolean = false,
        /** 逐条取消收藏的在途/失败状态（限并发、去重、失败可重试）。 */
        val favRemoving: Set<String> = emptySet(),
        val favRemoveFailed: Map<String, String> = emptyMap(),
        /** 批量结果显示无效/未确认的逐项提示（不提供重试，避免重复无效请求）。 */
        val favRemoveInvalid: Map<String, String> = emptyMap(),
        // 浏览历史
        val histItems: List<HistoryItem> = emptyList(),
        val histTotal: Int = 0,
        val histTotalScope: String? = null,
        val histHasMore: Boolean? = null,
        val histPage: Int = 1,
        val histPageSize: Int = 20,
        val histLoading: Boolean = false,
        val histError: String? = null,
        val histErrorPhase: UiPhase? = null,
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

    /** 批量端点不可用（404/405 或客户端无法解析）后，本 VM 生命周期内走逐条 DELETE 回退。 */
    private var batchEndpointUnavailable = false
    /** 同一块（相同 ID 列表）的 Idempotency-Key；超时/503 重试复用，新动作生成新 key。 */
    private val removalIdempotencyKeys = mutableMapOf<String, String>()

    private fun chunkKey(ids: List<String>): String = ids.joinToString("\u001f")

    private fun idempotencyKeyFor(chunk: List<String>): String = synchronized(removalIdempotencyKeys) {
        removalIdempotencyKeys.getOrPut(chunkKey(chunk)) { idempotencyKeyFactory() }
    }

    private fun forgetIdempotencyKey(chunk: List<String>) {
        synchronized(removalIdempotencyKeys) { removalIdempotencyKeys.remove(chunkKey(chunk)) }
    }

    /** 分页服务端 total_scope=lower_bound 时显示“至少 N 条”，不得宣称精确总数。 */
    fun totalLabelText(total: Int, scope: String?): String = totalScopeLabel(total, scope)

    /** 收藏/历史分页末页：lower_bound + has_more 时至少允许多翻一页。 */
    fun pageCountFor(total: Int, pageSize: Int, scope: String?, hasMore: Boolean?, currentPage: Int): Int =
        pageCountForScope(total, pageSize, scope, hasMore, currentPage)

    /** 浏览历史头部与分页器使用同一 total_scope 口径，禁止下界/缺失 scope 显示“共 N 条”。 */
    fun historyHeaderText(total: Int, scope: String?): String =
        "最近浏览：${totalLabelText(total, scope)}（按时间倒序）"

    private fun favLastPage(s: UiState): Int =
        pageCountFor(s.favTotal, s.favPageSize, s.favTotalScope, s.favHasMore, s.favPage)

    private fun histLastPage(s: UiState): Int =
        pageCountFor(s.histTotal, s.histPageSize, s.histTotalScope, s.histHasMore, s.histPage)

    init {
        val user = authRepo.currentUser()
        val mustChange = user?.mustChangePassword == true
        backStack.clear()
        val saved = handle
        val restoredSize = saved?.get<Int>(KEY_FAV_PAGE_SIZE)?.takeIf { it in PAGE_SIZES } ?: 20
        val restoredPageSize = saved?.get<Int>(KEY_HIST_PAGE_SIZE)?.takeIf { it in PAGE_SIZES } ?: 20
        _state.value = UiState(
            tab = if (mustChange) TAB_PASSWORD else (saved?.get<Int>(KEY_TAB)?.takeIf { it in 0..TAB_ACCOUNT } ?: TAB_FAVORITES),
            panelOpen = if (mustChange) true else (saved?.get<Boolean>(KEY_PANEL_OPEN) ?: false),
            user = user,
            favPage = (saved?.get<Int>(KEY_FAV_PAGE) ?: 1).coerceAtLeast(1),
            favPageSize = restoredSize,
            histPage = (saved?.get<Int>(KEY_HIST_PAGE) ?: 1).coerceAtLeast(1),
            histPageSize = restoredPageSize,
        )
        // 临时密码账号后端只放行 auth/me|password|logout（其余 403）：锁定期间不拉收藏/历史
        if (!mustChange) {
            loadFavorites()
            loadHistory()
            if (_state.value.panelOpen && _state.value.tab == TAB_SETTINGS) {
                loadPreferences()
                loadIndustries()
            }
        }
        // 后台刷新一次用户信息（姓名 / 部门 / 创建时间可能被管理员改过）
        refreshUser()
    }

    private fun persistNav() {
        val h = handle ?: return
        val s = _state.value
        h[KEY_TAB] = s.tab
        h[KEY_PANEL_OPEN] = s.panelOpen
        h[KEY_FAV_PAGE] = s.favPage
        h[KEY_FAV_PAGE_SIZE] = s.favPageSize
        h[KEY_HIST_PAGE] = s.histPage
        h[KEY_HIST_PAGE_SIZE] = s.histPageSize
    }

    private fun clockText(): String = java.text.SimpleDateFormat("HH:mm", java.util.Locale.CHINA)
        .format(java.util.Date())

    /** 临时密码未修改：后端只放行改密相关接口，其它数据请求不发起。 */
    private fun locked(): Boolean = _state.value.user?.mustChangePassword == true

    /**
     * 回到「我的」/应用回前台时重新拉取 /me，同步管理员修改或强制改密状态。
     * 并发调用由 userRefreshJob 去重；迟到响应由 AuthRepository epoch 与本地 userEpoch 共同保护。
     */
    fun refreshUser() {
        if (userRefreshJob?.isActive == true) return
        val epochAtStart = userEpoch
        userRefreshJob = scope().launch {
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
        persistNav()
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
            persistNav()
            if (target == TAB_SETTINGS) {
                loadPreferences()
                loadIndustries()
            }
            return
        }
        _state.update { it.copy(panelOpen = false) }
        persistNav()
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

        /** 单次批量取消收藏的最大并发（服务端 SQLite 单写者，避免请求风暴）；仅逐条回退路径使用。 */
        const val MAX_REMOVE_CONCURRENCY = 3
        /** 契约 v2 batch-delete 单请求上限。 */
        const val MAX_BATCH_SIZE = 100
        /** 503 retryable 同 key 有界重试次数（首次之外）。 */
        const val MAX_BATCH_503_RETRIES = 1
        /** 批量重试等待上限（避免阻塞页面过久）。 */
        const val MAX_BATCH_RETRY_WAIT_SECONDS = 60L
        const val STALE_FAV_MESSAGE = "当前显示的是旧数据，请先刷新收藏后再操作"

        private const val KEY_TAB = "profile_tab"
        private const val KEY_PANEL_OPEN = "profile_panel_open"
        private const val KEY_FAV_PAGE = "profile_fav_page"
        private const val KEY_FAV_PAGE_SIZE = "profile_fav_page_size"
        private const val KEY_HIST_PAGE = "profile_hist_page"
        private const val KEY_HIST_PAGE_SIZE = "profile_hist_page_size"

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
                ProfileViewModel(
                    container.meRepository,
                    container.authRepository,
                    container.prefs,
                    handle = createSavedStateHandle(),
                )
            }
        }
    }

    // ---------------- 我的收藏 ----------------

    fun loadFavorites() {
        if (locked()) return
        val s = _state.value
        val targetPage = (s.favPendingPage ?: s.favPage).coerceAtLeast(1)
        val targetSize = s.favPendingPageSize ?: s.favPageSize
        val seq = ++favSeq
        favJob?.cancel()
        _state.update { it.copy(favLoading = true, favError = null, favErrorPhase = null) }
        favJob = scope().launch {
            val result = meRepo.favorites(targetSize, (targetPage - 1) * targetSize)
            if (seq != favSeq) return@launch
            result.fold(
                onSuccess = { page ->
                    val lastPage = totalPages(page.total, targetSize)
                    if (page.items.isEmpty() && page.total > 0 && targetPage > lastPage) {
                        // 删掉本页最后一条后页码越界：回到有效页重取，成功前不改显示页
                        _state.update {
                            it.copy(
                                favPendingPage = lastPage,
                                favPendingPageSize = targetSize,
                                favError = null,
                                favErrorPhase = null,
                            )
                        }
                        loadFavorites()
                    } else {
                        _state.update { cur ->
                            val pageIds = page.items.map { it.articleId }.toSet()
                            cur.copy(
                                favItems = page.items,
                                favTotal = page.total,
                                favTotalScope = page.totalScope,
                                favHasMore = page.hasMore ?: page.pageMeta.effectiveHasMore(page.count),
                                favPage = targetPage,
                                favPageSize = targetSize,
                                favPendingPage = null,
                                favPendingPageSize = null,
                                favLoading = false,
                                favError = null,
                                favErrorPhase = null,
                                favStale = false,
                                favUpdatedAt = clockText(),
                                favSelected = cur.favSelected.intersect(pageIds),
                                favRemoveFailed = cur.favRemoveFailed.filterKeys { it in pageIds },
                                favRemoveInvalid = cur.favRemoveInvalid.filterKeys { it in pageIds },
                            )
                        }
                        persistNav()
                    }
                },
                onFailure = { e ->
                    val msg = UiCopy.errorText(e, "加载收藏失败")
                    _state.update { cur ->
                        // 失败保留旧列表与旧页码；保留 pending 目标供重试，明确标「旧页数据」
                        cur.copy(
                            favLoading = false,
                            favError = msg,
                            favErrorPhase = UiCopy.phaseOf(e),
                            favStale = cur.favItems.isNotEmpty(),
                        )
                    }
                },
            )
        }
    }

    fun changeFavPage(page: Int) {
        val s = _state.value
        val pages = favLastPage(s)
        if (page < 1 || page > pages) return
        if (page == s.favPendingPage) {
            // 再点失败目标：明确重试该页；正在加载则忽略
            if (!s.favLoading) loadFavorites()
            return
        }
        if (page == s.favPage) {
            // 再点当前显示页：放弃失败的 pending 目标，回到当前页（不卡住翻页）
            if (s.favPendingPage != null || s.favPendingPageSize != null) cancelFavPendingNavigation()
            return
        }
        _state.update {
            it.copy(favPendingPage = page, favPendingPageSize = null, favError = null, favErrorPhase = null)
        }
        loadFavorites()
    }

    fun changeFavPageSize(size: Int) {
        val s = _state.value
        if (size !in PAGE_SIZES) return
        if (size == s.favPageSize) {
            // 再点当前每页条数：放弃失败的 pending 尺寸/页码目标
            if (s.favPendingPage != null || s.favPendingPageSize != null) cancelFavPendingNavigation()
            return
        }
        if (size == s.favPendingPageSize) {
            if (!s.favLoading) loadFavorites()
            return
        }
        _state.update {
            it.copy(
                favPendingPageSize = size,
                favPendingPage = 1,
                favError = null,
                favErrorPhase = null,
            )
        }
        loadFavorites()
    }

    /** 放弃失败的 pending 翻页/每页条数目标，回到当前显示的页与尺寸（取消在途请求）。 */
    fun cancelFavPendingNavigation() {
        favSeq++
        favJob?.cancel()
        favJob = null
        _state.update {
            it.copy(
                favLoading = false,
                favPendingPage = null,
                favPendingPageSize = null,
                favError = null,
                favErrorPhase = null,
                favStale = false,
            )
        }
    }

    fun toggleFavSelect(articleId: String) {
        if (_state.value.favStale) {
            emitEvent(STALE_FAV_MESSAGE)
            return
        }
        _state.update { cur ->
            val next = cur.favSelected.toMutableSet()
            if (!next.add(articleId)) next.remove(articleId)
            cur.copy(favSelected = next)
        }
    }

    fun toggleFavSelectAll() {
        val cur = _state.value
        if (cur.favStale) {
            emitEvent(STALE_FAV_MESSAGE)
            return
        }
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

    /** 重试此前失败的单条取消收藏（只重发失败项）。 */
    fun retryFailedFavorites() {
        removeFavorites(_state.value.favRemoveFailed.keys.toList())
    }

    private fun batchItemMessage(code: String?): String = when (code?.trim()?.lowercase()) {
        "invalid_article_id" -> "无效的文章 ID"
        "not_favorited" -> "收藏已不存在"
        "db_busy" -> "服务繁忙，请稍后重试"
        else -> "该条目未删除"
    }

    /**
     * 取消收藏集合：
     * 1) 优先 POST /v1/me/favorites/batch-delete，按 <=100 分块、每块独立 Idempotency-Key；
     *    - 200：仅 results[].removed===true 才本地移除/计为已删；用 data.favorite_total 覆盖总数；
     *      already_absent 不计本次删除（由刷新对账从视图移除）；invalid 逐项提示；failed 仅 retryable 可重试；
     *    - 409 idempotency_key_conflict：不自动重试、不扣减，提示后用户重试换新 key；
     *    - 503 retryable：不先扣减，同一 key 按 Retry-After 有界重试（不换 key）；
     * 2) 端点未部署（404/405，或客户端无法解析批量响应）回退逐条 DELETE，但仍只按 removed===true 扣减，
     *    并刷新当前有效页对账。
     */
    fun removeFavorites(ids: List<String>) {
        val unique = ids.filter { it.isNotBlank() }.distinct()
        if (unique.isEmpty()) return
        if (_state.value.favStale) {
            emitEvent(STALE_FAV_MESSAGE)
            return
        }
        val cur = _state.value
        // 单条去重：已在途的 ID 不重复发送；只处理当前列表或此前失败项
        val targets = unique.filter { id ->
            id !in cur.favRemoving &&
                (cur.favItems.any { it.articleId == id } || id in cur.favRemoveFailed)
        }
        if (targets.isEmpty()) return
        // 取消在途列表加载，避免旧页响应覆盖删除后的对账结果
        favSeq++
        favJob?.cancel()
        _state.update { st ->
            st.copy(
                favRemoving = st.favRemoving + targets,
                favBusy = true,
                favRemoveFailed = st.favRemoveFailed - targets.toSet(),
                favRemoveInvalid = st.favRemoveInvalid - targets.toSet(),
                favLoading = false,
                favError = null,
                favErrorPhase = null,
                // 取消在途翻页时清掉 pending 目标，避免全部取消失败后永远卡在 pending
                favPendingPage = if (st.favLoading) null else st.favPendingPage,
                favPendingPageSize = if (st.favLoading) null else st.favPendingPageSize,
            )
        }
        scope().launch {
            val removedIds = LinkedHashSet<String>()
            val unchangedIds = LinkedHashSet<String>()
            val failed = LinkedHashMap<String, String>()
            val invalid = LinkedHashMap<String, String>()
            var authoritativeTotal: Int? = null
            var resultsMissing = false

            for (chunk in targets.chunked(MAX_BATCH_SIZE)) {
                var batchHandled = false
                if (!batchEndpointUnavailable) {
                    val key = idempotencyKeyFor(chunk)
                    var retryAttempt = 0
                    while (true) {
                        val result = meRepo.batchDeleteFavorites(chunk, key)
                        val response = result.getOrNull()
                        if (response != null) {
                            forgetIdempotencyKey(chunk)
                            val data: BatchDeleteResponse = response
                            data.favoriteTotal?.let { authoritativeTotal = it }
                            val items = data.results
                            if (items == null) {
                                // 缺失 results：不猜测任何条目成功；保留总数真值并刷新对账
                                resultsMissing = true
                                for (id in chunk) {
                                    failed[id] = "服务端未返回逐项删除结果，请刷新确认"
                                }
                            } else {
                                val seen = HashSet<String>()
                                for (item in items) {
                                    val id = item.articleId
                                    if (id !in chunk) continue
                                    seen.add(id)
                                    val status = item.status.trim().lowercase()
                                    when {
                                        item.removed == true && (status.isEmpty() || status == "removed") ->
                                            removedIds.add(id)
                                        status == "already_absent" -> unchangedIds.add(id)
                                        status == "invalid" -> invalid[id] = batchItemMessage(item.code)
                                        status == "failed" -> {
                                            if (item.retryable == true) {
                                                failed[id] = "取消收藏失败，可重试"
                                            } else {
                                                invalid[id] = "该条目无法删除"
                                            }
                                        }
                                        status == "removed" -> failed[id] = "服务端未确认删除结果，请重试"
                                        item.removed == true -> removedIds.add(id)
                                        else -> {
                                            val suffix = if (status.isNotBlank()) "（$status）" else ""
                                            invalid[id] = "删除结果未确认$suffix"
                                        }
                                    }
                                }
                                for (id in chunk) {
                                    if (id !in seen) {
                                        failed[id] = "服务端未返回该条删除结果，请重试"
                                    }
                                }
                            }
                            batchHandled = true
                            break
                        }
                        val error = result.exceptionOrNull()
                        val api = error as? ApiException
                        val endpointUnavailable = api != null && (
                            api.httpStatus == 404 || api.httpStatus == 405 ||
                                (api.httpStatus == null && api.code == BizCode.SERVER_ERROR)
                            )
                        if (endpointUnavailable) {
                            // 契约灰度回退：端点未部署时仅走逐条 DELETE（只按 removed===true 扣减）
                            batchEndpointUnavailable = true
                            break
                        }
                        val retryable503 = api != null &&
                            api.httpStatus == 503 &&
                            api.retryable == true
                        if (retryable503 && retryAttempt < MAX_BATCH_503_RETRIES) {
                            retryAttempt += 1
                            val waitSeconds = (api?.retryAfterSeconds ?: 1L)
                                .coerceIn(0L, MAX_BATCH_RETRY_WAIT_SECONDS)
                            retrySleeper(waitSeconds * 1000L)
                            continue
                        }
                        if (api != null && api.httpStatus == 409) {
                            // 幂等键冲突：不执行写、不自动重试；用户重试视为新动作换新 key
                            forgetIdempotencyKey(chunk)
                        } else if (api != null && api.httpStatus != null && api.httpStatus < 500 && !retryable503) {
                            forgetIdempotencyKey(chunk)
                        }
                        val message = UiCopy.errorText(error, "批量取消收藏失败")
                        for (id in chunk) failed[id] = message
                        batchHandled = true
                        break
                    }
                }
                if (batchHandled) continue

                // 回退：逐条 DELETE（限并发）；只按 removed===true 计为删除，false/null 交给刷新对账
                val gate = Semaphore(MAX_REMOVE_CONCURRENCY)
                coroutineScope {
                    for (id in chunk) {
                        launch {
                            gate.acquire()
                            try {
                                meRepo.removeFavorite(id).fold(
                                    onSuccess = { response ->
                                        synchronized(removedIds) {
                                            if (response.removed == true) {
                                                removedIds.add(id)
                                            } else {
                                                unchangedIds.add(id)
                                            }
                                        }
                                    },
                                    onFailure = { e ->
                                        synchronized(failed) {
                                            failed[id] = UiCopy.errorText(e, "取消收藏失败")
                                        }
                                    },
                                )
                            } finally {
                                gate.release()
                            }
                        }
                    }
                }
            }

            val serverTotal = authoritativeTotal
            _state.update { cur ->
                val removedOnPage = removedIds.count { id -> cur.favItems.any { it.articleId == id } }
                val stillRemoving = cur.favRemoving - targets.toSet()
                cur.copy(
                    favItems = cur.favItems.filter { it.articleId !in removedIds },
                    favTotal = serverTotal ?: (cur.favTotal - removedOnPage).coerceAtLeast(0),
                    favTotalScope = if (serverTotal != null) PageScopes.EXACT else cur.favTotalScope,
                    favSelected = cur.favSelected - removedIds,
                    favRemoving = stillRemoving,
                    favBusy = stillRemoving.isNotEmpty(),
                    favRemoveFailed = cur.favRemoveFailed + failed,
                    favRemoveInvalid = cur.favRemoveInvalid + invalid,
                )
            }
            val failedCount = failed.size
            val invalidCount = invalid.size
            val unchangedCount = unchangedIds.size
            emitEvent(
                when {
                    failedCount > 0 && removedIds.isEmpty() && invalidCount == 0 && unchangedCount == 0 ->
                        "取消收藏失败 $failedCount 条，可点击重试"
                    failedCount > 0 && removedIds.isNotEmpty() ->
                        "已取消收藏 ${removedIds.size} 条，$failedCount 条失败可重试"
                    failedCount > 0 -> "取消收藏失败 $failedCount 条，可点击重试"
                    removedIds.isNotEmpty() && invalidCount > 0 ->
                        "已取消收藏 ${removedIds.size} 条，$invalidCount 项无效或未变更"
                    removedIds.isNotEmpty() && unchangedCount > 0 ->
                        "已取消收藏 ${removedIds.size} 条，$unchangedCount 条已不存在"
                    removedIds.isNotEmpty() -> "已取消收藏 ${removedIds.size} 条"
                    invalidCount > 0 -> "有 $invalidCount 项无效或未变更，未执行删除"
                    unchangedCount > 0 -> "收藏记录未变更（服务端已不存在）"
                    else -> "收藏记录未变更"
                },
            )
            // 删除会改变 OFFSET：成功或服务端未变更（含 results 缺失但有 favorite_total 真值）时刷新当前有效页
            if (removedIds.isNotEmpty() || unchangedIds.isNotEmpty() || (resultsMissing && serverTotal != null)) {
                val after = _state.value
                val lastPage = totalPages(after.favTotal, after.favPageSize)
                val validPage = after.favPage.coerceAtMost(lastPage)
                _state.update {
                    it.copy(
                        favPendingPage = validPage,
                        favPendingPageSize = after.favPageSize,
                        favError = null,
                        favErrorPhase = null,
                    )
                }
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
        _state.update { it.copy(histLoading = true, histError = null, histErrorPhase = null) }
        histJob = scope().launch {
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
                                histTotalScope = page.totalScope,
                                histHasMore = page.hasMore ?: page.pageMeta.effectiveHasMore(page.count),
                                histLoading = false,
                                histError = null,
                                histErrorPhase = null,
                            )
                        }
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            histLoading = false,
                            histError = UiCopy.errorText(e, "加载历史失败"),
                            histErrorPhase = UiCopy.phaseOf(e),
                        )
                    }
                },
            )
        }
    }

    fun changeHistPage(page: Int) {
        val s = _state.value
        val pages = histLastPage(s)
        if (page < 1 || page > pages || page == s.histPage) return
        _state.update { it.copy(histPage = page) }
        persistNav()
        loadHistory()
    }

    fun changeHistPageSize(size: Int) {
        val s = _state.value
        if (size !in PAGE_SIZES || size == s.histPageSize) return
        _state.update { it.copy(histPageSize = size, histPage = 1) }
        persistNav()
        loadHistory()
    }

    fun clearHistory() {
        if (_state.value.histBusy) return
        // 作废可能在途的历史列表请求，避免清空后旧响应把列表又写回来
        histSeq++
        _state.update { it.copy(histBusy = true) }
        scope().launch {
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
                            histErrorPhase = null,
                        )
                    }
                    emitEvent("浏览历史已清空")
                },
                onFailure = { e ->
                    _state.update { it.copy(histLoading = false, histBusy = false) }
                    emitEvent("清空失败：${UiCopy.errorText(e, "请稍后重试")}")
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
        scope().launch {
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
                    val msg = "读取设置失败：${UiCopy.errorText(e, "请稍后重试")}"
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
        scope().launch {
            meRepo.industries().fold(
                onSuccess = { list ->
                    _state.update {
                        it.copy(industries = list, industriesLoaded = true, industriesError = null)
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(industriesError = "关注领域加载失败：${UiCopy.errorText(e, "请稍后重试")}")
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
        scope().launch {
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
                    emitEvent("保存失败：${UiCopy.errorText(e, "请稍后重试")}")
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
        scope().launch {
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
                        it.copy(pwdSubmitting = false, pwdError = UiCopy.errorText(e, "修改密码失败"))
                    }
                },
            )
        }
    }

    // ---------------- 退出登录 ----------------

    fun logout() {
        if (loggingOut) return
        loggingOut = true
        scope().launch {
            authRepo.logout()
            // 显式退出登录才清本设备搜索历史；入口角色不匹配/401 仍保留设备历史
            prefs.clearSearchHistory()
            prefs.notifyLastUnread = 0
            emitEvent("已退出登录", loggedOut = true)
            loggingOut = false
        }
    }
}
