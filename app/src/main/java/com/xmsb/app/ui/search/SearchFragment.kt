package com.xmsb.app.ui.search

import android.app.DatePickerDialog
import android.content.Context
import android.content.res.Configuration
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.ContextThemeWrapper
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.android.flexbox.FlexboxLayout
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.constants.Categories
import com.xmsb.app.constants.SourceNames
import com.xmsb.app.databinding.FragmentSearchBinding
import com.xmsb.app.databinding.SheetSearchFilterBinding
import com.xmsb.app.ui.common.UiAnnouncer
import com.xmsb.app.ui.category.isRangeInverted
import com.xmsb.app.ui.main.MainActivity
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 信息检索（M3，对齐 insight-web SearchView；结构对齐 IT之家搜索页）：
 * - 搜索框 + 红色「搜索」+ 已提交时显示「清除」；输入时展示历史/热词建议（最多 8 条，方向键/Enter/Esc 可用）
 * - 筛选栏（IT之家 item_feed_title_filter_bar 样式）：左 16sp 结果标题，右 12sp「筛选」+ 下箭头（有筛选时红点）
 * - 筛选底部面板（sheet_search_filter，IT之家 BottomSheet 风格）：分类多选、时间范围（含自定义起止）、
 *   发布单位多选（可展开）、行业单选、排序、仅看高价值；重置 / 确定
 * - 历史搜索（≤10，持久化）+ 热门搜索 8 词：仅在空闲态（无关键词、未按分类浏览）展示
 * - 状态说明（11sp，命中标签/用时/无发布时间/截断/无效范围/错误）
 * - 结果列表用 RecyclerView + ListAdapter（复用 IT之家纯文字列表项，命中词高亮 + 价值徽标 + 高价值 AI 摘要）
 * - 翻页（上一页/下一页文字按钮 + 每页 10/20）
 */
class SearchFragment : Fragment() {

    private var _binding: FragmentSearchBinding? = null
    private val binding get() = _binding!!

    private val viewModel: SearchViewModel by lazy {
        ViewModelProvider(
            this,
            SearchViewModel.factory((requireActivity().application as App).container),
        )[SearchViewModel::class.java]
    }

    private var suggestions: List<String> = emptyList()
    private var suggestIndex = -1
    private var suppressSuggest = false
    private var datePickerDialog: DatePickerDialog? = null
    private var filterSheetDialog: BottomSheetDialog? = null
    private var filterSheetBinding: SheetSearchFilterBinding? = null
    private var filterDraft: FilterDraft? = null
    /** 上一次同步给输入框的 state.keyword；只在它变化时改 EditText，避免覆盖用户正在输入的内容 */
    private var lastStateKeyword: String? = null

    private var renderedCards: List<SearchCard> = emptyList()
    private var renderedIndustryNames: Map<String, String> = emptyMap()
    private var resultAdapter: SearchResultAdapter? = null
    private var pendingScrollTop: Boolean = false

    private var emptyAction: (() -> Unit)? = null
    /** 翻页后待滚动到结果列表顶部（等新一页加载完、loading 条消失后再滚） */
    private var pendingResultsScroll = false
    private val statusAnnouncer = UiAnnouncer()

    /** 底部筛选面板的未提交草稿：关闭丢弃、确定一次性应用。 */
    private data class FilterDraft(
        val categories: List<String> = emptyList(),
        val categoryHint: String = "",
        val sourcesExpanded: Boolean = false,
        val sources: List<String> = emptyList(),
        val industry: String = "",
        val timeRange: String = "all",
        val customFrom: String = "",
        val customTo: String = "",
        val sort: String = SearchViewModel.SORT_RELEVANCE,
        val highRelevanceOnly: Boolean = false,
    ) {
        companion object {
            fun from(s: SearchViewModel.UiState) = FilterDraft(
                categories = s.selectedCategories,
                categoryHint = s.categoryHint,
                sourcesExpanded = s.sourcesExpanded,
                sources = s.selectedSources,
                industry = s.selectedIndustry,
                timeRange = s.timeRange,
                customFrom = s.customFrom,
                customTo = s.customTo,
                sort = s.sort,
                highRelevanceOnly = s.highRelevanceOnly,
            )
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentSearchBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding

        b.ivBack.setOnClickListener { mainActivity()?.onSearchBack() }
        b.btnSearch.setOnClickListener { doSubmit() }
        b.tvClear.setOnClickListener {
            hideSuggestions()
            scrollTop()
            viewModel.clear()
        }
        b.llFilterButton.setOnClickListener { openFilterSheet() }
        val results = SearchResultAdapter { card ->
            mainActivity()?.openArticle(card.articleId, card.title)
        }
        resultAdapter = results
        b.rvResults.layoutManager = LinearLayoutManager(requireContext())
        b.rvResults.adapter = results
        b.rvResults.itemAnimator = null

        b.etKeyword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO
            ) {
                doSubmit()
                true
            } else {
                false
            }
        }
        b.etKeyword.setOnKeyListener { _, keyCode, event ->
            if (event == null) return@setOnKeyListener false
            if (keyCode == KeyEvent.KEYCODE_ENTER) {
                if (suggestIndex in suggestions.indices) {
                    // 建议列表有高亮项：Enter 选建议（DOWN 执行，UP 一并吞掉）
                    if (event.action == KeyEvent.ACTION_DOWN) pickSuggestion(suggestions[suggestIndex])
                    return@setOnKeyListener true
                }
                if (event.action == KeyEvent.ACTION_DOWN) {
                    // 硬件键盘 Enter 不一定走 EditorAction：DOWN 直接提交，避免插入换行
                    doSubmit()
                    return@setOnKeyListener true
                }
                return@setOnKeyListener false
            }
            if (event.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (keyCode) {
                KeyEvent.KEYCODE_DPAD_DOWN -> {
                    if (suggestions.isEmpty()) refreshSuggestions()
                    if (suggestions.isEmpty()) return@setOnKeyListener false
                    suggestIndex = (suggestIndex + 1) % suggestions.size
                    _binding?.llSuggestions?.visibility = View.VISIBLE
                    renderSuggestions()
                    true
                }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (suggestions.isEmpty()) return@setOnKeyListener false
                    suggestIndex = if (suggestIndex < 0) {
                        suggestions.size - 1
                    } else {
                        (suggestIndex - 1 + suggestions.size) % suggestions.size
                    }
                    _binding?.llSuggestions?.visibility = View.VISIBLE
                    renderSuggestions()
                    true
                }
                KeyEvent.KEYCODE_ESCAPE -> {
                    hideSuggestions()
                    true
                }
                else -> false
            }
        }
        b.etKeyword.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) refreshSuggestions() else hideSuggestions()
        }
        b.etKeyword.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                if (!suppressSuggest) refreshSuggestions()
            }
        })

        b.tvClearHistory.setOnClickListener { viewModel.clearHistory() }

        for (word in SearchViewModel.HOT_KEYWORDS) {
            addChip(b.flHot, word, false) { pickSuggestion(word) }
        }

        // 翻页：等新一页加载完成后再滚到「结果列表顶部」（加载中滚会被上方 loading 条的高度变化
        // 顶偏约 44dp，导致首条标题被裁）；不滚整页顶部（那是筛选区）
        b.btnPrev.setOnClickListener {
            val s = viewModel.state.value
            if (s.page <= 1) return@setOnClickListener
            pendingResultsScroll = true
            viewModel.changePage(s.page - 1)
        }
        b.btnNext.setOnClickListener {
            val s = viewModel.state.value
            if (s.page >= viewModel.totalPages(s)) return@setOnClickListener
            pendingResultsScroll = true
            viewModel.changePage(s.page + 1)
        }
        b.btnEmptyAction.setOnClickListener { emptyAction?.invoke() }

        // 记住首次渲染时的 keyword：旋转后 EditText 会由系统恢复未提交的草稿，不能被覆盖
        lastStateKeyword = viewModel.state.value.keyword
        // ViewModel 通过 SavedStateHandle 恢复关键词/筛选；把恢复的关键词填回空输入框
        val restoredKeyword = viewModel.state.value.keyword
        if (restoredKeyword.isNotEmpty() && b.etKeyword.text.isNullOrEmpty()) {
            setInputText(restoredKeyword)
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // 搜索页可能清空过历史：重新显示时刷新历史胶囊（以及空闲态文案）
        if (!hidden) viewModel.reloadHistory()
    }

    override fun onDestroyView() {
        runCatching { if (datePickerDialog?.isShowing == true) datePickerDialog?.dismiss() }
        datePickerDialog = null
        runCatching { if (filterSheetDialog?.isShowing == true) filterSheetDialog?.dismiss() }
        filterSheetDialog = null
        filterSheetBinding = null
        filterDraft = null
        emptyAction = null
        suggestions = emptyList()
        suggestIndex = -1
        lastStateKeyword = null
        pendingResultsScroll = false
        pendingScrollTop = false
        renderedCards = emptyList()
        renderedIndustryNames = emptyMap()
        resultAdapter?.submitList(emptyList())
        resultAdapter = null
        _binding = null
        super.onDestroyView()
    }

    private fun mainActivity(): MainActivity? = activity as? MainActivity

    // ---------------- 筛选底部面板 ----------------

    private fun openFilterSheet() {
        filterSheetDialog?.dismiss()
        // 收起软键盘，避免 adjustResize 把 88% 屏高的底部面板连同「重置 / 确定」挤压变形
        val b = _binding
        if (b != null) {
            b.etKeyword.clearFocus()
            hideKeyboard()
        }
        val sheet = SheetSearchFilterBinding.inflate(layoutInflater)
        val dialog = BottomSheetDialog(requireContext())
        val screenHeight = resources.displayMetrics.heightPixels
        val draft = FilterDraft.from(viewModel.state.value)
        filterDraft = draft
        dialog.setContentView(sheet.root)
        dialog.behavior.peekHeight = (screenHeight * 0.9f).toInt()
        dialog.behavior.skipCollapsed = true
        dialog.setOnShowListener {
            // 必须用 MarginLayoutParams 子类（FrameLayout.LayoutParams）：BottomSheet 的容器测量会强转 MarginLayoutParams，
            // 传普通 ViewGroup.LayoutParams 会 ClassCastException 崩溃
            sheet.root.layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (screenHeight * 0.88f).toInt(),
            )
            dialog.behavior.state = BottomSheetBehavior.STATE_EXPANDED
        }
        dialog.setOnDismissListener {
            if (filterSheetDialog === dialog) {
                filterSheetDialog = null
                filterSheetBinding = null
                filterDraft = null
            }
        }
        bindFilterSheet(sheet, dialog)
        filterSheetBinding = sheet
        filterSheetDialog = dialog
        renderFilterControls(sheet, viewModel.state.value, draft)
        dialog.show()
    }

    private fun bindFilterSheet(sheet: SheetSearchFilterBinding, dialog: BottomSheetDialog) {
        sheet.ivClose.setOnClickListener { dialog.dismiss() }
        sheet.btnApply.setOnClickListener {
            val snapshot = filterDraft
            if (snapshot != null) {
                viewModel.applyFilters(
                    categories = snapshot.categories,
                    sourcesExpanded = snapshot.sourcesExpanded,
                    sources = snapshot.sources,
                    industry = snapshot.industry,
                    timeRange = snapshot.timeRange,
                    customFrom = snapshot.customFrom,
                    customTo = snapshot.customTo,
                    sort = snapshot.sort,
                    highRelevanceOnly = snapshot.highRelevanceOnly,
                )
            }
            dialog.dismiss()
        }
        sheet.btnReset.setOnClickListener {
            val reset = FilterDraft()
            filterDraft = reset
            filterSheetBinding?.let { renderFilterControls(it, viewModel.state.value, reset) }
        }
        sheet.tvClearCategory.setOnClickListener {
            updateDraft { it.copy(categories = emptyList(), categoryHint = "") }
        }
        sheet.tvSourcesToggle.setOnClickListener {
            updateDraft { it.copy(sourcesExpanded = !it.sourcesExpanded) }
        }
        sheet.tvDateFrom.setOnClickListener {
            pickDate(filterDraft?.customFrom.orEmpty()) { picked ->
                updateDraft { it.copy(timeRange = "custom", customFrom = picked) }
            }
        }
        sheet.tvDateTo.setOnClickListener {
            pickDate(filterDraft?.customTo.orEmpty()) { picked ->
                updateDraft { it.copy(timeRange = "custom", customTo = picked) }
            }
        }
    }

    private fun updateDraft(transform: (FilterDraft) -> FilterDraft) {
        val cur = filterDraft ?: return
        val next = transform(cur)
        if (next == cur) return
        filterDraft = next
        val fb = filterSheetBinding ?: return
        renderFilterControls(fb, viewModel.state.value, next)
    }

    private fun toggleDraftCategory(draft: FilterDraft, id: String, noKeyword: Boolean): FilterDraft {
        val selected = draft.categories
        return when {
            id in selected -> draft.copy(categories = selected.filter { it != id }, categoryHint = "")
            noKeyword && selected.isNotEmpty() -> draft.copy(
                categories = listOf(id),
                categoryHint = "浏览模式一次只看一个大类，已按「${Categories.name(id)}」筛选；输入关键词后可多选大类检索。",
            )
            else -> draft.copy(categories = selected + id, categoryHint = "")
        }
    }

    // ---------------- 建议 ----------------

    private fun refreshSuggestions() {
        val b = _binding ?: return
        val keyword = b.etKeyword.text.toString()
        suggestions = viewModel.suggestionsFor(keyword)
        suggestIndex = -1
        if (suggestions.isEmpty() || !b.etKeyword.hasFocus()) {
            b.llSuggestions.visibility = View.GONE
        } else {
            renderSuggestions()
            b.llSuggestions.visibility = View.VISIBLE
        }
    }

    private fun renderSuggestions() {
        val b = _binding ?: return
        val ctx = requireContext()
        b.llSuggestions.removeAllViews()
        for ((index, word) in suggestions.withIndex()) {
            val tv = TextView(ctx)
            tv.text = word
            tv.textSize = 14f
            val active = index == suggestIndex
            tv.setTextColor(
                ContextCompat.getColor(ctx, if (active) R.color.ithome_red else R.color.core_text),
            )
            if (active) tv.setBackgroundResource(R.drawable.bg_card_soft)
            tv.setPadding(dp(12f), dp(9f), dp(12f), dp(9f))
            tv.isClickable = true
            tv.setOnClickListener { pickSuggestion(word) }
            b.llSuggestions.addView(tv)
        }
    }

    private fun dp(value: Float): Int = com.xmsb.app.util.dpInt(value)

    private fun hideSuggestions() {
        suggestions = emptyList()
        suggestIndex = -1
        _binding?.llSuggestions?.visibility = View.GONE
    }

    private fun pickSuggestion(word: String) {
        pendingResultsScroll = false
        setInputText(word)
        hideSuggestions()
        viewModel.searchHot(word)
        scrollTop()
    }

    /** 以程序方式改输入框文本（不触发建议刷新），并把光标放到末尾。 */
    private fun setInputText(text: String) {
        val b = _binding ?: return
        suppressSuggest = true
        if (b.etKeyword.text.toString() != text) {
            b.etKeyword.setText(text)
        }
        b.etKeyword.setSelection(minOf(text.length, b.etKeyword.length()))
        suppressSuggest = false
    }

    private fun doSubmit() {
        val b = _binding ?: return
        val text = b.etKeyword.text.toString()
        pendingResultsScroll = false
        hideSuggestions()
        b.etKeyword.clearFocus()
        hideKeyboard()
        viewModel.submit(text)
        scrollTop()
    }

    private fun hideKeyboard() {
        val view = _binding?.root ?: return
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }

    /**
     * 由 IT之家风格搜索页（SearchHomeFragment）提交关键词后调用：
     * 同步输入框、收起建议、清掉上一轮残留筛选后以该词重新检索，并回到顶部。
     */
    fun submitKeywordFromEntry(keyword: String) {
        val b = _binding ?: return
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        pendingResultsScroll = false
        setInputText(kw)
        hideSuggestions()
        viewModel.submitFresh(kw)
        scrollTop()
    }

    private fun scrollTop() {
        pendingScrollTop = true
    }

    private fun scrollToResultsTop() {
        val b = _binding ?: return
        b.rvResults.post {
            val bb = _binding ?: return@post
            (bb.rvResults.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
        }
    }

    // ---------------- 渲染 ----------------

    private fun render(state: SearchViewModel.UiState) {
        val b = _binding ?: return

        // 仅在 VM 改了 keyword（清空 / 点热词 / 历史 / 点建议）时同步输入框；用户输入过程不覆盖
        if (state.keyword != lastStateKeyword) {
            lastStateKeyword = state.keyword
            if (b.etKeyword.text.toString() != state.keyword) {
                setInputText(state.keyword)
            }
            hideSuggestions()
        }

        b.tvClear.visibility = if (state.submitted.isNotEmpty()) View.VISIBLE else View.GONE

        renderFilterBar(b, state)
        val draft = filterDraft
        if (draft != null) filterSheetBinding?.let { renderFilterControls(it, state, draft) }
        renderStatusAndContent(b, state)
    }

    /** 主页面筛选栏：结果标题 + 筛选入口（红点）以及空闲态历史/热门搜索显隐。 */
    private fun renderFilterBar(b: FragmentSearchBinding, state: SearchViewModel.UiState) {
        val ctx = requireContext()
        val browse = viewModel.browseCategory(state)
        // 筛选栏常显：空闲态也可通过「筛选」面板选一个大类进入浏览模式（保留网页端无关键词浏览能力）
        b.llFilterBar.visibility = View.VISIBLE

        val count = viewModel.activeFilterCount(state)
        b.viewFilterDot.visibility = if (count > 0) View.VISIBLE else View.GONE
        val accent = ContextCompat.getColor(ctx, if (count > 0) R.color.ithome_red else R.color.desc_text)
        b.tvFilterLabel.setTextColor(accent)
        b.ivFilter.setColorFilter(accent)

        // 历史 / 热门搜索仅在空闲态（未提交关键词、未按分类浏览）展示
        val idle = state.submitted.isEmpty() && browse.isEmpty()
        // 空闲态不显示占位标题，仅把「筛选」入口靠右（进入分类浏览的入口）
        b.llFilterBar.gravity = if (idle) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.START or Gravity.CENTER_VERTICAL
        b.llHistory.visibility = if (idle && state.history.isNotEmpty()) View.VISIBLE else View.GONE
        b.flHistory.removeAllViews()
        if (idle) {
            for (word in state.history) {
                addChip(b.flHistory, word, false) { pickSuggestion(word) }
            }
        }
        b.llHot.visibility = if (idle) View.VISIBLE else View.GONE
    }

    /** 底部筛选面板内容：仅渲染草稿，不触发任何网络请求。 */
    private fun renderFilterControls(
        fb: SheetSearchFilterBinding,
        state: SearchViewModel.UiState,
        draft: FilterDraft,
    ) {
        val ctx = requireContext()
        // 分类筛选
        fb.flCategories.removeAllViews()
        for (id in Categories.ORDER) {
            addChip(fb.flCategories, Categories.name(id), id in draft.categories) {
                updateDraft { toggleDraftCategory(it, id, state.submitted.isEmpty()) }
            }
        }
        fb.tvClearCategory.visibility = if (draft.categories.isNotEmpty()) View.VISIBLE else View.GONE
        fb.tvCategoryHint.text = draft.categoryHint
        fb.tvCategoryHint.visibility = if (draft.categoryHint.isNotEmpty()) View.VISIBLE else View.GONE

        // 时间范围
        fb.flTimeRange.removeAllViews()
        for ((key, label) in SearchViewModel.TIME_RANGES) {
            addChip(fb.flTimeRange, label, draft.timeRange == key) {
                updateDraft {
                    it.copy(
                        timeRange = key,
                        customFrom = if (key == "custom") it.customFrom else "",
                        customTo = if (key == "custom") it.customTo else "",
                    )
                }
            }
        }
        val customVisible = draft.timeRange == "custom"
        fb.llCustomDate.visibility = if (customVisible) View.VISIBLE else View.GONE
        fb.tvDateFrom.text = draft.customFrom.ifEmpty { "开始日期" }
        fb.tvDateFrom.setTextColor(
            ContextCompat.getColor(ctx, if (draft.customFrom.isEmpty()) R.color.hint_text else R.color.core_text),
        )
        fb.tvDateTo.text = draft.customTo.ifEmpty { "结束日期" }
        fb.tvDateTo.setTextColor(
            ContextCompat.getColor(ctx, if (draft.customTo.isEmpty()) R.color.hint_text else R.color.core_text),
        )
        fb.tvRangeError.visibility =
            if (customVisible && isRangeInverted(draft.customFrom.trim(), draft.customTo.trim())) View.VISIBLE else View.GONE

        // 发布单位（多选；默认折叠只显示前 8 个，已选中的始终显示，可展开全部）
        val draftState = state.copy(
            selectedSources = draft.sources,
            sourcesExpanded = draft.sourcesExpanded,
        )
        fb.flSources.removeAllViews()
        for (stat in viewModel.visibleSources(draftState)) {
            val token = stat.filterValue
            addChip(
                fb.flSources,
                "${SourceNames.name(stat.source)}（${stat.count}）",
                token in draft.sources,
            ) {
                updateDraft {
                    it.copy(
                        sources = if (token in it.sources) it.sources - token else it.sources + token,
                    )
                }
            }
        }
        fb.tvSourcesHint.visibility = if (state.sources.isEmpty()) View.VISIBLE else View.GONE
        if (viewModel.hasMoreSources(draftState)) {
            fb.tvSourcesToggle.visibility = View.VISIBLE
            fb.tvSourcesToggle.text = if (draft.sourcesExpanded) {
                "收起发布单位"
            } else {
                "展开全部发布单位（共 ${state.sources.size} 个）"
            }
        } else {
            fb.tvSourcesToggle.visibility = View.GONE
        }

        // 行业领域（单选，再点取消）
        fb.flIndustries.removeAllViews()
        for (ind in state.industries) {
            addChip(
                fb.flIndustries,
                "${ind.name}（${ind.articleCount}）",
                draft.industry == ind.id,
            ) {
                updateDraft { it.copy(industry = if (it.industry == ind.id) "" else ind.id) }
            }
        }
        fb.tvIndustriesHint.visibility = if (state.industries.isEmpty()) View.VISIBLE else View.GONE

        // 排序方式（浏览模式下「关键词相关度优先」不可用）
        val browseMode = state.submitted.isEmpty() && draft.categories.size == 1
        val effectiveSort = if (browseMode) {
            if (draft.sort == SearchViewModel.SORT_PUBLISHED_ASC) {
                SearchViewModel.SORT_PUBLISHED_ASC
            } else {
                SearchViewModel.SORT_PUBLISHED_DESC
            }
        } else {
            draft.sort
        }
        fb.flSort.removeAllViews()
        for ((key, label) in SearchViewModel.SORT_OPTIONS) {
            val disabled = browseMode && key == SearchViewModel.SORT_RELEVANCE
            addChip(fb.flSort, label, effectiveSort == key, enabled = !disabled) {
                updateDraft { it.copy(sort = key) }
            }
        }

        // 仅看高价值（无关键词时禁用）
        val hasKeyword = state.submitted.isNotEmpty()
        fb.cbHighRelevance.isEnabled = hasKeyword
        fb.cbHighRelevance.alpha = if (hasKeyword) 1f else 0.45f
        fb.cbHighRelevance.setOnCheckedChangeListener(null)
        if (fb.cbHighRelevance.isChecked != draft.highRelevanceOnly) {
            fb.cbHighRelevance.isChecked = draft.highRelevanceOnly
        }
        fb.cbHighRelevance.setOnCheckedChangeListener { _, checked ->
            updateDraft { if (it.highRelevanceOnly == checked) it else it.copy(highRelevanceOnly = checked) }
        }
        fb.tvHighHint.visibility = if (hasKeyword) View.GONE else View.VISIBLE
    }

    private fun renderStatusAndContent(b: FragmentSearchBinding, state: SearchViewModel.UiState) {
        val ctx = requireContext()
        val browseCategory = viewModel.browseCategory(state)
        val invalid = viewModel.rangeInvalid(state)
        val hasQuery = state.submitted.isNotEmpty() || browseCategory.isNotEmpty()

        val headline = when {
            state.loading -> "正在检索…"
            invalid -> "时间范围无效"
            state.error != null -> "检索失败"
            else -> viewModel.headline(state)
        }
        // 空闲态（尚无关键词 / 浏览大类）：不显示占位标题，让筛选栏只剩右侧「筛选」入口
        b.tvStatus.visibility = if (headline.isEmpty()) View.GONE else View.VISIBLE
        b.tvStatus.text = headline
        b.tvStatus.setTextColor(
            ContextCompat.getColor(
                ctx,
                if (invalid || state.error != null) R.color.error_text else R.color.core_text,
            ),
        )
        // 状态副标题只保留生效筛选与无发布时间提示；耗时/命中标签/截断等技术信息不再堆在列表上方
        val detail = when {
            state.loading -> ""
            invalid || state.error != null -> viewModel.statusText(state)
            else -> {
                val extras = mutableListOf<String>()
                val scopeText = viewModel.resultScopeText(state)
                if (scopeText.isNotEmpty()) extras += scopeText
                val otherFilters = viewModel.filterSummary(state)
                    .split("，")
                    .filter { it.isNotBlank() && !(browseCategory.isNotEmpty() && it.startsWith("分类 ")) }
                    .joinToString("，")
                if (otherFilters.isNotEmpty()) extras += otherFilters
                if (state.browseUndated > 0) extras += "另有 ${state.browseUndated} 篇无发布时间未计入"
                extras.joinToString("，")
            }
        }
        b.tvStatusDetail.text = detail
        b.tvStatusDetail.visibility = if (hasQuery && detail.isNotEmpty()) View.VISIBLE else View.GONE
        if (hasQuery && !state.loading && headline.isNotEmpty()) {
            val message = if (detail.isNotEmpty()) "$headline；$detail" else headline
            if (statusAnnouncer.shouldAnnounce(message)) b.tvStatus.announceForAccessibility(message)
        }

        b.pbLoading.visibility = if (state.loading) View.VISIBLE else View.GONE

        // 卡片：检索/首次加载时隐藏旧卡片；浏览模式翻页时保留上一页卡片，避免闪烁
        val pagingBrowse = state.loading && state.error == null && !invalid &&
            browseCategory.isNotEmpty() && state.browseCards.isNotEmpty()
        val hideResults = state.error != null || invalid || (state.loading && !pagingBrowse)
        val cards = if (state.error != null || invalid) emptyList() else viewModel.pageCards(state)
        val industryNames = state.industries.associate { it.id to it.name }
        if (cards != renderedCards || industryNames != renderedIndustryNames) {
            renderedCards = cards
            renderedIndustryNames = industryNames
            resultAdapter?.submitRows(cards, industryNames)
        }
        val showResults = !hideResults && cards.isNotEmpty()
        b.rvResults.visibility = if (showResults) View.VISIBLE else View.GONE
        b.svIdle.visibility = if (showResults) View.GONE else View.VISIBLE

        // 空 / 错态
        renderEmpty(b, state, cards, hasQuery, invalid)

        // 翻页 + 每页条数（浏览模式翻页加载中分页条保持可见但按钮置灰）
        val showPager = state.error == null && !invalid && cards.isNotEmpty() &&
            (!state.loading || pagingBrowse)
        b.llPager.visibility = if (showPager) View.VISIBLE else View.GONE
        if (showPager) {
            val busy = state.loading
            val totalPages = viewModel.totalPages(state)
            b.tvPageInfo.text = "第 ${state.page} / $totalPages 页"
            val canPrev = state.page > 1 && !busy
            b.btnPrev.isEnabled = canPrev
            b.btnPrev.alpha = if (canPrev) 1f else 0.4f
            val canNext = state.page < totalPages && !busy
            b.btnNext.isEnabled = canNext
            b.btnNext.alpha = if (canNext) 1f else 0.4f
            b.flPageSize.removeAllViews()
            for (size in SearchViewModel.PAGE_SIZES) {
                addChip(b.flPageSize, "$size 条", state.pageSize == size) {
                    pendingResultsScroll = false
                    viewModel.changePageSize(size)
                }
            }
        }

        // 翻页完成（loading 条已消失）后把结果列表顶部滚到屏幕上方
        if (pendingResultsScroll) {
            when {
                state.error != null || invalid -> pendingResultsScroll = false
                !state.loading && !hideResults -> {
                    pendingResultsScroll = false
                    scrollToResultsTop()
                }
            }
        }
        if (pendingScrollTop && !state.loading) {
            pendingScrollTop = false
            if (showResults) {
                b.rvResults.post {
            val bb = _binding ?: return@post
            (bb.rvResults.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(0, 0)
        }
            } else {
                b.svIdle.post { _binding?.svIdle?.scrollTo(0, 0) }
            }
        }
    }

    private fun renderEmpty(
        b: FragmentSearchBinding,
        state: SearchViewModel.UiState,
        cards: List<SearchCard>,
        hasQuery: Boolean,
        invalid: Boolean,
    ) {
        if (state.loading || invalid) {
            b.llEmpty.visibility = View.GONE
            emptyAction = null
            return
        }
        when {
            state.error != null -> {
                b.tvEmptyTitle.text = "检索失败"
                b.tvEmptyDesc.text = state.error
                setEmptyAction("重试") { viewModel.retry() }
            }
            hasQuery && cards.isEmpty() -> {
                b.tvEmptyTitle.text = "没有找到相关公告"
                val summary = viewModel.filterSummary(state)
                b.tvEmptyDesc.text = "换个关键词试试，或点右上「筛选」调整条件" +
                    (if (summary.isNotEmpty()) "（$summary）" else "") + "。"
                if (viewModel.activeFilterCount(state) > 0) {
                    setEmptyAction("重置筛选") { viewModel.resetFilters() }
                } else {
                    b.btnEmptyAction.visibility = View.GONE
                    emptyAction = null
                }
            }
            !hasQuery -> {
                // 空闲态：不显示空态插画，避免与下方历史/热门搜索重复堆叠（IT之家搜索页只有历史/热搜）
                b.llEmpty.visibility = View.GONE
                emptyAction = null
                return
            }
            else -> {
                b.llEmpty.visibility = View.GONE
                emptyAction = null
                return
            }
        }
        b.llEmpty.visibility = View.VISIBLE
    }

    private fun setEmptyAction(label: String, action: () -> Unit) {
        val b = _binding ?: return
        emptyAction = action
        b.tvEmptyAction.text = label
        b.btnEmptyAction.visibility = View.VISIBLE
    }

    private fun addChip(
        container: FlexboxLayout,
        text: String,
        selected: Boolean,
        enabled: Boolean = true,
        onClick: () -> Unit,
    ) {
        val chip = layoutInflater.inflate(R.layout.view_filter_chip, container, false) as TextView
        chip.text = text
        chip.isSelected = selected
        if (!enabled) {
            chip.isEnabled = false
            chip.isClickable = false
            chip.alpha = 0.35f
        }
        chip.setOnClickListener { onClick() }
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
                if (isAdded && filterDraft != null) {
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

}
