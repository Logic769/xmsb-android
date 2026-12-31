package com.xmsb.app.ui.home

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.widget.NestedScrollView
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.viewpager.widget.PagerAdapter
import com.flyco.tablayout.listener.OnTabSelectListener
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.constants.Categories
import com.xmsb.app.constants.SourceNames
import com.xmsb.app.data.model.ArticleSummary
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.databinding.FragmentHomeBinding
import com.xmsb.app.databinding.ItemFeedArticleBinding
import com.xmsb.app.databinding.ItemHomeDistBinding
import com.xmsb.app.databinding.ItemHomeRecBinding
import com.xmsb.app.databinding.ItemHomeTodoBinding
import com.xmsb.app.ui.common.applyValueBadge
import com.xmsb.app.ui.common.UiAnnouncer
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.scaleSelectedTab
import com.xmsb.app.ui.main.MainActivity
import com.xmsb.app.util.displayPublishedAt
import com.xmsb.app.util.dp
import com.xmsb.app.util.dpInt
import com.xmsb.app.util.formatRelativeTime
import com.xmsb.app.util.isHighValue
import com.xmsb.app.util.NetworkWatcher
import com.xmsb.app.util.valuePercent
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!

    private var autoRefreshJob: Job? = null
    private var renderedLatest: List<ArticleSummary>? = null
    private var renderedTodos: List<TodoItem>? = null
    private var renderedRecs: List<ArticleSummary>? = null
    private var renderedDistribution: List<HomeViewModel.DistributionItem>? = null
    private var renderedDistTotal: Int = -1
    private var homeTab: Int = 0
    private var suppressHomeTab: Boolean = false
    private val stateAnnouncer = UiAnnouncer()
    private var networkWatcher: NetworkWatcher? = null

    // fragment 基础包没有 viewModels 委托（fragment-ktx 未引入），显式构造 ViewModelProvider
    private val viewModel: HomeViewModel by lazy {
        ViewModelProvider(
            this,
            HomeViewModel.factory((requireActivity().application as App).container),
        )[HomeViewModel::class.java]
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding

        // IT之家同款固定频道条：最新 / 推荐 / 概览（分组显隐，全部功能保留；数据一次加载）
        val homeTabs = arrayOf("最新", "推荐", "概览")
        b.homeTabPager.adapter = object : PagerAdapter() {
            override fun getCount(): Int = homeTabs.size

            override fun instantiateItem(container: ViewGroup, position: Int): Any {
                val placeholder = View(container.context)
                container.addView(placeholder)
                return placeholder
            }

            override fun destroyItem(container: ViewGroup, position: Int, obj: Any) {
                container.removeView(obj as View)
            }

            override fun isViewFromObject(view: View, obj: Any): Boolean = view === obj
        }
        b.homeTabBar.setViewPager(b.homeTabPager, homeTabs)
        val prefs = (requireActivity().application as App).container.prefs
        // 旋转/配置变更优先用 Bundle；进程被回收后从启动器重进时 Bundle 为空，回退本地记忆的频道
        val savedTab = savedInstanceState?.getInt(KEY_HOME_TAB, -1)?.takeIf { it in homeTabs.indices }
        homeTab = (savedTab ?: prefs.homeTab).coerceIn(0, homeTabs.size - 1)
        suppressHomeTab = true
        b.homeTabBar.setCurrentTab(homeTab)
        suppressHomeTab = false
        applyHomeTab(homeTab)
        scaleSelectedTab(b.homeTabBar, homeTab)
        b.homeTabBar.setOnTabSelectListener(object : OnTabSelectListener {
            override fun onTabSelect(tabId: Int) {
                if (suppressHomeTab) return
                homeTab = tabId.coerceIn(0, homeTabs.size - 1)
                prefs.homeTab = homeTab
                // 占位 ViewPager 为 INVISIBLE，Flyco 依赖的平滑滚动 onPageScrolled 不会推进；
                // 显式同步 Flyco 的选中索引并重绘指示器（分类页同理由 syncTabTo 完成）
                suppressHomeTab = true
                try {
                    b.homeTabBar.setCurrentTab(homeTab, false)
                } finally {
                    suppressHomeTab = false
                }
                b.homeTabBar.invalidate()
                applyHomeTab(homeTab)
                renderActiveLists(viewModel.state.value)
                scaleSelectedTab(b.homeTabBar, homeTab)
                b.svHome.scrollTo(0, 0)
            }

            override fun onTabReselect(tabId: Int) = Unit
        })

        b.swipeRefresh.setColorSchemeResources(R.color.ithome_red)
        b.swipeRefresh.setOnRefreshListener {
            val started = viewModel.load(force = true)
            if (!started) b.swipeRefresh.isRefreshing = false
        }
        b.tvError.setOnClickListener { retryFailedBlocks() }
        b.tvLatestEmpty.setOnClickListener { viewModel.retryBlock(HomeViewModel.Block.LATEST) }
        b.tvRecEmpty.setOnClickListener { viewModel.retryBlock(HomeViewModel.Block.RECOMMENDATIONS) }
        b.tvTodoEmpty.setOnClickListener { viewModel.retryBlock(HomeViewModel.Block.TODOS) }
        b.tvDistEmpty.setOnClickListener { viewModel.retryBlock(HomeViewModel.Block.DISTRIBUTION) }
        // 列表滚离顶部：顶栏按 IT之家 appbar_elevation 抬升投影
        b.svHome.setOnScrollChangeListener(object : NestedScrollView.OnScrollChangeListener {
            override fun onScrollChange(v: NestedScrollView, scrollX: Int, scrollY: Int, oldScrollX: Int, oldScrollY: Int) {
                mainActivity().setTopBarElevated(scrollY > dp(4f))
            }
        })

        b.cardToday.setOnClickListener { mainActivity().openCategory(null) }
        b.cardHigh.setOnClickListener { mainActivity().openCategory(null) }
        b.cardPending.setOnClickListener { mainActivity().openTodo() }
        b.tvTodoMore.setOnClickListener { mainActivity().openTodo() }
        b.tvLatestMore.setOnClickListener { mainActivity().openCategory(null) }
        b.tvRecMore.setOnClickListener { mainActivity().openSearch() }
        b.tileCategory.setOnClickListener { mainActivity().openCategory(null) }
        b.tileSearch.setOnClickListener { mainActivity().openSearch() }
        b.tileChecklist.setOnClickListener { mainActivity().openCategory("project_application") }
        b.tileProfile.setOnClickListener { mainActivity().openProfile() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) {
            startAutoRefresh()
            syncTopBarElevation()
            if (networkWatcher == null) {
                networkWatcher = NetworkWatcher(requireContext()) { retryFailedBlocks() }
            }
            networkWatcher?.start()
        }
    }

    override fun onPause() {
        networkWatcher?.stop()
        super.onPause()
        stopAutoRefresh()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            stopAutoRefresh()
        } else {
            syncTopBarElevation()
            if (isResumed) startAutoRefresh()
        }
    }

    private fun syncTopBarElevation() {
        val sv = _binding?.svHome ?: return
        mainActivity().setTopBarElevated(sv.scrollY > dp(4f))
    }

    override fun onDestroyView() {
        stopAutoRefresh()
        networkWatcher?.stop()
        networkWatcher = null
        _binding?.let { b ->
            b.homeTabBar.setOnTabSelectListener(null)
            b.homeTabPager.adapter = null
        }
        suppressHomeTab = false
        renderedLatest = null
        renderedTodos = null
        renderedRecs = null
        renderedDistribution = null
        renderedDistTotal = -1
        _binding = null
        super.onDestroyView()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_HOME_TAB, homeTab)
    }

    private fun applyHomeTab(tab: Int) {
        val b = _binding ?: return
        b.llGroupLatest.visibility = if (tab == 0) View.VISIBLE else View.GONE
        b.llGroupRecommend.visibility = if (tab == 1) View.VISIBLE else View.GONE
        b.llGroupOverview.visibility = if (tab == 2) View.VISIBLE else View.GONE
    }

    /** 前台可见时每 5 分钟自动刷新（对齐网页端 REFRESH_INTERVAL_MS）。 */
    private fun startAutoRefresh() {
        stopAutoRefresh()
        autoRefreshJob = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                viewModel.load()
                delay(REFRESH_INTERVAL_MS)
            }
        }
    }

    private fun stopAutoRefresh() {
        autoRefreshJob?.cancel()
        autoRefreshJob = null
    }

    private fun mainActivity(): MainActivity = requireActivity() as MainActivity

    /** 离线恢复后只重试失败区块，不重跑已成功区块。 */
    private fun retryFailedBlocks() {
        val st = viewModel.state.value
        if (st.latestFailed) viewModel.retryBlock(HomeViewModel.Block.LATEST)
        if (st.recommendationsFailed) viewModel.retryBlock(HomeViewModel.Block.RECOMMENDATIONS)
        if (st.todosFailed) viewModel.retryBlock(HomeViewModel.Block.TODOS)
        if (st.distributionFailed) viewModel.retryBlock(HomeViewModel.Block.DISTRIBUTION)
    }

    private fun render(state: HomeViewModel.UiState) {
        val b = _binding ?: return
        if (!state.loading) b.swipeRefresh.isRefreshing = false

        if (state.error != null) {
            b.tvError.visibility = View.VISIBLE
            b.tvError.text = state.error
            if (stateAnnouncer.shouldAnnounce(state.error)) b.tvError.announceForAccessibility(state.error)
        } else {
            b.tvError.visibility = View.GONE
        }

        b.tvRefreshInfo.text = if (state.refreshedAt != null) {
            "政策情报与项目申报 · 更新于 ${state.refreshedAt}"
        } else {
            "政策情报与项目申报信息总览"
        }

        val placeholder = "—"
        b.tvStatToday.text =
            if (state.latestLoaded && state.todayCount != null) state.todayCount.toString() else placeholder
        b.tvStatHigh.text =
            if (state.latestLoaded && state.highRelevanceCount != null) state.highRelevanceCount.toString() else placeholder
        b.tvStatPending.text =
            if (state.todosLoaded && state.pendingCount != null) state.pendingCount.toString() else placeholder

        val latestNote = when {
            state.latest.isEmpty() && state.latestLoading -> "正在加载…"
            state.latest.isEmpty() && state.latestFailed -> "最新公告加载失败，点击重试或下拉刷新"
            state.latest.isEmpty() && !state.latestLoaded -> "正在加载…"
            state.latest.isEmpty() -> "暂无公告"
            state.latestFailed -> UiCopy.staleText(state.latestUpdatedAt, "最新公告更新失败")
            else -> ""
        }
        b.tvLatestEmpty.text = latestNote
        b.tvLatestEmpty.visibility = if (latestNote.isEmpty()) View.GONE else View.VISIBLE
        b.tvLatestEmpty.isClickable = state.latestFailed
        b.tvLatestEmpty.isFocusable = state.latestFailed
        b.tvLatestEmpty.contentDescription = if (state.latestFailed) "$latestNote，点击重试" else latestNote

        val todoNote = when {
            state.todos.isEmpty() && state.todosLoading -> "正在加载…"
            state.todos.isEmpty() && state.todosFailed -> "待办加载失败，点击重试"
            state.todos.isEmpty() && !state.todosLoaded -> "正在加载…"
            state.todos.isEmpty() -> "暂无待办申报事项"
            state.todosFailed -> UiCopy.staleText(state.todosUpdatedAt, "待办更新失败")
            else -> ""
        }
        b.tvTodoEmpty.text = todoNote
        b.tvTodoEmpty.visibility = if (todoNote.isEmpty()) View.GONE else View.VISIBLE
        b.tvTodoEmpty.isClickable = state.todosFailed
        b.tvTodoEmpty.isFocusable = state.todosFailed
        b.tvTodoEmpty.contentDescription = if (state.todosFailed) "$todoNote，点击重试" else todoNote

        // Top10 推荐
        b.tvRecMore.visibility = if (state.recommendations.isNotEmpty()) View.VISIBLE else View.GONE
        val hintBase =
            if (state.personalized) "按你的关注领域、收藏与浏览记录排序" else "按内容质量与新鲜度排序"
        b.tvRecHint.text = if (state.recommendations.isNotEmpty()) {
            "$hintBase（共 ${state.recommendations.size} 条）"
        } else {
            hintBase
        }
        val recNote = when {
            state.recommendations.isEmpty() && state.recommendationsLoading -> "正在加载…"
            state.recommendations.isEmpty() && state.recommendationsFailed -> "推荐内容加载失败，点击重试"
            state.recommendations.isEmpty() && !state.recommendationsLoaded -> "正在加载…"
            state.recommendations.isEmpty() -> "暂无推荐内容"
            state.recommendationsFailed -> UiCopy.staleText(state.recommendationsUpdatedAt, "推荐更新失败")
            else -> ""
        }
        b.tvRecEmpty.text = recNote
        b.tvRecEmpty.visibility = if (recNote.isEmpty()) View.GONE else View.VISIBLE
        b.tvRecEmpty.isClickable = state.recommendationsFailed
        b.tvRecEmpty.isFocusable = state.recommendationsFailed
        b.tvRecEmpty.contentDescription = if (state.recommendationsFailed) "$recNote，点击重试" else recNote

        val distNote = when {
            state.distribution.isEmpty() && state.distributionLoading -> "正在加载…"
            state.distribution.isEmpty() && state.distributionFailed -> "分类分布加载失败，点击重试"
            state.distribution.isEmpty() && !state.distributionLoaded -> "正在加载…"
            state.distribution.isEmpty() -> "暂无分类统计"
            state.distributionFailed -> UiCopy.staleText(state.distributionUpdatedAt, "分类分布更新失败")
            else -> ""
        }
        b.tvDistEmpty.text = distNote
        b.tvDistEmpty.visibility = if (distNote.isEmpty()) View.GONE else View.VISIBLE
        b.tvDistEmpty.isClickable = state.distributionFailed
        b.tvDistEmpty.isFocusable = state.distributionFailed
        b.tvDistEmpty.contentDescription = if (state.distributionFailed) "$distNote，点击重试" else distNote

        renderActiveLists(state)
    }

    /** 仅重建当前可见频道的动态列表，切换频道时再按需补建隐藏分组。 */
    private fun renderActiveLists(state: HomeViewModel.UiState) {
        val b = _binding ?: return
        when (homeTab) {
            0 -> {
                // 最新公告（资讯流优先；有旧数据时失败不清空）
                if (state.latest != renderedLatest) {
                    renderedLatest = state.latest
                    b.llLatest.removeAllViews()
                    val inflater = LayoutInflater.from(requireContext())
                    for (item in state.latest) {
                        val itemB = ItemFeedArticleBinding.inflate(inflater, b.llLatest, false)
                        bindLatest(itemB, item)
                        b.llLatest.addView(itemB.root)
                    }
                }
            }
            1 -> {
                if (state.recommendations != renderedRecs) {
                    renderedRecs = state.recommendations
                    b.llRecommendations.removeAllViews()
                    val inflater = LayoutInflater.from(requireContext())
                    state.recommendations.forEachIndexed { index, item ->
                        val itemB = ItemHomeRecBinding.inflate(inflater, b.llRecommendations, false)
                        bindRecommendation(itemB, index, item)
                        b.llRecommendations.addView(itemB.root)
                    }
                }
                // 公告分类分布
                if (state.distribution != renderedDistribution || state.totalArticles != renderedDistTotal) {
                    renderedDistribution = state.distribution
                    renderedDistTotal = state.totalArticles
                    b.llDistribution.removeAllViews()
                    val inflater = LayoutInflater.from(requireContext())
                    for (item in state.distribution) {
                        val itemB = ItemHomeDistBinding.inflate(inflater, b.llDistribution, false)
                        itemB.tvName.text = item.name.ifBlank { item.id }
                        val percent = if (state.totalArticles > 0) {
                            Math.round(item.count * 100.0 / state.totalArticles).toInt().coerceIn(0, 100)
                        } else {
                            0
                        }
                        itemB.pbBar.progress = percent
                        itemB.tvCount.text = item.count.toString()
                        itemB.root.setOnClickListener { mainActivity().openCategory(item.id) }
                        b.llDistribution.addView(itemB.root)
                    }
                }
            }
            2 -> {
                // 近期申报截止
                if (state.todos != renderedTodos) {
                    renderedTodos = state.todos
                    b.llTodos.removeAllViews()
                    val inflater = LayoutInflater.from(requireContext())
                    for (item in state.todos) {
                        val itemB = ItemHomeTodoBinding.inflate(inflater, b.llTodos, false)
                        bindTodo(itemB, item)
                        b.llTodos.addView(itemB.root)
                    }
                }
            }
        }
    }

    private fun bindLatest(itemB: ItemFeedArticleBinding, item: ArticleSummary) {
        val ctx = requireContext()
        itemB.tvTitle.text = item.title.ifBlank { "（无标题）" }
        val metaParts = mutableListOf<String>()
        if (!item.category.isNullOrBlank()) metaParts += Categories.name(item.category)
        metaParts += SourceNames.name(item.source)
        metaParts += formatRelativeTime(displayPublishedAt(item.publishedAt, item.publishedAtUtc))
        itemB.tvMeta.text = metaParts.joinToString(" · ")
        val percent = valuePercent(item.valueScore, item.relevanceScore)
        applyValueBadge(itemB.tvScore, percent, item.valueBand)
        val reason = item.relevanceReason?.trim().orEmpty()
        if (isHighValue(percent, item.valueBand) && reason.isNotEmpty()) {
            itemB.tvSummary.visibility = View.VISIBLE
            itemB.tvSummary.text = "AI 摘要 · $reason"
        } else {
            itemB.tvSummary.visibility = View.GONE
        }
        itemB.root.setOnClickListener { mainActivity().openArticle(item.articleId, item.title) }
        // 纯文本列表项，不展示评论等无关占位
        itemB.root.contentDescription = item.title.ifBlank { "公告" }
    }

    private fun bindTodo(itemB: ItemHomeTodoBinding, item: TodoItem) {
        itemB.tvTitle.text = item.title.ifBlank { "（无标题）" }
        itemB.tvDeadline.text = "截止 ${item.deadline}"
        val urgent = item.daysLeft <= 3
        val color = ContextCompat.getColor(
            requireContext(),
            if (urgent) R.color.ithome_red else R.color.score_high,
        )
        itemB.tvDaysLeft.setTextColor(color)
        itemB.tvDaysLeft.text = if (item.daysLeft == 0) "今天截止" else "剩 ${item.daysLeft} 天"
        // IT之家 BorderTextView 风格：透明底 + 1dp 描边 + 圆角 2dp 小标签
        itemB.tvDaysLeft.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(2f)
            setColor(Color.TRANSPARENT)
            setStroke(dpInt(1f), color)
        }
        itemB.root.setOnClickListener { mainActivity().openArticle(item.articleId, item.title) }
    }

    private fun bindRecommendation(itemB: ItemHomeRecBinding, index: Int, item: ArticleSummary) {
        val ctx = requireContext()
        itemB.tvRank.text = (index + 1).toString()
        itemB.tvRank.setTextColor(
            ContextCompat.getColor(ctx, if (index < 3) R.color.ithome_red else R.color.additional_text),
        )
        itemB.tvTitle.text = item.title.ifBlank { "（无标题）" }

        val metaParts = mutableListOf<String>()
        if (!item.category.isNullOrBlank()) metaParts += Categories.name(item.category)
        metaParts += SourceNames.name(item.source)
        metaParts += formatRelativeTime(displayPublishedAt(item.publishedAt, item.publishedAtUtc))
        itemB.tvMeta.text = metaParts.joinToString(" · ")

        val percent = valuePercent(item.valueScore, item.relevanceScore)
        applyValueBadge(itemB.tvScore, percent, item.valueBand)

        val reason = item.relevanceReason?.trim().orEmpty()
        if (isHighValue(percent, item.valueBand) && reason.isNotEmpty()) {
            itemB.tvSummary.visibility = View.VISIBLE
            val label = "AI 摘要 · "
            val text = SpannableString(label + reason)
            text.setSpan(
                ForegroundColorSpan(ContextCompat.getColor(ctx, R.color.ithome_red)),
                0,
                label.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            text.setSpan(StyleSpan(Typeface.BOLD), 0, label.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            itemB.tvSummary.text = text
        } else {
            itemB.tvSummary.visibility = View.GONE
        }
        itemB.root.setOnClickListener { mainActivity().openArticle(item.articleId, item.title) }
    }

    companion object {
        private const val REFRESH_INTERVAL_MS = 5 * 60 * 1000L
        private const val KEY_HOME_TAB = "home_selected_tab"
    }
}
