package com.xmsb.app.ui.todo

import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.ListAdapter
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.data.model.TodoItem
import com.xmsb.app.databinding.FragmentTodoBinding
import com.xmsb.app.databinding.ItemHomeTodoBinding
import com.xmsb.app.ui.main.MainActivity
import com.xmsb.app.util.dpInt
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 待办申报：项目申报类尚未到期的截止清单（/v1/todos，网页端首页待办数据）。 */
class TodoFragment : Fragment() {

    private var _binding: FragmentTodoBinding? = null
    private val binding get() = _binding!!
    private var adapter: TodoAdapter? = null
    private var loadJob: Job? = null
    private var resumedOnce: Boolean = false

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
        binding.btnRetry.setOnClickListener { load(showLoading = true) }
        load(showLoading = true)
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
        loadJob?.cancel()
        loadJob = null
        adapter = null
        _binding = null
        super.onDestroyView()
    }

    private fun load(showLoading: Boolean) {
        val b0 = _binding ?: return
        if (showLoading) {
            b0.tvTodoSummary.text = "正在加载…"
        }
        if (showLoading) showState("正在加载…", "", retry = false)
        loadJob?.cancel()
        loadJob = viewLifecycleOwner.lifecycleScope.launch {
            val result = (requireActivity().application as App).container.articleRepository.todos(50)
            val b = _binding ?: return@launch
            result.fold(
                onSuccess = { res ->
                    adapter?.submit(res.items)
                    b.tvTodoSummary.text = if (res.total > 0) {
                        val suffix = if (res.total > res.items.size) "（显示前 ${res.items.size} 项）" else ""
                        "共 ${res.total} 项待办申报$suffix"
                    } else {
                        "尚未到期的项目申报截止时间"
                    }
                    if (res.items.isEmpty()) {
                        showState("暂无待办申报事项", "当前没有尚未到期的项目申报公告", retry = false)
                    } else {
                        b.llState.visibility = View.GONE
                        b.rvTodos.visibility = View.VISIBLE
                    }
                },
                onFailure = { e ->
                    adapter?.submit(emptyList())
                    b.tvTodoSummary.text = "尚未到期的项目申报截止时间"
                    showState("待办加载失败", e.message ?: "请稍后重试", retry = true)
                },
            )
        }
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
