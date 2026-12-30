package com.xmsb.app.ui.admin

import android.app.DatePickerDialog
import android.content.res.Configuration
import android.os.Bundle
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.databinding.FragmentAdminLogsBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 操作日志（只读）：动作/用户名/起止日期草稿 + 查询/重置；20 条/页。
 * 日期选择用带 Theme.Xmsb 的 zh-CN Context；起止倒置在本地拦截不发请求。
 */
class AdminLogsFragment : Fragment(), AdminRefreshable {

    private var _binding: FragmentAdminLogsBinding? = null
    private val binding get() = _binding!!

    private val viewModel: AdminLogsViewModel by lazy {
        ViewModelProvider(
            this,
            AdminLogsViewModel.factory((requireActivity().application as App).container),
        )[AdminLogsViewModel::class.java]
    }

    private var adapter: AdminLogsAdapter? = null
    private var stateJob: Job? = null
    private var actionDialog: AlertDialog? = null
    private var datePickerDialog: DatePickerDialog? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentAdminLogsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding
        val logsAdapter = AdminLogsAdapter()
        adapter = logsAdapter
        b.rvLogs.layoutManager = LinearLayoutManager(requireContext())
        b.rvLogs.adapter = logsAdapter
        b.rvLogs.itemAnimator = null

        b.etUsername.doAfterTextChanged { viewModel.setDraftUsername(it?.toString().orEmpty()) }
        b.etUsername.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                submitQuery()
                true
            } else {
                false
            }
        }
        b.tvFilterAction.setOnClickListener { showActionDialog() }
        b.tvFilterDateFrom.setOnClickListener {
            pickDate(viewModel.state.value.draftDateFrom) { date -> viewModel.setDraftDateFrom(date) }
        }
        b.tvFilterDateTo.setOnClickListener {
            pickDate(viewModel.state.value.draftDateTo) { date -> viewModel.setDraftDateTo(date) }
        }
        b.btnQuery.setOnClickListener { submitQuery() }
        b.btnReset.setOnClickListener { viewModel.resetFilters() }
        b.btnPrev.setOnClickListener { viewModel.previousPage() }
        b.btnNext.setOnClickListener { viewModel.nextPage() }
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

    private fun submitQuery() {
        if (!viewModel.applyFilters()) {
            Toast.makeText(requireContext(), "开始日期不能晚于结束日期，请调整后再查询", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showActionDialog() {
        val state = viewModel.state.value
        val options = AdminText.actionFilterOptions()
        val labels = options.map { it.second as CharSequence }.toTypedArray()
        val checked = options.indexOfFirst { it.first == state.draftAction }.coerceAtLeast(0)
        actionDialog?.dismiss()
        val dlg = AlertDialog.Builder(requireContext())
            .setTitle("动作筛选")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                viewModel.setDraftAction(options[which].first)
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnDismissListener { if (actionDialog === dlg) actionDialog = null }
        actionDialog = dlg
        dlg.show()
    }

    /** 与检索/分类页一致：zh-CN + Theme.Xmsb 主题 Context，产出 yyyy-MM-dd。 */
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
            setLocale(Locale.forLanguageTag("zh-CN"))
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

    private fun render(state: AdminLogsViewModel.UiState) {
        val b = _binding ?: return
        if (b.etUsername.text?.toString() != state.draftUsername) {
            b.etUsername.setText(state.draftUsername)
            b.etUsername.setSelection(state.draftUsername.length)
        }
        b.tvFilterAction.text = "动作：${AdminText.actionFilterLabel(state.draftAction)}"
        b.tvFilterDateFrom.text = "开始：${state.draftDateFrom.ifBlank { "不限" }}"
        b.tvFilterDateTo.text = "结束：${state.draftDateTo.ifBlank { "不限" }}"
        adapter?.submit(state.items)

        when {
            state.loading -> showState(b, "加载中…", "", showRetry = false)
            state.error != null -> showState(b, "加载操作日志失败", state.error, showRetry = true)
            state.items.isEmpty() -> {
                val filtered = state.appliedAction != null ||
                    state.appliedUsername.isNotBlank() ||
                    state.appliedDateFrom.isNotBlank() ||
                    state.appliedDateTo.isNotBlank()
                showState(
                    b,
                    "暂无操作日志",
                    if (filtered) "没有符合筛选条件的操作日志，试试调整条件。" else "还没有记录到操作日志。",
                    showRetry = false,
                )
            }
            else -> {
                b.llState.visibility = View.GONE
                b.rvLogs.visibility = View.VISIBLE
            }
        }

        val showPager = !state.loading && state.error == null && state.total > 0
        b.llPager.visibility = if (showPager) View.VISIBLE else View.GONE
        if (showPager) {
            val pages = AdminLogsViewModel.totalPages(state.total)
            b.tvPageInfo.text = "第 ${state.page} / $pages 页 · 共 ${state.total} 条"
            val canPrev = state.page > 1
            val canNext = state.page < pages
            b.btnPrev.isEnabled = canPrev
            b.btnPrev.alpha = if (canPrev) 1f else 0.4f
            b.btnNext.isEnabled = canNext
            b.btnNext.alpha = if (canNext) 1f else 0.4f
        }
    }

    private fun showState(
        b: FragmentAdminLogsBinding,
        title: String,
        desc: String,
        showRetry: Boolean,
    ) {
        b.rvLogs.visibility = View.GONE
        b.llState.visibility = View.VISIBLE
        b.tvStateTitle.text = title
        b.tvStateDesc.text = desc
        b.tvStateDesc.visibility = if (desc.isNotBlank()) View.VISIBLE else View.GONE
        b.btnRetry.visibility = if (showRetry) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        actionDialog?.dismiss()
        actionDialog = null
        datePickerDialog?.dismiss()
        datePickerDialog = null
        stateJob?.cancel()
        stateJob = null
        _binding?.rvLogs?.adapter = null
        adapter = null
        _binding = null
        super.onDestroyView()
    }
}
