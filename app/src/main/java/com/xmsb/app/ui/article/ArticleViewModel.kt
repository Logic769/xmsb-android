package com.xmsb.app.ui.article

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.model.ArticleChecklist
import com.xmsb.app.data.model.ArticleDetail
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.TagDef
import com.xmsb.app.data.repo.ArticleQuery
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.ui.common.UiCopy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * 公告详情 VM（对齐 insight-web ArticleView）：
 * - GET /v1/articles/{id}；次要信息（标签词表 / 同分类 5 条 / 已有清单）失败不影响正文
 * - 收藏 POST/DELETE /v1/me/favorites（乐观按钮 busy，失败给错误提示）
 * - 清单：仅 project_application 适用；GET 404 → 无；管理员可 POST 生成 / force 重新生成；
 *   生成成功作废在途的初始 GET（与网页 checklistRequestId 同逻辑）
 */
class ArticleViewModel(
    private val repo: ArticleRepository,
    val articleId: String,
    private val isAdmin: Boolean,
    private val scopeProvider: (() -> CoroutineScope)? = null,
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    data class UiState(
        val loading: Boolean = true,
        val error: String? = null,
        val article: ArticleDetail? = null,
        val favorited: Boolean = false,
        val favoriteBusy: Boolean = false,
        val favoriteError: String? = null,
        val tagDefs: List<TagDef> = emptyList(),
        val related: List<ArticleSummary> = emptyList(),
        val checklist: ArticleChecklist? = null,
        val checklistApplicable: Boolean = false,
        val checklistFetching: Boolean = false,
        val checklistLoading: Boolean = false,
        val checklistError: String? = null,
        val checklistJustGenerated: Boolean = false,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var loadSeq = 0
    private var checklistSeq = 0
    private var generateSeq = 0
    private var loadJob: Job? = null

    init {
        load()
    }

    fun load() {
        loadJob?.cancel()
        loadSeq++
        checklistSeq++
        generateSeq++
        val seq = loadSeq
        _state.value = UiState(loading = true)
        loadJob = scope().launch {
            val result = repo.articleDetail(articleId)
            if (seq != loadSeq) return@launch
            result.fold(
                onSuccess = { detail ->
                    val applicable = isChecklistApplicable(detail)
                    val hasExistingList = applicable
                    _state.update {
                        it.copy(
                            loading = false,
                            error = null,
                            article = detail,
                            favorited = detail.isFavorite,
                            favoriteBusy = false,
                            favoriteError = null,
                            checklist = null,
                            checklistApplicable = applicable,
                            checklistFetching = hasExistingList,
                            checklistLoading = false,
                            checklistError = null,
                        )
                    }
                    // 浏览历史单写 owner：后端 GET /v1/articles/{id} 已记录；客户端不再 POST recordHistory
                    // （消除详情 GET 自动记录 + 客户端 POST 双写）
                    // 次要信息：标签词表（失败退回显示标签 id）
                    launch {
                        repo.tags().onSuccess { defs ->
                            if (seq == loadSeq) _state.update { it.copy(tagDefs = defs) }
                        }
                    }
                    // 同分类最新 5 条（排除自身）；失败整块不展示
                    val category = detail.category?.trim().orEmpty()
                    if (category.isNotEmpty()) {
                        launch {
                            repo.listArticles(
                                ArticleQuery(category = category, sort = "published_desc", limit = 6, offset = 0),
                            ).onSuccess { page ->
                                if (seq == loadSeq) {
                                    val rel = page.items
                                        .filter { it.articleId != detail.articleId }
                                        .take(5)
                                    _state.update { it.copy(related = rel) }
                                }
                            }
                        }
                    }
                    // 已有清单：仅适用文章才请求（不适用直接不发，避免必然的 404）
                    if (applicable) {
                        val cSeq = checklistSeq
                        launch {
                            repo.checklist(articleId).fold(
                                onSuccess = { existing ->
                                    if (seq == loadSeq && cSeq == checklistSeq) {
                                        _state.update {
                                            it.copy(checklist = existing, checklistFetching = false)
                                        }
                                    }
                                },
                                onFailure = {
                                    if (seq == loadSeq && cSeq == checklistSeq) {
                                        _state.update { it.copy(checklistFetching = false) }
                                    }
                                },
                            )
                        }
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(loading = false, error = UiCopy.errorText(e, "加载公告详情失败"))
                    }
                },
            )
        }
    }

    fun toggleFavorite() {
        val s = _state.value
        val detail = s.article ?: return
        if (s.favoriteBusy) return
        val next = !s.favorited
        val targetId = detail.articleId
        _state.update { it.copy(favoriteBusy = true, favoriteError = null) }
        scope().launch {
            val result = if (next) repo.addFavorite(targetId) else repo.removeFavorite(targetId)
            if (_state.value.article?.articleId != targetId) return@launch
            result.fold(
                onSuccess = { response ->
                    // 以服务端 favorite 结果为准；旧接口缺失时回退请求意图
                    val confirmed = response.favorite
                    _state.update { it.copy(favorited = confirmed, favoriteBusy = false, favoriteError = null) }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(favoriteBusy = false, favoriteError = UiCopy.errorText(e, "收藏操作失败"))
                    }
                },
            )
        }
    }

    /** 管理员按需生成 / 重新生成清单（POST force）。成功作废在途的初始 GET。 */
    fun generateChecklist(force: Boolean) {
        val s = _state.value
        val detail = s.article ?: return
        if (s.checklistLoading) return
        val targetId = detail.articleId
        val gSeq = ++generateSeq
        _state.update { it.copy(checklistLoading = true, checklistError = null) }
        scope().launch {
            val result = repo.generateChecklist(targetId, force)
            if (gSeq != generateSeq || _state.value.article?.articleId != targetId) return@launch
            result.fold(
                onSuccess = { checklist ->
                    checklistSeq++
                    _state.update {
                        it.copy(
                            checklist = checklist,
                            checklistFetching = false,
                            checklistLoading = false,
                            checklistError = null,
                            checklistApplicable = true,
                            checklistJustGenerated = true,
                        )
                    }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            checklistLoading = false,
                            checklistError = UiCopy.errorText(e, "申报清单生成失败"),
                            checklistJustGenerated = false,
                        )
                    }
                },
            )
        }
    }

    /** 主载荷（含 justGenerated）已下发给页面：复位标记，避免之后重载模板时再次自动弹窗。 */
    fun consumeJustGenerated() {
        if (_state.value.checklistJustGenerated) {
            _state.update { it.copy(checklistJustGenerated = false) }
        }
    }

    fun canGenerate(state: UiState = _state.value): Boolean {
        val detail = state.article ?: return false
        return canGenerateChecklist(detail, state.checklistApplicable)
    }

    fun checklistPayload(state: UiState = _state.value): ChecklistPayload =
        buildChecklistPayload(
            checklist = state.checklist,
            applicable = state.checklistApplicable,
            canGenerate = canGenerate(state),
            fetching = state.checklistFetching,
            loading = state.checklistLoading,
            error = state.checklistError,
            isAdmin = isAdmin,
            justGenerated = state.checklistJustGenerated,
        )

    fun payload(state: UiState = _state.value): ArticlePayload? {
        val detail = state.article ?: return null
        return buildArticlePayload(
            detail = detail,
            tagDefs = state.tagDefs,
            related = state.related,
            checklist = checklistPayload(state),
            favorited = state.favorited,
        )
    }

    companion object {
        fun factory(container: AppContainer, articleId: String): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                val isAdmin = container.prefs.readUser(container.json)?.isAdminRole == true
                ArticleViewModel(container.articleRepository, articleId, isAdmin)
            }
        }
    }
}
