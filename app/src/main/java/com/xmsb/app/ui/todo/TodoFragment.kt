package com.xmsb.app.ui.todo

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.databinding.FragmentTodoBinding
import com.xmsb.app.databinding.ItemHomeTodoBinding
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.main.MainActivity
import com.xmsb.app.util.dpInt
import kotlinx.coroutines.launch

/** 待办申报：项目申报类尚未到期的截止清单（/v1/todos，网页端首页待办数据）。 */
class TodoFragment : Fragment() {

    private var _binding: FragmentTodoBinding? = null
    private val binding get() = _binding!!
    private var adapter: TodoAdapter? = null
    private var resumedOnce: Boolean = false
    private var scrollRestored: Boolean = false

    private val viewModel: TodoViewModel by lazy {
        ViewModelProvider(
            this,
            TodoViewModel.factory((requireActivity().application as App).container),
        )[TodoViewModel::class.java]
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentTodoBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val listAdapter = TodoAdapter { item ->
            (activity as? MainActivity)?.openArticle(item.articleId, item.title)
        }
        adapter = listAdapter
        binding.rvTodos.layoutManager = LinearLayoutManager(requireContext())
        binding.rvTodos.adapter = listAdapter
        binding.rvTodos.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                viewModel.setScrollPosition(lm.findFirstVisibleItemPosition().coerceAtLeast(0))
            }
        })
        binding.btnRetry.setOnClickListener { viewModel.load(showLoading = true) }
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
        viewModel.load(showLoading = true)
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && _binding != null) load(showLoading = false)
    }

    override fun onResume() {
        super.onResume()
        if (resumedOnce && !isHidden && _binding != null) load(showLoading = false)
        resumedOnce = true
    }

    override fun onDestroyView() {
        adapter = null
        scrollRestored = false
        _binding = null
        super.onDestroyView()
    }

    private fun load(showLoading: Boolean) {
        if (_binding != null) viewModel.load(showLoading)
    }

    private fun render(state: TodoViewModel.UiState) {
        val b = _binding ?: return
        val adapter = adapter ?: return
        adapter.submit(state.items)
        if (!scrollRestored && state.items.isNotEmpty()) {
            scrollRestored = true
            (b.rvTodos.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(state.scrollPosition, 0)
        }
        val hasItems = state.items.isNotEmpty()
        b.tvTodoSummary.text = when {
            state.loading && !hasItems -> "正在加载…"
            state.error != null && state.stale -> {
                val base = todoSummary(state)
                "${UiCopy.staleText(state.updatedAt, "待办更新失败，当前显示上次结果")}：${state.error}（$base），点击重试"
            }
            else -> todoSummary(state)
        }
        // 保留旧列表时 llState（含 btnRetry）隐藏：让错误摘要本身成为可聚焦的重试入口
        val retryFromSummary = hasItems && state.error != null
        b.tvTodoSummary.isClickable = retryFromSummary
        b.tvTodoSummary.isFocusable = retryFromSummary
        if (retryFromSummary) {
            b.tvTodoSummary.setOnClickListener { viewModel.load(showLoading = false) }
            b.tvTodoSummary.contentDescription = "待办更新失败，点击重试"
        } else {
            b.tvTodoSummary.setOnClickListener(null)
            b.tvTodoSummary.contentDescription = null
        }
        if (hasItems) {
            b.llState.visibility = View.GONE
            b.rvTodos.visibility = View.VISIBLE
            return
        }
        val presentation = UiCopy.present(
            loading = state.loading,
            hasContent = false,
            error = null,
            errorMessage = state.error,
            errorPhase = state.errorPhase,
            emptyTitle = "暂无待办申报事项",
            emptyDescription = "当前没有尚未到期的项目申报公告",
        )
        showState(presentation.title, presentation.description, retry = state.error != null)
    }

    private fun todoSummary(state: TodoViewModel.UiState): String =
        if (state.total > 0) {
            val suffix = if (state.total > state.items.size) "（显示前 ${state.items.size} 项）" else ""
            "共 ${state.total} 项待办申报$suffix"
        } else {
            "尚未到期的项目申报截止时间"
        }

    private fun showState(title: String, desc: String, retry: Boolean) {
        val b = _binding ?: return
        b.rvTodos.visibility = View.GONE
        b.llState.visibility = View.VISIBLE
        b.tvStateTitle.text = title
        b.tvStateDesc.text = desc
        b.tvStateDesc.visibility = if (desc.isEmpty()) View.GONE else View.VISIBLE
        b.btnRetry.visibility = if (retry) View.VISIBLE else View.GONE
    }

    private class TodoAdapter(
        private val onClick: (TodoItem) -> Unit,
    ) : ListAdapter<TodoItem, TodoAdapter.VH>(DIFF) {

        fun submit(list: List<TodoItem>) {
            submitList(list)
        }

        class VH(val b: ItemHomeTodoBinding) : RecyclerView.ViewHolder(b.root)

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val inflater = LayoutInflater.from(parent.context)
            return VH(ItemHomeTodoBinding.inflate(inflater, parent, false))
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = getItem(position)
            val b = holder.b
            val ctx = b.root.context
            b.tvTitle.text = item.title.ifBlank { "（无标题）" }
            b.tvDeadline.text = "截止 ${item.deadline}"
            val urgent = item.daysLeft <= 3
            val color = ContextCompat.getColor(ctx, if (urgent) R.color.error_text else R.color.score_high)
            b.tvDaysLeft.setTextColor(color)
            b.tvDaysLeft.text = if (item.daysLeft == 0) "今天截止" else "剩 ${item.daysLeft} 天"
            b.tvDaysLeft.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = ctx.resources.displayMetrics.density * 2f
                setColor(Color.TRANSPARENT)
                setStroke(dpInt(ctx, 1f), color)
            }
            b.root.setOnClickListener { onClick(item) }
        }

        private fun dpInt(ctx: android.content.Context, value: Float): Int =
            (value * ctx.resources.displayMetrics.density).toInt().coerceAtLeast(1)

        companion object {
            private val DIFF = object : DiffUtil.ItemCallback<TodoItem>() {
                override fun areItemsTheSame(oldItem: TodoItem, newItem: TodoItem): Boolean =
                    identity(oldItem) == identity(newItem)

                override fun areContentsTheSame(oldItem: TodoItem, newItem: TodoItem): Boolean =
                    oldItem == newItem

                private fun identity(item: TodoItem): String = listOf(
                    item.articleId,
                    item.url.orEmpty(),
                    item.title,
                    item.deadline,
                ).joinToString("|")
            }
        }
    }
}
