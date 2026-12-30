package com.xmsb.app.ui.search

import android.content.Context
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.flexbox.FlexboxLayout
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.databinding.FragmentSearchHomeBinding
import com.xmsb.app.ui.common.highlightTerms
import com.xmsb.app.ui.main.MainActivity
import com.xmsb.app.util.dpInt

/**
 * IT之家风格搜索页（顶栏搜索胶囊 / 首页搜索入口进入，不再直接进检索结果页）：
 * - 顶部：返回 + 搜索框（自动聚焦并弹键盘）+ 红色「搜索」
 * - 空输入：最近搜索（`search.history`，可一键清空）+ 热门搜索（8 个热词按热度编号，前三名红色）
 * - 输入中：历史 + 热词包含匹配的建议（≤8 条，命中词红色高亮），点选/回车/「搜索」即提交
 * - 提交后由 MainActivity 切到检索结果页（SearchFragment，保留分类筛选 / 高级搜索 / 分页等全部能力）；
 *   返回键或结果页左上角返回会回到本页，历史已随检索成功写入并刷新
 */
class SearchHomeFragment : Fragment() {

    private var _binding: FragmentSearchHomeBinding? = null
    private val binding get() = _binding!!

    private val appContainer get() = (requireActivity().application as App).container

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentSearchHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding

        b.ivBack.setOnClickListener { mainActivity()?.onSearchBack() }
        b.ivSearch.setOnClickListener { submitCurrent() }
        b.ivClearInput.setOnClickListener { b.etKeyword.setText("") }
        b.etKeyword.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH ||
                actionId == EditorInfo.IME_ACTION_DONE ||
                actionId == EditorInfo.IME_ACTION_GO
            ) {
                submitCurrent()
                true
            } else {
                false
            }
        }
        b.etKeyword.setOnKeyListener { _, keyCode, event ->
            if (event != null && keyCode == KeyEvent.KEYCODE_ENTER) {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    submitCurrent()
                    return@setOnKeyListener true
                }
                return@setOnKeyListener false
            }
            false
        }
        b.etKeyword.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
            override fun afterTextChanged(s: Editable?) {
                onQueryChanged(s?.toString().orEmpty())
            }
        })
        b.ivClearHistory.setOnClickListener { clearHistory() }

        renderIdle()
        focusAndShowKeyboard()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            // 每次回到搜索页：清空上次输入，重新读取历史并聚焦
            _binding?.etKeyword?.setText("")
            renderIdle()
            focusAndShowKeyboard()
        }
    }

    override fun onResume() {
        super.onResume()
        // 从详情页等返回时刷新历史（输入为空时）
        if (!isHidden && _binding?.etKeyword?.text.isNullOrEmpty()) renderIdle()
    }

    override fun onDestroyView() {
        hideKeyboard()
        _binding = null
        super.onDestroyView()
    }

    private fun mainActivity(): MainActivity? = activity as? MainActivity

    // ---------------- 数据：

    private fun history(): List<String> = appContainer.prefs.readSearchHistory(appContainer.json)

    private fun clearHistory() {
        appContainer.prefs.writeSearchHistory(emptyList(), appContainer.json)
        renderIdle()
    }

    // ---------------- 交互 ----------------

    private fun submitCurrent() {
        val kw = _binding?.etKeyword?.text?.toString()?.trim().orEmpty()
        submit(kw)
    }

    private fun submit(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) {
            Toast.makeText(requireContext(), "请输入搜索关键词", Toast.LENGTH_SHORT).show()
            return
        }
        mainActivity()?.showSearchResults(kw)
    }

    private fun onQueryChanged(query: String) {
        val b = _binding ?: return
        b.ivClearInput.visibility = if (query.isNotEmpty()) View.VISIBLE else View.GONE
        val q = query.trim()
        if (q.isEmpty()) {
            renderIdle()
            return
        }
        // 输入中：只显示建议列表
        b.llHistory.visibility = View.GONE
        b.llHotSection.visibility = View.GONE
        val pool = (history() + SearchViewModel.HOT_KEYWORDS).distinct()
        val out = ArrayList<String>()
        for (item in pool) {
            if (out.size >= MAX_SUGGESTIONS) break
            if (item.equals(q, ignoreCase = true) || !item.contains(q, ignoreCase = true)) continue
            out.add(item)
        }
        renderSuggestions(q, out)
    }

    // ---------------- 渲染 ----------------

    private fun renderIdle() {
        val b = _binding ?: return
        b.llSuggestions.visibility = View.GONE
        b.llSuggestions.removeAllViews()
        val hist = history()
        b.llHistory.visibility = if (hist.isEmpty()) View.GONE else View.VISIBLE
        b.flHistory.removeAllViews()
        for (word in hist) {
            addHistoryChip(b.flHistory, word)
        }
        b.llHotSection.visibility = View.VISIBLE
        renderHot()
    }

    private fun addHistoryChip(container: FlexboxLayout, word: String) {
        addSearchChip(container, word)
    }

    private fun renderHot() {
        val b = _binding ?: return
        val ctx = requireContext()
        b.llHot.removeAllViews()
        for (word in SearchViewModel.HOT_KEYWORDS) {
            addSearchChip(b.llHot, word)
        }
    }

    /** IT之家 list_quick_search_btn：30dp 高、圆角 15dp、实心浅灰、14sp 深色文字、无描边。 */
    private fun addSearchChip(container: FlexboxLayout, word: String) {
        val ctx = requireContext()
        val chip = TextView(ctx).apply {
            text = word
            textSize = 14f
            gravity = Gravity.CENTER
            includeFontPadding = false
            setTextColor(ContextCompat.getColor(ctx, R.color.core_text))
            setBackgroundResource(R.drawable.bg_hot_chip)
            setPadding(dpInt(12f), 0, dpInt(12f), 0)
            isClickable = true
            isFocusable = true
            layoutParams = FlexboxLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dpInt(30f),
            ).apply {
                setMargins(0, 0, dpInt(12f), dpInt(12f))
            }
            setOnClickListener { submit(word) }
        }
        container.addView(chip)
    }

    private fun renderSuggestions(query: String, words: List<String>) {
        val b = _binding ?: return
        val ctx = requireContext()
        b.llSuggestions.removeAllViews()
        val red = ContextCompat.getColor(ctx, R.color.ithome_red)
        val core = ContextCompat.getColor(ctx, R.color.core_text)
        val ripple = rippleBackgroundRes(ctx)
        // 没有任何历史/热词命中时给「直接搜索该词」兜底行，避免输入区下方一片空白
        val rows: List<Pair<String, CharSequence>> = if (words.isEmpty()) {
            listOf(query to "搜索“$query”")
        } else {
            words.map { it to highlightTerms(it, listOf(query), red) }
        }
        for ((word, label) in rows) {
            val tv = TextView(ctx).apply {
                text = label
                textSize = 14.5f
                setTextColor(if (words.isEmpty()) red else core)
                setPadding(dpInt(16f), dpInt(12f), dpInt(16f), dpInt(12f))
                isClickable = true
                isFocusable = true
                if (ripple != 0) setBackgroundResource(ripple)
                setOnClickListener { submit(word) }
            }
            b.llSuggestions.addView(tv)
        }
        b.llSuggestions.visibility = View.VISIBLE
    }

    private fun rippleBackgroundRes(ctx: Context): Int {
        val tv = TypedValue()
        return if (ctx.theme.resolveAttribute(android.R.attr.selectableItemBackground, tv, true)) tv.resourceId else 0
    }

    private fun focusAndShowKeyboard() {
        val b = _binding ?: return
        b.etKeyword.requestFocus()
        b.etKeyword.post {
            val bb = _binding ?: return@post
            val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(bb.etKeyword, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun hideKeyboard() {
        val b = _binding ?: return
        val imm = requireContext().getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(b.etKeyword.windowToken, 0)
    }

    companion object {
        private const val MAX_SUGGESTIONS = 8
    }
}
