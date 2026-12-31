package com.xmsb.app.ui.home

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.constants.Categories
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.data.repo.ArticleQuery
import com.xmsb.app.data.repo.ArticleRepository
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.util.dayPart
import com.xmsb.app.util.formatClockTime
import com.xmsb.app.util.isHighValue
import com.xmsb.app.util.isYmd
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.joda.time.LocalDate

/**
 * 首页：3 统计卡 + 近期申报截止 + 推荐 Top10 + 分类分布。
 * 四个区块各自独立加载与发布：公告列表先到先显示，慢推荐/待办不阻塞首屏；
 * 失败保留旧区块并标记更新时间，支持只重试失败区块（不重跑全部 API）。
 */
class HomeViewModel(
    private val repo: ArticleRepository,
    private val scopeProvider: (() -> CoroutineScope)? = null,
    private val elapsedMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val clockText: () -> String = { formatClockTime() },
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    enum class Block { LATEST, RECOMMENDATIONS, TODOS, DISTRIBUTION }

    data class DistributionItem(val id: String, val name: String, val count: Int)

    data class UiState(
        val initialLoaded: Boolean = false,
        val loading: Boolean = false,
        val todayCount: Int? = null,
        val highRelevanceCount: Int? = null,
        val pendingCount: Int? = null,
        val todoTotal: Int = 0,
        val todos: List<TodoItem> = emptyList(),
        val todosFailed: Boolean = false,
        val todosLoading: Boolean = false,
        val todosLoaded: Boolean = false,
        val todosError: String? = null,
        val todosUpdatedAt: String? = null,
        val latest: List<ArticleSummary> = emptyList(),
        val latestFailed: Boolean = false,
        val latestLoading: Boolean = false,
        val latestLoaded: Boolean = false,
        val latestError: String? = null,
        val latestUpdatedAt: String? = null,
        val recommendations: List<ArticleSummary> = emptyList(),
        val personalized: Boolean = false,
        val recommendationsFailed: Boolean = false,
        val recommendationsLoading: Boolean = false,
        val recommendationsLoaded: Boolean = false,
        val recommendationsError: String? = null,
        val recommendationsUpdatedAt: String? = null,
        val distribution: List<DistributionItem> = emptyList(),
        val distributionFailed: Boolean = false,
        val distributionLoading: Boolean = false,
        val distributionLoaded: Boolean = false,
        val distributionError: String? = null,
        val distributionUpdatedAt: String? = null,
        val totalArticles: Int = 0,
        val refreshedAt: String? = null,
        val error: String? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    /** 保护 activeBlocks/blockSeq/blockJobs/lastAttemptAt 的跨线程读写（协程运行在 Dispatchers.Default）。 */
    private val lock = Any()
    private var lastAttemptAt = 0L
    private val blockJobs = mutableMapOf<Block, Job>()
    private val blockSeq = mutableMapOf<Block, Int>()
    private val activeBlocks = mutableSetOf<Block>()

    private fun isCurrentSeq(block: Block, seq: Int): Boolean = synchronized(lock) {
        (blockSeq[block] ?: 0) == seq
    }

    /** 是否真正发起了加载（已在途或 TTL 内返回 false，给下拉刷新收指示器用）。 */
    fun load(force: Boolean = false): Boolean {
        val now = elapsedMs()
        synchronized(lock) {
            if (!force && activeBlocks.isNotEmpty()) return false
            if (!force && _state.value.initialLoaded && lastAttemptAt != 0L && now - lastAttemptAt < LOAD_TTL_MS) {
                return false
            }
            if (force) {
                activeBlocks.toList().forEach { cancelBlock(it) }
            }
            Block.values().forEach { startBlock(it) }
            _state.update { it.copy(loading = true) }
        }
        return true
    }

    /** 只重试单个区块（公告/推荐/待办/分类分布），不重跑其它已成功区块。 */
    fun retryBlock(block: Block): Boolean {
        synchronized(lock) {
            if (block in activeBlocks) return false
            startBlock(block)
            _state.update { it.copy(loading = true) }
        }
        return true
    }

    private fun cancelBlock(block: Block) {
        synchronized(lock) {
            blockSeq[block] = (blockSeq[block] ?: 0) + 1
            blockJobs.remove(block)?.cancel()
            activeBlocks.remove(block)
        }
    }

    private fun startBlock(block: Block) {
        synchronized(lock) {
            blockJobs.remove(block)?.cancel()
            val seq = (blockSeq[block] ?: 0) + 1
            blockSeq[block] = seq
            activeBlocks.add(block)
            markBlockLoading(block)
            val job = scope().launch {
                try {
                    when (block) {
                        Block.LATEST -> fetchLatest(seq)
                        Block.RECOMMENDATIONS -> fetchRecommendations(seq)
                        Block.TODOS -> fetchTodos(seq)
                        Block.DISTRIBUTION -> fetchDistribution(seq)
                    }
                } finally {
                    finishBlock(block, seq)
                }
            }
            blockJobs[block] = job
        }
    }

    private fun markBlockLoading(block: Block) {
        _state.update { st ->
            when (block) {
                Block.LATEST -> st.copy(latestLoading = true, latestError = null)
                Block.RECOMMENDATIONS -> st.copy(recommendationsLoading = true, recommendationsError = null)
                Block.TODOS -> st.copy(todosLoading = true, todosError = null)
                Block.DISTRIBUTION -> st.copy(distributionLoading = true, distributionError = null)
            }
        }
    }

    private suspend fun fetchLatest(seq: Int) {
        val result = repo.listArticles(ArticleQuery(limit = 100, offset = 0))
        if (!isCurrentSeq(Block.LATEST, seq)) return
        result.fold(
            onSuccess = { page ->
                val today = LocalDate.now()
                val todayText = today.toString()
                val windowStart = today.minusDays(6).toString()
                val todayCount = page.items.count { dayPart(it.publishedAt) == todayText }
                val highCount = page.items.count { item ->
                    val day = dayPart(item.publishedAt)
                    isYmd(day) && day >= windowStart && day <= todayText &&
                        isHighValue(item.valueScore, item.relevanceScore, item.valueBand)
                }
                _state.update {
                    it.copy(
                        latest = page.items.take(20),
                        todayCount = todayCount,
                        highRelevanceCount = highCount,
                        totalArticles = page.total,
                        latestFailed = false,
                        latestError = null,
                        latestLoaded = true,
                        latestLoading = false,
                        latestUpdatedAt = clockText(),
                    )
                }
            },
            onFailure = { e ->
                _state.update {
                    it.copy(
                        latestFailed = true,
                        latestError = UiCopy.errorText(e, "公告列表加载失败"),
                        latestLoaded = true,
                        latestLoading = false,
                    )
                }
            },
        )
    }

    private suspend fun fetchRecommendations(seq: Int) {
        val result = repo.recommendations(10)
        if (!isCurrentSeq(Block.RECOMMENDATIONS, seq)) return
        result.fold(
            onSuccess = { rec ->
                _state.update {
                    it.copy(
                        recommendations = rec.items,
                        personalized = rec.personalized,
                        recommendationsFailed = false,
                        recommendationsError = null,
                        recommendationsLoaded = true,
                        recommendationsLoading = false,
                        recommendationsUpdatedAt = clockText(),
                    )
                }
            },
            onFailure = { e ->
                _state.update {
                    it.copy(
                        recommendationsFailed = true,
                        recommendationsError = UiCopy.errorText(e, "推荐加载失败"),
                        recommendationsLoaded = true,
                        recommendationsLoading = false,
                    )
                }
            },
        )
    }

    private suspend fun fetchTodos(seq: Int) {
        val result = repo.todos(5)
        if (!isCurrentSeq(Block.TODOS, seq)) return
        result.fold(
            onSuccess = { todo ->
                _state.update {
                    it.copy(
                        pendingCount = todo.total,
                        todoTotal = todo.total,
                        todos = todo.items,
                        todosFailed = false,
                        todosError = null,
                        todosLoaded = true,
                        todosLoading = false,
                        todosUpdatedAt = clockText(),
                    )
                }
            },
            onFailure = { e ->
                _state.update {
                    it.copy(
                        todosFailed = true,
                        todosError = UiCopy.errorText(e, "待办加载失败"),
                        todosLoaded = true,
                        todosLoading = false,
                    )
                }
            },
        )
    }

    private suspend fun fetchDistribution(seq: Int) {
        val (statsR, catsR) = coroutineScope {
            val statsD = async { repo.categoryStats() }
            val catsD = async { repo.categories() }
            statsD.await() to catsD.await()
        }
        if (!isCurrentSeq(Block.DISTRIBUTION, seq)) return
        if (statsR.isSuccess && catsR.isSuccess) {
            val nameById = catsR.getOrNull().orEmpty().associate { it.id to it.name }
            val items = statsR.getOrNull().orEmpty()
                .map {
                    DistributionItem(
                        id = it.category,
                        name = nameById[it.category] ?: Categories.name(it.category),
                        count = it.count,
                    )
                }
                .sortedByDescending { it.count }
            _state.update {
                it.copy(
                    distribution = items,
                    distributionFailed = false,
                    distributionError = null,
                    distributionLoaded = true,
                    distributionLoading = false,
                    distributionUpdatedAt = clockText(),
                )
            }
        } else {
            val e = statsR.exceptionOrNull() ?: catsR.exceptionOrNull()
            _state.update {
                it.copy(
                    distributionFailed = true,
                    distributionError = UiCopy.errorText(e, "分类分布加载失败"),
                    distributionLoaded = true,
                    distributionLoading = false,
                )
            }
        }
    }

    private fun finishBlock(block: Block, seq: Int) {
        val shouldSync = synchronized(lock) {
            if ((blockSeq[block] ?: 0) != seq) {
                false
            } else {
                activeBlocks.remove(block)
                blockJobs.remove(block)
                true
            }
        }
        if (shouldSync) syncOverall()
    }

    /**
     * 在同一把锁 + 同一状态快照内计算 loading/error/refreshedAt：
     * 避免旧实现“activeBlocks 在 update 外读取、loading 在 lambda 内读取”导致
     * loading=false 但 refreshedAt 仍为 null 的竞态窗口。
     */
    private fun syncOverall() {
        synchronized(lock) {
            val st = _state.value
            val failed = buildList {
                if (st.latestFailed) add("公告列表")
                if (st.recommendationsFailed) add("推荐")
                if (st.todosFailed) add("待办")
                if (st.distributionFailed) add("分类分布")
            }
            val allFailed = failed.size >= FAILED_BLOCK_COUNT
            val errorText = when {
                failed.isEmpty() -> null
                allFailed -> "数据加载失败：${failed.joinToString("、")}，点击重试"
                else -> "部分数据加载失败：${failed.joinToString("、")}，点击重试"
            }
            val anyLoaded = st.latestLoaded || st.recommendationsLoaded || st.todosLoaded || st.distributionLoaded
            val idle = activeBlocks.isEmpty()
            val refreshedAt = if (idle && failed.isEmpty()) clockText() else st.refreshedAt
            if (idle) {
                lastAttemptAt = if (allFailed) 0L else elapsedMs()
            }
            _state.update {
                it.copy(
                    initialLoaded = it.initialLoaded || anyLoaded,
                    loading = !idle,
                    error = errorText,
                    refreshedAt = refreshedAt,
                )
            }
        }
    }

    companion object {
        private const val LOAD_TTL_MS = 60_000L
        private const val FAILED_BLOCK_COUNT = 4

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { HomeViewModel(container.articleRepository) }
        }
    }
}