package com.xmsb.app.ui.admin

import android.os.Bundle
import android.content.DialogInterface
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.xmsb.app.App
import com.xmsb.app.data.model.AdminSite
import com.xmsb.app.databinding.FragmentAdminSitesBinding
import com.xmsb.app.ui.common.UiAnnouncer
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 站点管理（M6 第二批可写）：
 * - 仅成功空列表可进入「新增站点」，加载中/刷新失败禁用，旧缓存只读展示；
 * - 卡片操作：编辑（SiteEditSheet）/ 启用停用（直接 PATCH {enabled:!enabled}）/ 删除（确认弹窗，接口型站点额外提示接口配置与请求头一并删除）；
 * - 写入成功/失败/表单错误均为 VM 的一次性事件（SharedFlow）：成功 Toast，表单错误留在 Sheet 内不关闭，列表操作失败弹错误对话框；
 * - 写失败不覆盖列表 state.error；列表刷新仍由 VM 负责。
 */
class AdminSitesFragment : Fragment(), AdminRefreshable {

    private var _binding: FragmentAdminSitesBinding? = null
    private val binding get() = _binding!!

    private val viewModel: AdminSitesViewModel by lazy {
        ViewModelProvider(
            this,
            AdminSitesViewModel.factory((requireActivity().application as App).container),
        )[AdminSitesViewModel::class.java]
    }

    private var adapter: AdminSitesAdapter? = null
    private var stateJob: Job? = null
    private var eventJob: Job? = null
    private var editSheet: SiteEditSheet? = null
    private var confirmDialog: AlertDialog? = null
    private var errorDialog: AlertDialog? = null
    private val stateAnnouncer = UiAnnouncer()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentAdminSitesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding
        val sitesAdapter = AdminSitesAdapter(
            onEdit = { site -> openSiteSheet(site) },
            onToggle = { site -> viewModel.toggleSite(site) },
            onDelete = { site -> confirmDeleteSite(site) },
        )
        adapter = sitesAdapter
        b.rvSites.layoutManager = LinearLayoutManager(requireContext())
        b.rvSites.adapter = sitesAdapter
        b.rvSites.itemAnimator = null
        b.btnRetry.setOnClickListener { viewModel.refresh() }
        b.btnStaleRefresh.setOnClickListener { viewModel.refresh() }
        b.btnAddSite.setOnClickListener { openSiteSheet(null) }
        b.btnStateAdd.setOnClickListener { openSiteSheet(null) }

        stateJob = viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
        eventJob = viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.events.collect { handleEvent(it) }
            }
        }
    }

    override fun refresh() {
        viewModel.refresh()
    }

    private fun render(state: AdminSitesViewModel.UiState) {
        val b = _binding ?: return
        val hasCached = state.sites.isNotEmpty()
        val staleWithCache = state.stale && hasCached
        b.btnStaleRefresh.visibility = if (staleWithCache) View.VISIBLE else View.GONE
        b.tvSitesCount.text = if (staleWithCache) {
            "共 ${state.sites.size} 个站点 · 更新失败，当前显示上次结果（请刷新成功后再操作）"
        } else {
            "共 ${state.total} 个站点"
        }
        if (state.accessBlocked.blocked) {
            val access = state.accessBlocked
            adapter?.submit(state.sites, state.inFlight, readOnly = true)
            b.btnAddSite.isEnabled = false
            b.btnAddSite.alpha = 0.4f
            b.btnStaleRefresh.visibility = View.GONE
            showState(b, access.title(), access.message(), showRetry = false, showAdd = false)
            val msg = "${access.title()}，${access.message()}"
            if (stateAnnouncer.shouldAnnounce(msg)) b.llState.announceForAccessibility(msg)
            return
        }
        // 写保护以 ViewModel 的 loading/stale 为准：刷新成功前不恢复新增入口
        val canWrite = !state.loading && !state.stale && !state.accessBlocked.blocked
        b.btnAddSite.isEnabled = canWrite
        b.btnAddSite.alpha = if (canWrite) 1f else 0.4f
        adapter?.submit(state.sites, state.inFlight, readOnly = !canWrite)
        when {
            staleWithCache -> {
                b.llState.visibility = View.GONE
                b.rvSites.visibility = View.VISIBLE
            }
            state.loading -> showState(b, "加载中…", "", showRetry = false, showAdd = false)
            state.stale -> showState(b, "加载站点失败", state.error ?: "请刷新后重试", showRetry = true, showAdd = false)
            state.error != null -> showState(b, "加载站点失败", state.error, showRetry = true, showAdd = false)
            state.sites.isEmpty() -> showState(
                b,
                "暂无站点",
                "管理台还没有可展示的站点配置，可点击「新增站点」添加。",
                showRetry = false,
                showAdd = true,
            )
            else -> {
                b.llState.visibility = View.GONE
                b.rvSites.visibility = View.VISIBLE
            }
        }
    }

    private fun showState(
        b: FragmentAdminSitesBinding,
        title: String,
        desc: String,
        showRetry: Boolean,
        showAdd: Boolean,
    ) {
        b.rvSites.visibility = View.GONE
        b.llState.visibility = View.VISIBLE
        b.tvStateTitle.text = title
        b.tvStateDesc.text = desc
        b.tvStateDesc.visibility = if (desc.isNotBlank()) View.VISIBLE else View.GONE
        b.btnRetry.visibility = if (showRetry) View.VISIBLE else View.GONE
        b.btnStateAdd.visibility = if (showAdd) View.VISIBLE else View.GONE
    }

    // ---- 一次性事件（SharedFlow） ----

    private fun handleEvent(event: AdminSitesEvent) {
        when (event) {
            is AdminSitesEvent.Saved -> {
                editSheet?.dismiss()
                toast(event.message)
            }
            is AdminSitesEvent.Completed -> toast(event.message)
            is AdminSitesEvent.FormError -> {
                val sheet = editSheet
                if (sheet != null && sheet.isShowing) {
                    sheet.showError(event.message)
                } else {
                    showErrorDialog(event.message)
                }
            }
            is AdminSitesEvent.ActionError -> showErrorDialog(event.message)
            is AdminSitesEvent.AccessBlocked -> {
                editSheet?.dismiss()
                confirmDialog?.dismiss()
                showErrorDialog("${event.access.title()}\n${event.access.message()}")
            }
        }
    }

    // ---- 新增 / 编辑 ----

    /** 与 VM 写条件一致：!loading && !stale && !accessBlocked.blocked。 */
    private fun canWrite(): Boolean {
        val state = viewModel.state.value
        return !state.loading && !state.stale && !state.accessBlocked.blocked
    }

    private fun openSiteSheet(site: AdminSite?) {
        if (!isAdded) return
        if (!canWrite()) return
        val ctx = context ?: return
        editSheet?.dismiss()
        val sheet = SiteEditSheet(
            context = ctx,
            existing = site,
            onSave = { form -> viewModel.submitSite(form, site) },
            onDismissed = { closed -> if (editSheet === closed) editSheet = null },
        )
        editSheet = sheet
        sheet.show()
    }

    // ---- 删除（确认弹窗） ----

    private fun confirmDeleteSite(site: AdminSite) {
        val ctx = context ?: return
        confirmDialog?.dismiss()
        val name = site.name.ifBlank { "未命名站点" }
        val message = if (site.hasApi) {
            "确定删除站点「$name」吗？\n\n该站点为接口型站点，将同时删除该站点的接口配置与请求头，且不可恢复。"
        } else {
            "确定删除站点「$name」吗？此操作不可恢复。"
        }
        val dlg = AlertDialog.Builder(ctx)
            .setTitle("删除站点")
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ -> viewModel.deleteSite(site) }
            .create()
        dlg.setOnDismissListener { if (confirmDialog === dlg) confirmDialog = null }
        confirmDialog = dlg
        dlg.show()
    }

    private fun showErrorDialog(message: String) {
        val ctx = context ?: return
        val previousFocus = activity?.currentFocus
        errorDialog?.dismiss()
        val dlg = AlertDialog.Builder(ctx)
            .setTitle("操作失败")
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .create()
        dlg.setOnShowListener {
            dlg.getButton(DialogInterface.BUTTON_POSITIVE)?.requestFocus()
        }
        dlg.setOnDismissListener {
            if (errorDialog === dlg) errorDialog = null
            previousFocus?.takeIf { it.isAttachedToWindow }?.requestFocus()
        }
        errorDialog = dlg
        dlg.show()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx.applicationContext, message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        editSheet?.dismiss()
        editSheet = null
        confirmDialog?.dismiss()
        confirmDialog = null
        errorDialog?.dismiss()
        errorDialog = null
        stateJob?.cancel()
        stateJob = null
        eventJob?.cancel()
        eventJob = null
        _binding?.rvSites?.adapter = null
        adapter = null
        _binding = null
        super.onDestroyView()
    }
}
