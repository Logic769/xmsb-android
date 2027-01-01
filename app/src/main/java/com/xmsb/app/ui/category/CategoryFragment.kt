package com.xmsb.app.ui.category

import android.app.DatePickerDialog
import android.content.res.Configuration
import android.os.Bundle
import android.view.LayoutInflater
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.viewpager.widget.PagerAdapter
import com.flyco.tablayout.listener.OnTabSelectListener
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.constants.Categories
import com.xmsb.app.constants.SourceNames
import com.xmsb.app.databinding.FragmentCategoryBinding
import com.xmsb.app.databinding.SheetCategoryFilterBinding
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.scaleSelectedTab
import com.xmsb.app.ui.main.MainActivity
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 分类浏览（M2）：
 * - 顶部 IT之家频道条：全部 / 政策类 / 项目申报类 / 资金奖补类（映射到 category；全部在最左，符合操作习惯）
 * - 状态行（条数 + 生效筛选摘要 + 无发布时间数量）+ 右侧筛选入口（有筛选时红点）
 * - 筛选底部面板：大类 / 时间范围（含自定义起止）/ 发布单位多选 / 行业单选 / 排序 / 每页条数
 * - 列表：SwipeRefresh + RecyclerView + loadMore footer；加载 / 空 / 错 / 区间无效 4 态
 */
class CategoryFragment : Fragment() {

    private var _binding: FragmentCategoryBinding? = null
    private val binding get() = _binding!!

    private var adapter: ArticleAdapter? = null
    private var emptyAction: (() -> Unit)? = null
    private var pendingCategory: String? = null
    private var hasPendingCategory = false
    /** 代码主动 setCurrentTab 同步页签时置位，避免 ViewPager 回调把页签切换再当成一次用户点击 */
    private var suppressTabCallback = false

    private var filterSheetDialog: BottomSheetDialog? = null
    private var filterSheetRebuild: (() -> Unit)? = null
    private var sheetSourcesKey: Any? = null
    private var sheetIndustriesKey: Any? = null
    private var datePickerDialog: DatePickerDialog? = null

    private val viewModel: CategoryViewModel by lazy {
        ViewModelProvider(
            this,
            CategoryViewModel.factory((requireActivity().application as App).container),
        )[CategoryViewModel::class.java]
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentCategoryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding

        // IT之家同款 Flyco SlidingTabLayout 只能通过 ViewPager 驱动：全部 + 6 个大类一一对应
        val tabs = listOf("全部") + Categories.ORDER.map { Categories.name(it) }
        // 占位 ViewPager 必须保持可测量（INVISIBLE 而非 GONE），否则宽度为 0 会让 Flyco 指示器偏移计算失真；
        // INVISIBLE 视图不接收触摸事件，无需额外触摸监听（也避免无障碍/可点击性告警）
        b.tabPager.adapter = object : PagerAdapter() {
            override fun getCount(): Int = tabs.size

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
        b.tabBar.setViewPager(b.tabPager, tabs.toTypedArray())
        b.tabBar.setOnTabSelectListener(object : OnTabSelectListener {
            override fun onTabSelect(tabId: Int) {
                if (suppressTabCallback) return
                val category = categoryOfTab(tabId)
                if (category != viewModel.state.value.filter.category) {
                    viewModel.setCategory(category)
                }
            }

            override fun onTabReselect(tabId: Int) = Unit
        })

        b.llFilterButton.setOnClickListener { openFilterSheet() }
        b.btnEmptyAction.setOnClickListener { emptyAction?.invoke() }

        val listAdapter = ArticleAdapter(
            onClick = { item -> mainActivity().openArticle(item.articleId, item.title) },
            onFooterClick = { viewModel.loadMore(fromUser = true) },
        )
        adapter = listAdapter
        b.rvList.layoutManager = LinearLayoutManager(requireContext())
        b.rvList.adapter = listAdapter
        b.rvList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                // 列表滚离顶部：顶栏按 IT之家 appbar_elevation 抬升投影
                mainActivity().setTopBarElevated(recyclerView.computeVerticalScrollOffset() > 0)
                if (dy <= 0) return
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                val total = recyclerView.adapter?.itemCount ?: return
                if (total <= 0) return
                val lastVisible = lm.findLastVisibleItemPosition()
                if (lastVisible >= total - 3) {
                    // 不在 onScrolled 回调里直接触发状态更新；post 到下一帧再提交加载更多，
                    // 避免在滚动/布局过程中修改列表状态。
                    recyclerView.post { viewModel.loadMore() }
                }
            }
        })

        b.swipeRefresh.setColorSchemeResources(R.color.ithome_red)
        b.swipeRefresh.setOnRefreshListener { viewModel.refresh() }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }

        viewModel.loadTaxonomy()
        // 首次进入：若由首页/统计卡携带目标大类创建，直接按该大类初始化（避免先请求一次“全部”）
        val initialCategory = arguments?.getString(ARG_INITIAL_CATEGORY)
        viewModel.ensureInitialized(initialCategory)

        if (hasPendingCategory) {
            val cat = pendingCategory ?: ""
            hasPendingCategory = false
            pendingCategory = null
            applyCategoryInternal(cat)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) syncTopBarElevation()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) syncTopBarElevation()
    }

    private fun syncTopBarElevation() {
        val rv = _binding?.rvList ?: return
        mainActivity().setTopBarElevated(rv.computeVerticalScrollOffset() > 0)
    }

    override fun onDestroyView() {
        runCatching { if (datePickerDialog?.isShowing == true) datePickerDialog?.dismiss() }
        datePickerDialog = null
        runCatching { if (filterSheetDialog?.isShowing == true) filterSheetDialog?.dismiss() }
        filterSheetDialog = null
        filterSheetRebuild = null
        suppressTabCallback = false
        adapter = null
        emptyAction = null
        _binding = null
        super.onDestroyView()
    }

    /** 主壳/首页跳转调用：切到指定大类（null = 全部），重置其它筛选并刷新。 */
    fun applyCategory(category: String?) {
        val target = category ?: ""
        if (!isAdded || _binding == null) {
            pendingCategory = target
            hasPendingCategory = true
            return
        }
        applyCategoryInternal(target)
    }

    private fun applyCategoryInternal(category: String) {
        syncTabTo(tabIndexOfCategory(category))
        viewModel.navigateTo(category)
    }

    /** 页签：0 = 全部，1..6 = Categories.ORDER 依次对应 */
    private fun tabIndexOfCategory(category: String): Int {
        if (category.isEmpty()) return 0
        val index = Categories.ORDER.indexOf(category)
        return if (index >= 0) index + 1 else -1
    }

    private fun categoryOfTab(index: Int): String =
        if (index <= 0) "" else Categories.ORDER.getOrElse(index - 1) { "" }

    private fun syncTabTo(tabIndex: Int) {
        val bar = _binding?.tabBar ?: return
        if (tabIndex !in 0 until bar.tabCount) return
        suppressTabCallback = true
        try {
            bar.setCurrentTab(tabIndex, false)
        } finally {
            suppressTabCallback = false
        }
        bar.invalidate()
        scaleSelectedTab(bar, tabIndex)
    }

    private fun mainActivity(): MainActivity = requireActivity() as MainActivity

    // ---------------- render ----------------

    private fun render(state: CategoryViewModel.UiState) {
        val b = _binding ?: return

        syncTabTo(tabIndexOfCategory(state.filter.category))

        val hasFilters = state.filter.hasFilters
        b.ivFilter.setColorFilter(
            ContextCompat.getColor(
                requireContext(),
                if (hasFilters) R.color.ithome_red else R.color.desc_text,
            ),
        )
        b.viewFilterDot.visibility = if (hasFilters) View.VISIBLE else View.GONE

        b.tvStatus.text = statusText(state)
        if (!state.refreshing) b.swipeRefresh.isRefreshing = false

        val showInitialProgress = state.loading && state.items.isEmpty()
        b.loadingView.visibility = if (showInitialProgress) View.VISIBLE else View.GONE

        val showEmpty =
            !showInitialProgress && state.items.isEmpty() && (state.loadedOnce || state.rangeInvalid)
        b.emptyView.visibility = if (showEmpty) View.VISIBLE else View.GONE
        if (showEmpty) {
            when {
                state.rangeInvalid -> {
                    b.tvEmptyTitle.text = "时间范围无效"
                    b.tvEmptyDesc.text = "开始日期不能晚于结束日期，请调整后重试"
                    setEmptyAction("调整筛选") { openFilterSheet() }
                }
                state.error != null -> {
                    val presentation = UiCopy.present(
                        loading = false,
                        hasContent = false,
                        error = null,
                        errorMessage = state.error,
                        errorPhase = state.errorPhase,
                    )
                    b.tvEmptyTitle.text = presentation.title
                    b.tvEmptyDesc.text = presentation.description
                    setEmptyAction(CATEGORY_ERROR_RETRY_LABEL) { viewModel.retry() }
                }
                else -> {
                    b.tvEmptyTitle.text = if (hasFilters) "没有符合条件的公告" else "暂无公告"
                    val summary = filterSummary(state)
                    b.tvEmptyDesc.text = if (hasFilters) {
                        "当前筛选" + (if (summary.isNotEmpty()) "：$summary" else "") +
                            "，试试放宽条件或重置筛选。"
                    } else {
                        "等下一轮抓取与分析完成后，这里会出现新的公告。"
                    }
                    if (hasFilters) {
                        setEmptyAction("重置筛选") { viewModel.resetFilters() }
                    } else {
                        clearEmptyAction()
                    }
                }
            }
        } else {
            clearEmptyAction()
        }

        val footer = when {
            state.items.isEmpty() -> ArticleAdapter.Footer.NONE
            state.loadingMore -> ArticleAdapter.Footer.LOADING
            state.loadMoreError != null -> ArticleAdapter.Footer.ERROR
            state.items.size < state.total -> ArticleAdapter.Footer.MORE
            else -> ArticleAdapter.Footer.END
        }
        val industryNames = state.industries.associate { it.id to it.name }
        // submit 内部会比对（列表 / footer / 行业名表）相同则直接 return，不会整表重绑
        adapter?.submit(state.items, footer, industryNames)

        // 筛选面板开着时，词表（发布单位/行业）若刚加载完或报错，实时刷新面板里的胶囊与提示
        val dlg = filterSheetDialog
        if (dlg != null && dlg.isShowing) {
            val sKey: Any = state.sources to state.sourcesError
            val iKey: Any = state.industries to state.industriesError
            if (sKey != sheetSourcesKey || iKey != sheetIndustriesKey) {
                sheetSourcesKey = sKey
                sheetIndustriesKey = iKey
                filterSheetRebuild?.invoke()
            }
        }
    }

    private fun setEmptyAction(label: String, action: () -> Unit) {
        val b = _binding ?: return
        emptyAction = action
        b.tvEmptyAction.text = label
        b.btnEmptyAction.visibility = View.VISIBLE
    }

    private fun clearEmptyAction() {
        val b = _binding ?: return
        emptyAction = null
        b.btnEmptyAction.visibility = View.GONE
    }

    private fun statusText(state: CategoryViewModel.UiState): String {
        if (state.loading && state.items.isEmpty()) return "正在加载公告…"
        if (state.rangeInvalid) return "时间范围无效：开始日期不能晚于结束日期，请调整后重试"
        if (state.error != null) {
            return if (state.stale) {
                "${UiCopy.staleText(state.updatedAt, "本次更新失败，当前显示上次结果")}：${state.error}"
            } else {
                "本次加载失败：${state.error}"
            }
        }
        if (!state.loadedOnce) return ""
        val summary = filterSummary(state)
        val summaryText = if (summary.isNotEmpty()) "（$summary）" else ""
        val scopedTime = state.filter.timeRange != "all"
        val undated = if (scopedTime && state.undatedExcluded > 0) {
            "，另有 ${state.undatedExcluded} 篇无发布时间未计入"
        } else {
            ""
        }
        return "共 ${state.total} 条公告$summaryText$undated"
    }

    private fun filterSummary(state: CategoryViewModel.UiState): String {
        val f = state.filter
        val parts = mutableListOf<String>()
        if (f.category.isNotEmpty()) parts += "大类 " + Categories.name(f.category)
        if (f.timeRange != "all") {
            val (from, to) = resolveRange(f)
            when {
                from.isNotEmpty() && to.isNotEmpty() -> parts += "时间 $from 至 $to"
                from.isNotEmpty() -> parts += "时间 $from 起"
                to.isNotEmpty() -> parts += "时间截至 $to"
            }
        }
        if (f.sources.isNotEmpty()) {
            val names = f.sources.map { token ->
                val stat = state.sources.firstOrNull { it.filterValue == token }
                if (stat != null) SourceNames.name(stat.source) else SourceNames.name(token)
            }
            parts += "发布单位 " + names.joinToString("、")
        }
        if (f.industry.isNotEmpty()) {
            val name = state.industries.firstOrNull { it.id == f.industry }?.name ?: f.industry
            parts += "行业 $name"
        }
        return parts.joinToString("，")
    }

    // ---------------- 筛选面板 ----------------

    private fun openFilterSheet() {
        filterSheetDialog?.dismiss()
        val sheetBinding = SheetCategoryFilterBinding.inflate(layoutInflater)
        val dialog = BottomSheetDialog(requireContext())

        val screenHeight = resources.displayMetrics.heightPixels
        dialog.setContentView(sheetBinding.root)
        dialog.behavior.peekHeight = (screenHeight * 0.9f).toInt()
        dialog.behavior.skipCollapsed = true
        dialog.setOnShowListener {
            // BottomSheet 容器测量要求 MarginLayoutParams 子类，普通 ViewGroup.LayoutParams 会 ClassCastException
            sheetBinding.root.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (screenHeight * 0.88f).toInt(),
            )
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
        dialog.setOnDismissListener {
            if (filterSheetDialog === dialog) {
                filterSheetDialog = null
                filterSheetRebuild = null
            }
        }

        var working = viewModel.state.value.filter

        fun rebuild() {
            // 每次重建都读最新状态（词表可能在面板打开后才加载完成）
            val current = viewModel.state.value

            // 大类
            sheetBinding.flCategories.removeAllViews()
            addFilterChip(sheetBinding.flCategories, "全部", working.category.isEmpty()) {
                working = working.copy(category = "")
                rebuild()
            }
            for (id in Categories.ORDER) {
                addFilterChip(sheetBinding.flCategories, Categories.name(id), working.category == id) {
                    working = working.copy(category = id)
                    rebuild()
                }
            }

            // 时间范围（切到非“自定义”时清掉上次残留的自定义起止日期）
            sheetBinding.flTimeRange.removeAllViews()
            val rangeOptions = listOf(
                "all" to "全部时间",
                "7d" to "近 7 天",
                "30d" to "近 30 天",
                "custom" to "自定义",
            )
            for ((key, label) in rangeOptions) {
                addFilterChip(sheetBinding.flTimeRange, label, working.timeRange == key) {
                    working = if (key == "custom") {
                        working.copy(timeRange = key)
                    } else {
                        working.copy(timeRange = key, customFrom = "", customTo = "")
                    }
                    rebuild()
                }
            }
            val customVisible = working.timeRange == "custom"
            sheetBinding.llCustomDate.visibility = if (customVisible) View.VISIBLE else View.GONE
            sheetBinding.tvDateFrom.text = working.customFrom.ifEmpty { "开始日期" }
            sheetBinding.tvDateFrom.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (working.customFrom.isEmpty()) R.color.hint_text else R.color.core_text,
                ),
            )
            sheetBinding.tvDateTo.text = working.customTo.ifEmpty { "结束日期" }
            sheetBinding.tvDateTo.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (working.customTo.isEmpty()) R.color.hint_text else R.color.core_text,
                ),
            )

            // 发布单位（多选；失败/为空只显示提示，不影响其他筛选）
            sheetBinding.flSources.removeAllViews()
            if (current.sources.isEmpty()) {
                sheetBinding.tvSourcesHint.visibility = View.VISIBLE
                sheetBinding.tvSourcesHint.text = current.sourcesError ?: "暂无可选发布单位"
            } else {
                if (current.sourcesError != null) {
                    sheetBinding.tvSourcesHint.visibility = View.VISIBLE
                    sheetBinding.tvSourcesHint.text = current.sourcesError
                } else {
                    sheetBinding.tvSourcesHint.visibility = View.GONE
                }
                val orderedTokens = current.sources.map { it.filterValue }
                for (stat in current.sources) {
                    val token = stat.filterValue
                    addFilterChip(
                        sheetBinding.flSources,
                        "${SourceNames.name(stat.source)}（${stat.count}）",
                        token in working.sources,
                    ) { chip ->
                        val nowSelected = !chip.isSelected
                        chip.isSelected = nowSelected
                        val set = working.sources.toMutableSet()
                        if (nowSelected) set.add(token) else set.remove(token)
                        working = working.copy(sources = orderedTokens.filter { it in set })
                    }
                }
            }

            // 行业领域（单选）
            sheetBinding.flIndustries.removeAllViews()
            addFilterChip(sheetBinding.flIndustries, "不限", working.industry.isEmpty()) {
                working = working.copy(industry = "")
                rebuild()
            }
            for (ind in current.industries) {
                addFilterChip(sheetBinding.flIndustries, ind.name, working.industry == ind.id) {
                    working = working.copy(industry = ind.id)
                    rebuild()
                }
            }
            if (current.industries.isEmpty() && !current.industriesError.isNullOrBlank()) {
                sheetBinding.tvIndustriesHint.visibility = View.VISIBLE
                sheetBinding.tvIndustriesHint.text = current.industriesError
            } else {
                sheetBinding.tvIndustriesHint.visibility = View.GONE
            }

            // 排序
            sheetBinding.flSort.removeAllViews()
            for ((key, label) in CategoryFilter.SORT_OPTIONS) {
                addFilterChip(sheetBinding.flSort, label, working.sort == key) {
                    working = working.copy(sort = key)
                    rebuild()
                }
            }

            // 每页条数
            sheetBinding.flPageSize.removeAllViews()
            for (size in CategoryFilter.PAGE_SIZES) {
                addFilterChip(sheetBinding.flPageSize, "$size 条", working.pageSize == size) {
                    working = working.copy(pageSize = size)
                    rebuild()
                }
            }
        }

        sheetBinding.tvDateFrom.setOnClickListener {
            pickDate(working.customFrom) { picked ->
                working = working.copy(timeRange = "custom", customFrom = picked)
                rebuild()
            }
        }
        sheetBinding.tvDateTo.setOnClickListener {
            pickDate(working.customTo) { picked ->
                working = working.copy(timeRange = "custom", customTo = picked)
                rebuild()
            }
        }
        sheetBinding.ivClose.setOnClickListener { dialog.dismiss() }
        sheetBinding.btnReset.setOnClickListener {
            dialog.dismiss()
            viewModel.resetFilters()
        }
        sheetBinding.btnApply.setOnClickListener {
            dialog.dismiss()
            viewModel.applyFilter(working)
        }

        filterSheetDialog = dialog
        filterSheetRebuild = {
            if (dialog.isShowing && isAdded) {
                val st = viewModel.state.value
                sheetSourcesKey = st.sources to st.sourcesError
                sheetIndustriesKey = st.industries to st.industriesError
                rebuild()
            }
        }
        sheetSourcesKey = viewModel.state.value.sources to viewModel.state.value.sourcesError
        sheetIndustriesKey = viewModel.state.value.industries to viewModel.state.value.industriesError

        rebuild()
        dialog.show()
    }

    private fun addFilterChip(
        container: FlexboxLayout,
        text: String,
        selected: Boolean,
        onChipClick: (TextView) -> Unit,
    ) {
        val chip = layoutInflater.inflate(R.layout.view_filter_chip, container, false) as TextView
        chip.text = text
        chip.isSelected = selected
        chip.setOnClickListener { onChipClick(chip) }
        container.addView(chip)
    }

    private fun pickDate(current: String, onPicked: (String) -> Unit) {
        val cal = Calendar.getInstance()
        if (current.isNotEmpty()) {
            runCatching {
                val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                val date = fmt.parse(current)
                if (date != null) cal.time = date
            }
        }
        datePickerDialog?.dismiss()
        val base = requireContext()
        val config = Configuration(base.resources.configuration).apply {
            setLocale(Locale.SIMPLIFIED_CHINESE)
        }
        val localized = base.createConfigurationContext(config)
        val themed = ContextThemeWrapper(localized, R.style.Theme_Xmsb)
        val dlg = DatePickerDialog(
            themed,
            { _, year, month, dayOfMonth ->
                if (isAdded) {
                    onPicked(String.format(Locale.US, "%04d-%02d-%02d", year, month + 1, dayOfMonth))
                }
            },
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH),
            cal.get(Calendar.DAY_OF_MONTH),
        )
        dlg.setOnDismissListener { if (datePickerDialog === dlg) datePickerDialog = null }
        datePickerDialog = dlg
        dlg.show()
    }

    companion object {
        private const val ARG_INITIAL_CATEGORY = "initial_category"

        /** 创建分类页并携带初始大类（null/空串 = 全部）。 */
        fun newInstance(initialCategory: String?): CategoryFragment {
            val args = Bundle()
            if (!initialCategory.isNullOrEmpty()) args.putString(ARG_INITIAL_CATEGORY, initialCategory)
            return CategoryFragment().apply { arguments = args }
        }
    }
}
