package com.xmsb.app.ui.admin

import android.os.Bundle
import android.content.DialogInterface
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
import com.xmsb.app.data.model.User
import com.xmsb.app.databinding.FragmentAdminUsersBinding
import com.xmsb.app.ui.common.UiAnnouncer
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 账号管理（M6 第二批可写）：
 * - 顶部「共 N 个账号 + 新增账号」，仅成功空列表可进入新增；刷新失败/加载中禁用；q/角色/状态草稿 + 查询回第 1 页；10 条/页；
 * - 卡片操作：切换角色（单选 -> PATCH {role}）、启用/禁用（PATCH {status}）、重置密码（确认 -> reset-password -> 一次性临时密码弹窗）；
 * - 管理员不能重置自己的密码：用 App.container.authRepository.currentUser()?.id 判断，自身卡片隐藏「重置密码」（VM 亦有兜底）；
 * - 成功/失败/临时密码均为 VM 的一次性事件（SharedFlow）：成功 Toast + 刷新；临时密码只弹一次弹窗。
 */
class AdminUsersFragment : Fragment(), AdminRefreshable {

    private var _binding: FragmentAdminUsersBinding? = null
    private val binding get() = _binding!!

    private val viewModel: AdminUsersViewModel by lazy {
        ViewModelProvider(
            this,
            AdminUsersViewModel.factory((requireActivity().application as App).container),
        )[AdminUsersViewModel::class.java]
    }

    /** 当前登录管理员 id：与 VM 同源（App.container.authRepository.currentUser()?.id）。 */
    private val selfUserId: Int
        get() = (requireActivity().application as App).container.authRepository.currentUser()?.id ?: -1

    private var adapter: AdminUsersAdapter? = null
    private var stateJob: Job? = null
    private var eventJob: Job? = null
    private var roleDialog: AlertDialog? = null
    private var statusDialog: AlertDialog? = null
    private var switchRoleDialog: AlertDialog? = null
    private var resetConfirmDialog: AlertDialog? = null
    private var errorDialog: AlertDialog? = null
    private var createSheet: UserCreateSheet? = null
    private var tempPasswordDialog: TempPasswordDialog? = null
    private val stateAnnouncer = UiAnnouncer()

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentAdminUsersBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding
        val usersAdapter = AdminUsersAdapter(
            selfUserId = selfUserId,
            onRole = { user -> showSwitchRoleDialog(user) },
            onToggleStatus = { user -> viewModel.toggleStatus(user) },
            onResetPassword = { user -> confirmResetPassword(user) },
        )
        adapter = usersAdapter
        b.rvUsers.layoutManager = LinearLayoutManager(requireContext())
        b.rvUsers.adapter = usersAdapter
        b.rvUsers.itemAnimator = null

        b.etQuery.doAfterTextChanged { viewModel.setDraftQuery(it?.toString().orEmpty()) }
        b.etQuery.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                viewModel.applyFilters()
                true
            } else {
                false
            }
        }
        b.btnQuery.setOnClickListener { viewModel.applyFilters() }
        b.tvFilterRole.setOnClickListener { showRoleDialog() }
        b.tvFilterStatus.setOnClickListener { showStatusDialog() }
        b.btnPrev.setOnClickListener { viewModel.previousPage() }
        b.btnNext.setOnClickListener { viewModel.nextPage() }
        b.btnRetry.setOnClickListener { viewModel.retry() }
        b.btnStaleRefresh.setOnClickListener { viewModel.refresh() }
        b.btnAddUser.setOnClickListener { if (canWrite()) openCreateSheet() }
        b.btnStateAddUser.setOnClickListener { if (canWrite()) openCreateSheet() }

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

    // ---- 筛选下拉（草稿） ----

    private fun showRoleDialog() {
        val ctx = context ?: return
        val state = viewModel.state.value
        val options = AdminText.ROLE_OPTIONS
        val labels = options.map { it.second as CharSequence }.toTypedArray()
        val checked = options.indexOfFirst { it.first == state.draftRole }.coerceAtLeast(0)
        roleDialog?.dismiss()
        val dlg = AlertDialog.Builder(ctx)
            .setTitle("角色筛选")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                viewModel.setDraftRole(options[which].first)
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnDismissListener { if (roleDialog === dlg) roleDialog = null }
        roleDialog = dlg
        dlg.show()
    }

    private fun showStatusDialog() {
        val ctx = context ?: return
        val state = viewModel.state.value
        val options = AdminText.STATUS_OPTIONS
        val labels = options.map { it.second as CharSequence }.toTypedArray()
        val checked = options.indexOfFirst { it.first == state.draftStatus }.coerceAtLeast(0)
        statusDialog?.dismiss()
        val dlg = AlertDialog.Builder(ctx)
            .setTitle("状态筛选")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                viewModel.setDraftStatus(options[which].first)
                dialog.dismiss()
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnDismissListener { if (statusDialog === dlg) statusDialog = null }
        statusDialog = dlg
        dlg.show()
    }

    // ---- 一次性事件（SharedFlow） ----

    private fun handleEvent(event: AdminUsersEvent) {
        when (event) {
            is AdminUsersEvent.Toast -> toast(event.message)
            is AdminUsersEvent.Created -> {
                createSheet?.dismiss()
                toast(event.message)
            }
            is AdminUsersEvent.TempPassword -> {
                createSheet?.dismiss()
                showTempPassword(event.username, event.password, event.fromCreate)
            }
            is AdminUsersEvent.FormError -> {
                val sheet = createSheet
                if (sheet != null && sheet.isShowing) {
                    sheet.showError(event.message)
                } else {
                    showErrorDialog(event.message)
                }
            }
            is AdminUsersEvent.ActionError -> showErrorDialog(event.message)
            is AdminUsersEvent.AccessBlocked -> {
                createSheet?.clearSensitive()
                createSheet?.dismiss()
                switchRoleDialog?.dismiss()
                resetConfirmDialog?.dismiss()
                showErrorDialog("${event.access.title()}\n${event.access.message()}")
            }
        }
    }

    // ---- 新增账号（UserCreateSheet） ----

    /** 与 VM 写条件一致：!loading && !stale && !accessBlocked.blocked。 */
    private fun canWrite(): Boolean {
        val state = viewModel.state.value
        return !state.loading && !state.stale && !state.accessBlocked.blocked
    }

    private fun openCreateSheet() {
        if (!isAdded) return
        if (!canWrite()) return
        val ctx = context ?: return
        createSheet?.dismiss()
        val sheet = UserCreateSheet(
            context = ctx,
            onSubmit = { form -> viewModel.submitCreateUser(form) },
            onDismissed = { closed -> if (createSheet === closed) createSheet = null },
        )
        createSheet = sheet
        sheet.show()
    }

    // ---- 卡片操作弹窗 ----

    private fun showSwitchRoleDialog(user: User) {
        val ctx = context ?: return
        val values = arrayOf(AdminUsersViewModel.ROLE_USER, AdminUsersViewModel.ROLE_ADMIN)
        val labels = arrayOf("普通用户", "管理员")
        val currentRole = user.role.trim().lowercase(Locale.ROOT)
        val checked = values.indexOf(currentRole).coerceAtLeast(0)
        switchRoleDialog?.dismiss()
        val label = user.username.ifBlank { "ID ${user.id}" }
        val dlg = AlertDialog.Builder(ctx)
            .setTitle("切换角色：$label")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                viewModel.changeRole(user, values[which])
            }
            .setNegativeButton("取消", null)
            .create()
        dlg.setOnDismissListener { if (switchRoleDialog === dlg) switchRoleDialog = null }
        switchRoleDialog = dlg
        dlg.show()
    }

    private fun confirmResetPassword(user: User) {
        val ctx = context ?: return
        if (user.id == selfUserId) {
            // 自身卡片已隐藏「重置密码」；这里再兜底一次
            showErrorDialog("不能重置当前登录账号的密码")
            return
        }
        resetConfirmDialog?.dismiss()
        val name = user.username.ifBlank { "ID ${user.id}" }
        val dlg = AlertDialog.Builder(ctx)
            .setTitle("重置密码")
            .setMessage("确定重置账号「$name」的密码吗？\n\n重置后将生成一次性临时密码，该账号的现有登录会话会被强制下线，首次登录须修改密码。")
            .setNegativeButton("取消", null)
            .setPositiveButton("重置") { _, _ -> viewModel.resetPassword(user) }
            .create()
        dlg.setOnDismissListener { if (resetConfirmDialog === dlg) resetConfirmDialog = null }
        resetConfirmDialog = dlg
        dlg.show()
    }

    /** 一次性临时密码弹窗：密码只存在弹窗内存里，关闭即清空（FM 重建/切后台不会重放）。 */
    private fun showTempPassword(username: String, password: String, fromCreate: Boolean) {
        val ctx = context ?: return
        if (password.isEmpty()) return
        tempPasswordDialog?.dismissAndClear()
        val dlg = TempPasswordDialog(
            context = ctx,
            username = username,
            password = password,
            fromCreate = fromCreate,
            onDismissed = { closed -> if (tempPasswordDialog === closed) tempPasswordDialog = null },
        )
        tempPasswordDialog = dlg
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

    private fun render(state: AdminUsersViewModel.UiState) {
        val b = _binding ?: return
        val hasCached = state.items.isNotEmpty()
        val staleWithCache = state.stale && hasCached
        b.btnStaleRefresh.visibility = if (staleWithCache) View.VISIBLE else View.GONE
        b.tvUsersCount.text = if (staleWithCache) {
            "共 ${state.items.size} 个账号 · 更新失败，当前显示上次结果（请刷新成功后再操作）"
        } else {
            "共 ${state.total} 个账号"
        }
        if (state.accessBlocked.blocked) {
            val access = state.accessBlocked
            adapter?.submit(emptyList(), emptySet(), readOnly = true)
            b.btnAddUser.isEnabled = false
            b.btnAddUser.alpha = 0.4f
            b.btnQuery.isEnabled = false
            b.btnQuery.alpha = 0.4f
            b.btnStaleRefresh.visibility = View.GONE
            showState(b, access.title(), access.message(), showRetry = false, showAdd = false)
            b.llPager.visibility = View.GONE
            val msg = "${access.title()}，${access.message()}"
            if (stateAnnouncer.shouldAnnounce(msg)) b.llState.announceForAccessibility(msg)
            return
        }
        // 写保护以 ViewModel 的 loading/stale 为准：刷新成功前不恢复新增入口
        val canWrite = !state.loading && !state.stale && !state.accessBlocked.blocked
        b.btnAddUser.isEnabled = canWrite
        b.btnAddUser.alpha = if (canWrite) 1f else 0.4f
        b.btnQuery.isEnabled = true
        b.btnQuery.alpha = 1f
        if (b.etQuery.text?.toString() != state.draftQuery) {
            b.etQuery.setText(state.draftQuery)
            b.etQuery.setSelection(state.draftQuery.length)
        }
        val roleLabel = AdminText.ROLE_OPTIONS.firstOrNull { it.first == state.draftRole }?.second ?: "全部"
        val statusLabel = AdminText.STATUS_OPTIONS.firstOrNull { it.first == state.draftStatus }?.second ?: "全部"
        b.tvFilterRole.text = "角色：$roleLabel"
        b.tvFilterStatus.text = "状态：$statusLabel"
        adapter?.submit(state.items, state.inFlight, readOnly = !canWrite)

        when {
            staleWithCache -> {
                b.llState.visibility = View.GONE
                b.rvUsers.visibility = View.VISIBLE
            }
            state.loading -> showState(b, "加载中…", "", showRetry = false, showAdd = false)
            state.stale -> showState(b, "加载账号失败", state.error ?: "请刷新后重试", showRetry = true, showAdd = false)
            state.error != null -> showState(b, "加载账号失败", state.error, showRetry = true, showAdd = false)
            state.items.isEmpty() -> {
                val filtered = state.appliedQuery.isNotBlank() ||
                    state.appliedRole != null || state.appliedStatus != null
                showState(
                    b,
                    "暂无账号",
                    if (filtered) "没有符合筛选条件的账号，试试调整关键词或筛选。" else "还没有可展示的账号，可点击「新增账号」创建。",
                    showRetry = false,
                    showAdd = true,
                )
            }
            else -> {
                b.llState.visibility = View.GONE
                b.rvUsers.visibility = View.VISIBLE
            }
        }

        val showPager = !state.loading && !state.stale && state.error == null && state.total > 0
        b.llPager.visibility = if (showPager) View.VISIBLE else View.GONE
        if (showPager) {
            val pages = AdminUsersViewModel.totalPages(state.total)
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
        b: FragmentAdminUsersBinding,
        title: String,
        desc: String,
        showRetry: Boolean,
        showAdd: Boolean,
    ) {
        b.rvUsers.visibility = View.GONE
        b.llState.visibility = View.VISIBLE
        b.tvStateTitle.text = title
        b.tvStateDesc.text = desc
        b.tvStateDesc.visibility = if (desc.isNotBlank()) View.VISIBLE else View.GONE
        b.btnRetry.visibility = if (showRetry) View.VISIBLE else View.GONE
        b.btnStateAddUser.visibility = if (showAdd) View.VISIBLE else View.GONE
    }

    override fun onDestroyView() {
        createSheet?.dismiss()
        createSheet = null
        tempPasswordDialog?.dismissAndClear()
        tempPasswordDialog = null
        roleDialog?.dismiss()
        roleDialog = null
        statusDialog?.dismiss()
        statusDialog = null
        switchRoleDialog?.dismiss()
        switchRoleDialog = null
        resetConfirmDialog?.dismiss()
        resetConfirmDialog = null
        errorDialog?.dismiss()
        errorDialog = null
        stateJob?.cancel()
        stateJob = null
        eventJob?.cancel()
        eventJob = null
        _binding?.rvUsers?.adapter = null
        adapter = null
        _binding = null
        super.onDestroyView()
    }
}
