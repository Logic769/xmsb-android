package com.xmsb.app.ui.admin

import android.graphics.Typeface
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
import androidx.recyclerview.widget.LinearLayoutManager
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.data.model.AdminStats
import com.xmsb.app.databinding.FragmentAdminStatsBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 统计看板：7/30/90 天、四项总量、趋势折线、成功率环、分类分布横条。 */
class AdminStatsFragment : Fragment(), AdminRefreshable {

    private var _binding: FragmentAdminStatsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: AdminStatsViewModel by lazy {
        ViewModelProvider(
            this,
            AdminStatsViewModel.factory((requireActivity().application as App).container),
        )[AdminStatsViewModel::class.java]
    }

    private var adapter: AdminStatsAdapter? = null
    private var stateJob: Job? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentAdminStatsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding
        val statsAdapter = AdminStatsAdapter()
        adapter = statsAdapter
        b.rvStats.layoutManager = LinearLayoutManager(requireContext())
        b.rvStats.adapter = statsAdapter
        b.rvStats.itemAnimator = null

        b.tvRange7.setOnClickListener { viewModel.selectDays(7) }
        b.tvRange30.setOnClickListener { viewModel.selectDays(30) }
        b.tvRange90.setOnClickListener { viewModel.selectDays(90) }
        b.btnRetry.setOnClickListener { viewModel.retry() }

        stateJob = viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
    }

    override fun refresh() {
        viewModel.refresh()
    }

    private fun render(state: AdminStatsViewModel.UiState) {
        val b = _binding ?: return
        renderRangeChips(b, state.days)
        val stats = state.stats
        when {
            state.loading -> showState(b, "加载中…", "", showRetry = false)
            state.error != null -> showState(b, "加载统计数据失败", state.error, showRetry = true)
            stats == null || isStatsEmpty(stats) -> showState(
                b,
                "暂无统计数据",
                "所选时间范围内还没有可统计的文章、分类或任务记录。",
                showRetry = false,
            )
            else -> {
                b.llState.visibility = View.GONE
                b.rvStats.visibility = View.VISIBLE
                adapter?.submit(stats, state.days)
            }
        }
    }

    private fun isStatsEmpty(stats: AdminStats): Boolean {
        val t = stats.totals
        return t.articles == 0 && t.sources == 0 && t.users == 0 && t.activeUsers == 0 &&
            stats.daily.isEmpty() && stats.categories.isEmpty() && stats.jobs.isEmpty()
    }

    private fun renderRangeChips(b: FragmentAdminStatsBinding, days: Int) {
        val ctx = requireContext()
        val red = ContextCompat.getColor(ctx, R.color.ithome_red)
        val normal = ContextCompat.getColor(ctx, R.color.core_text)
        val chips = listOf(7 to b.tvRange7, 30 to b.tvRange30, 90 to b.tvRange90)
        for ((value, view) in chips) {
            val selected = value == days
            view.isSelected = selected
            view.setTextColor(if (selected) red else normal)
            view.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    private fun showState(
        b: FragmentAdminStatsBinding,
        title: String,
        desc: String,
        showRetry: Boolean,
    ) {
        b.rvStats.visibility = View.GONE
        b.llState.visibility = View.VISIBLE
        b.tvStateTitle.text = title
        b.tvStateDesc.text = desc
        b.tvStateDesc.visibility = if (desc.isNotBlank()) View.VISIBLE else View.GONE
        b.btnRetry.visibility = if (showRetry) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        stateJob?.cancel()
        stateJob = null
        _binding?.rvStats?.adapter = null
        adapter = null
        _binding = null
        super.onDestroyView()
    }
}
