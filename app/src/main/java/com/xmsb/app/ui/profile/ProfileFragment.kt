package com.xmsb.app.ui.profile

import android.Manifest
import android.app.TimePickerDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.widget.EditText
import android.widget.ImageView
import android.widget.RelativeLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatDelegate
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.Fragment
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import coil.Coil
import coil.annotation.ExperimentalCoilApi
import com.xmsb.app.App
import com.xmsb.app.BuildConfig
import com.xmsb.app.R
import com.xmsb.app.databinding.FragmentProfileBinding
import com.xmsb.app.ui.admin.AdminText
import com.xmsb.app.ui.common.UiAnnouncer
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.UiStateBinder
import com.xmsb.app.ui.login.LoginActivity
import com.xmsb.app.ui.admin.AdminActivity
import com.xmsb.app.ui.job.JobsActivity
import com.google.android.flexbox.FlexboxLayout
import com.xmsb.app.ui.main.MainActivity
import com.xmsb.app.ui.notification.NotificationsActivity
import com.xmsb.app.util.dpInt
import com.xmsb.app.util.formatDateTime
import com.xmsb.app.util.AppMotion
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import java.util.Locale

/**
 * 个人中心（M5，样式照 IT之家 fragment_me 重做）：
 * - 头部：65dp 圆形首字头像、15sp 昵称、管理员红描边标签、软灰胶囊（部门 / 账号创建日期）；
 *   管理员右上贴边胶囊「管理控制台」（M6）
 * - 个人内容快捷入口（20dp 灰图标 + 12sp 标签，选中变主色）：我的收藏 / 浏览历史
 * - 唯一「软件设置」行：通用（个性化设置/消息通知/清除缓存/关于）与账户（账户信息/修改密码/退出登录）
 * - 各面板：列表、分页（10/20/50）、空/错/加载态、批量取消、清空历史、设置保存、改密 5 条规则
 */
class ProfileFragment : Fragment() {

    private var _binding: FragmentProfileBinding? = null
    private val binding get() = _binding!!

    private val viewModel: ProfileViewModel by lazy {
        ViewModelProvider(
            this,
            ProfileViewModel.factory((requireActivity().application as App).container),
        )[ProfileViewModel::class.java]
    }

    private lateinit var favAdapter: FavoriteAdapter
    private lateinit var histAdapter: HistoryAdapter
    private val ruleViews = ArrayList<TextView>()
    private val quickTabIcons = ArrayList<ImageView>()
    private val quickTabLabels = ArrayList<TextView>()
    private var timePickerDialog: TimePickerDialog? = null
    private var confirmDialog: AlertDialog? = null
    private var suppressSwPush = false
    private var suppressSwTheme = false
    private var backCallback: OnBackPressedCallback? = null
    private var lastEventId = -1L
    private var cacheSizeJob: Job? = null
    private var firstResume = true
    private var lastRenderedTab = -1
    private val favAnnouncer = UiAnnouncer()
    private val favStateAnnouncer = UiAnnouncer()
    private val histStateAnnouncer = UiAnnouncer()

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* 结果不影响开关：拒绝时后台轮询会自动跳过本地通知 */ }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentProfileBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val b = binding
        lastEventId = viewModel.state.value.event?.id ?: -1L

        backCallback = object : OnBackPressedCallback(false) {
            override fun handleOnBackPressed() {
                viewModel.closePanel()
            }
        }
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, backCallback!!)
        b.ivPanelBack.setOnClickListener { viewModel.closePanel() }
        b.llRowSoftware.setOnClickListener { viewModel.selectTab(ProfileViewModel.TAB_SOFTWARE) }

        // ---- 头部 ----
        b.llLogout.setOnClickListener { confirmLogout() }
        b.llLockedLogout.setOnClickListener { confirmLogout() }
        b.llSoftwarePref.setOnClickListener {
            viewModel.selectTab(ProfileViewModel.TAB_SETTINGS, fromParent = true)
        }
        b.llSoftwareNotif.setOnClickListener { openNotifications() }
        b.llSoftwareCache.setOnClickListener { confirmClearCache() }
        b.llSoftwareAbout.setOnClickListener { showAboutDialog() }
        b.llSoftwareJobs.setOnClickListener { openJobsPage() }
        b.llSoftwareAccount.setOnClickListener {
            viewModel.selectTab(ProfileViewModel.TAB_ACCOUNT, fromParent = true)
        }
        b.llAccountPassword.setOnClickListener {
            viewModel.selectTab(ProfileViewModel.TAB_PASSWORD, fromParent = true)
        }
        b.tvAdmin.setOnClickListener {
            val user = (requireActivity().application as App).container.authRepository.currentUser()
            if (user == null || !user.isAdminRole) {
                Toast.makeText(requireContext(), "无权限访问管理控制台", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (user.mustChangePassword) {
                Toast.makeText(requireContext(), "请先修改初始密码", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            openAdminConsole()
        }

        // ---- 个人内容快捷入口：我的收藏 / 浏览历史（设置项统一收纳在「软件设置」） ----
        b.tabFavorites.setOnClickListener { viewModel.selectTab(ProfileViewModel.TAB_FAVORITES) }
        b.tabHistory.setOnClickListener { viewModel.selectTab(ProfileViewModel.TAB_HISTORY) }
        quickTabIcons.addAll(listOf(b.ivTabFavorites, b.ivTabHistory))
        quickTabLabels.addAll(listOf(b.tvTabFavorites, b.tvTabHistory))

        // ---- 我的收藏 ----
        favAdapter = FavoriteAdapter(
            onToggle = { id -> viewModel.toggleFavSelect(id) },
            onOpen = { item -> openArticle(item.articleId) },
            onRemove = { id -> viewModel.removeFavorite(id) },
        )
        b.rvFavorites.layoutManager = LinearLayoutManager(requireContext())
        b.rvFavorites.adapter = favAdapter
        b.rvFavorites.itemAnimator = null
        b.cbSelectAll.setOnClickListener { viewModel.toggleFavSelectAll() }
        b.tvFavBatch.setOnClickListener { viewModel.removeSelectedFavorites() }
        b.btnFavRetry.setOnClickListener { viewModel.loadFavorites() }
        b.btnFavPrev.setOnClickListener {
            val s = viewModel.state.value
            viewModel.changeFavPage((s.favPendingPage ?: s.favPage) - 1)
        }
        b.btnFavNext.setOnClickListener {
            val s = viewModel.state.value
            viewModel.changeFavPage((s.favPendingPage ?: s.favPage) + 1)
        }
        b.tvFavNotice.setOnClickListener {
            val s = viewModel.state.value
            if (s.favRemoveFailed.isNotEmpty()) viewModel.retryFailedFavorites() else viewModel.loadFavorites()
        }

        // ---- 浏览历史 ----
        histAdapter = HistoryAdapter(onOpen = { item -> openArticle(item.articleId) })
        b.rvHistory.layoutManager = LinearLayoutManager(requireContext())
        b.rvHistory.adapter = histAdapter
        b.rvHistory.itemAnimator = null
        b.tvClearHistory.setOnClickListener { confirmClearHistory() }
        b.btnHistRetry.setOnClickListener { viewModel.loadHistory() }
        b.btnHistPrev.setOnClickListener {
            val s = viewModel.state.value
            viewModel.changeHistPage(s.histPage - 1)
        }
        b.btnHistNext.setOnClickListener {
            val s = viewModel.state.value
            viewModel.changeHistPage(s.histPage + 1)
        }

        // ---- 个性化设置 ----
        b.swPush.setOnCheckedChangeListener { _, checked ->
            if (!suppressSwPush) {
                viewModel.setPrefPushEnabled(checked)
                if (checked) requestNotificationPermissionIfNeeded()
            }
        }
        b.llDigestRow.setOnClickListener { pickDigestTime() }
        b.btnSavePref.setOnClickListener { viewModel.savePreferences() }
        b.swTheme.setOnCheckedChangeListener { _, checked ->
            if (suppressSwTheme) return@setOnCheckedChangeListener
            val target = if (checked) 1 else 0
            val container = (requireActivity().application as App).container
            if (container.prefs.darkMode != target) container.prefs.darkMode = target
            AppCompatDelegate.setDefaultNightMode(
                if (checked) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO,
            )
        }
        b.llThemeRow.setOnClickListener { b.swTheme.toggle() }

        // ---- 修改密码
        b.etOldPwd.doAfterTextChanged { viewModel.onOldPwdChange(it?.toString().orEmpty()) }
        b.etNewPwd.doAfterTextChanged { viewModel.onNewPwdChange(it?.toString().orEmpty()) }
        b.etConfirmPwd.doAfterTextChanged { viewModel.onConfirmPwdChange(it?.toString().orEmpty()) }
        b.btnSubmitPwd.setOnClickListener { viewModel.submitPassword() }
        buildRuleViews()

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isHidden) {
            syncChromeFromState()
            viewModel.refreshUser()
        }
        // 首次显示由 VM init 负责首屏加载；之后从公告详情等返回时刷新当前可见 tab
        if (firstResume) {
            firstResume = false
            return
        }
        if (!isHidden && viewModel.state.value.panelOpen) refreshVisibleTab()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // MainActivity 用 show/hide 切 tab，重新显示时不会走 onResume
        if (!hidden) {
            syncChromeFromState()
            viewModel.refreshUser()
            if (viewModel.state.value.panelOpen) refreshVisibleTab()
        }
    }

    private fun refreshVisibleTab() {
        if (!viewModel.state.value.panelOpen) return
        when (viewModel.state.value.tab) {
            ProfileViewModel.TAB_FAVORITES -> viewModel.loadFavorites()
            ProfileViewModel.TAB_HISTORY -> viewModel.loadHistory()
            ProfileViewModel.TAB_SETTINGS -> {
                viewModel.loadPreferences()
                viewModel.loadIndustries()
            }
            ProfileViewModel.TAB_SOFTWARE -> refreshCacheSize()
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            requireContext(),
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            runCatching { notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        }
    }

    override fun onDestroyView() {
        backCallback?.isEnabled = false
        backCallback = null
        suppressSwTheme = false
        timePickerDialog?.dismiss()
        timePickerDialog = null
        confirmDialog?.dismiss()
        confirmDialog = null
        ruleViews.clear()
        quickTabIcons.clear()
        quickTabLabels.clear()
        lastRenderedTab = -1
        _binding = null
        runCatching { mainActivity()?.setBottomBarVisible(true) }
        super.onDestroyView()
    }

    private fun mainActivity(): MainActivity? = activity as? MainActivity

    /** 子面板是否打开（供主壳搜索返回动画结束后决定底栏显隐）。 */
    val isPanelOpen: Boolean
        get() = viewModel.state.value.panelOpen

    private fun syncChromeFromState() {
        val b = _binding ?: return
        val s = viewModel.state.value
        val locked = s.user?.mustChangePassword == true
        val open = s.panelOpen || locked
        b.llPanelTopBar.visibility = if (open) View.VISIBLE else View.GONE
        b.rlProfileHeader.visibility = if (open) View.GONE else View.VISIBLE
        b.llQuickTabs.visibility = if (open) View.GONE else View.VISIBLE
        b.llRowSoftware.visibility = if (open) View.GONE else View.VISIBLE
        b.svProfileHome.visibility = if (open) View.GONE else View.VISIBLE
        // 退出登录仅在「软件设置 → 账户」内；锁定改密时保留专用退出入口
        b.llLockedLogout.visibility = if (locked) View.VISIBLE else View.GONE
        b.ivPanelBack.visibility = if (locked) View.GONE else View.VISIBLE
        b.tvPanelTitle.text = when (s.tab) {
            ProfileViewModel.TAB_FAVORITES -> "我的收藏"
            ProfileViewModel.TAB_HISTORY -> "浏览历史"
            ProfileViewModel.TAB_SETTINGS -> "个性化设置"
            ProfileViewModel.TAB_PASSWORD -> "修改密码"
            ProfileViewModel.TAB_SOFTWARE -> "软件设置"
            else -> "账户"
        }
        backCallback?.isEnabled = open && !locked
        if (!isHidden) mainActivity()?.setBottomBarVisible(!open)
    }

    private fun showAboutDialog() {
        AlertDialog.Builder(requireContext())
            .setTitle("关于申报助手")
            .setMessage("申报助手 v${BuildConfig.VERSION_NAME}\n政策情报与项目申报智能助手")
            .setPositiveButton("确定", null)
            .show()
    }

    private fun confirmClearCache() {
        confirmDialog?.dismiss()
        val dlg = AlertDialog.Builder(requireContext())
            .setTitle("清除缓存")
            .setMessage("确定清除图片缓存吗？不会影响登录状态和收藏数据。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清除") { _, _ -> clearCache() }
            .create()
        dlg.setOnDismissListener { if (confirmDialog === dlg) confirmDialog = null }
        confirmDialog = dlg
        dlg.show()
    }

    @OptIn(ExperimentalCoilApi::class)
    private fun clearCache() {
        val appContext = requireContext().applicationContext
        viewLifecycleOwner.lifecycleScope.launch {
            val ok = try {
                withContext(Dispatchers.IO) {
                    val loader = Coil.imageLoader(appContext)
                    loader.memoryCache?.clear()
                    loader.diskCache?.clear()
                }
                true
            } catch (e: CancellationException) {
                // 页面销毁导致的取消不是清理失败，交还协程取消，勿弹失败提示
                throw e
            } catch (_: Exception) {
                false
            }
            if (isHidden) return@launch
            refreshCacheSize()
            Toast.makeText(
                appContext,
                if (ok) "缓存已清除" else "清除缓存失败，请重试",
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    @OptIn(ExperimentalCoilApi::class)
    private fun refreshCacheSize() {
        val b = _binding ?: return
        if (isHidden) return
        val st = viewModel.state.value
        if (!st.panelOpen || st.tab != ProfileViewModel.TAB_SOFTWARE) return
        val appContext = requireContext().applicationContext
        cacheSizeJob?.cancel()
        b.tvSoftwareCacheSize.text = "计算中…"
        cacheSizeJob = viewLifecycleOwner.lifecycleScope.launch {
            val bytes = withContext(Dispatchers.IO) {
                val loader = Coil.imageLoader(appContext)
                (loader.memoryCache?.size?.toLong() ?: 0L) + (loader.diskCache?.size ?: 0L)
            }
            val current = _binding ?: return@launch
            current.tvSoftwareCacheSize.text = formatCacheSize(bytes)
        }
    }

    private fun formatCacheSize(bytes: Long): String {
        if (bytes <= 0L) return "0 B"
        val kb = 1024.0
        val mb = kb * 1024.0
        return when {
            bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
            bytes >= kb -> String.format(Locale.US, "%.0f KB", bytes / kb)
            else -> "$bytes B"
        }
    }

    private fun openNotifications() {
        val user = (requireActivity().application as App).container.authRepository.currentUser()
        if (user?.mustChangePassword == true) {
            Toast.makeText(requireContext(), "请先修改初始密码", Toast.LENGTH_SHORT).show()
        } else {
            startActivity(Intent(requireContext(), NotificationsActivity::class.java))
            @Suppress("DEPRECATION")
            requireActivity().overridePendingTransition(R.anim.in_right, R.anim.out_left)
        }
    }

    private fun openArticle(articleId: String) {
        if (articleId.isBlank()) return
        mainActivity()?.openArticle(articleId, "")
    }

    @Suppress("DEPRECATION")
    private fun openAdminConsole() {
        startActivity(Intent(requireContext(), AdminActivity::class.java))
        requireActivity().overridePendingTransition(R.anim.in_right, R.anim.out_left)
    }

    @Suppress("DEPRECATION")
    private fun openJobsPage() {
        val user = (requireActivity().application as App).container.authRepository.currentUser()
        if (user == null || !user.isAdminRole) {
            Toast.makeText(requireContext(), "无权限访问作业状态", Toast.LENGTH_SHORT).show()
            return
        }
        if (user.mustChangePassword) {
            Toast.makeText(requireContext(), "请先修改初始密码", Toast.LENGTH_SHORT).show()
            return
        }
        startActivity(Intent(requireContext(), JobsActivity::class.java))
        requireActivity().overridePendingTransition(R.anim.in_right, R.anim.out_left)
    }

    // 对话框

    private fun confirmLogout() {
        confirmDialog?.dismiss()
        val dlg = AlertDialog.Builder(requireContext())
            .setTitle("退出登录")
            .setMessage("确定要退出当前账号吗？")
            .setNegativeButton("取消", null)
            .setPositiveButton("退出") { _, _ -> viewModel.logout() }
            .create()
        dlg.setOnDismissListener { if (confirmDialog === dlg) confirmDialog = null }
        confirmDialog = dlg
        dlg.show()
    }

    private fun confirmClearHistory() {
        confirmDialog?.dismiss()
        val dlg = AlertDialog.Builder(requireContext())
            .setTitle("清空浏览历史")
            .setMessage("确定清空全部浏览历史吗？此操作不可恢复。")
            .setNegativeButton("取消", null)
            .setPositiveButton("清空") { _, _ -> viewModel.clearHistory() }
            .create()
        dlg.setOnDismissListener { if (confirmDialog === dlg) confirmDialog = null }
        confirmDialog = dlg
        dlg.show()
    }

    private fun pickDigestTime() {
        val cur = viewModel.state.value.prefDigestTime
        val parts = cur.split(":")
        val hour = parts.getOrNull(0)?.toIntOrNull()?.coerceIn(0, 23) ?: 9
        val minute = parts.getOrNull(1)?.toIntOrNull()?.coerceIn(0, 59) ?: 0
        timePickerDialog?.dismiss()
        val dlg = TimePickerDialog(
            requireContext(),
            { _, h, m ->
                viewModel.setPrefDigestTime(String.format(java.util.Locale.US, "%02d:%02d", h, m))
            },
            hour,
            minute,
            true,
        )
        dlg.setOnDismissListener { if (timePickerDialog === dlg) timePickerDialog = null }
        timePickerDialog = dlg
        dlg.show()
    }

    // 改密规则行

    private fun buildRuleViews() {
        val container = _binding?.llRules ?: return
        container.removeAllViews()
        ruleViews.clear()
        val ctx = requireContext()
        for (i in 0 until 5) {
            val tv = TextView(ctx).apply {
                textSize = 12f
                setPadding(0, dpInt(1f), 0, dpInt(1f))
                setTextColor(ContextCompat.getColor(ctx, R.color.desc_text))
            }
            container.addView(tv)
            ruleViews.add(tv)
        }
    }

    // 渲染

    private fun render(state: ProfileViewModel.UiState) {
        val b = _binding ?: return
        if (isHidden || !state.panelOpen || state.tab != ProfileViewModel.TAB_SOFTWARE) cacheSizeJob?.cancel()

        syncChromeFromState()
        renderHeader(state)
        renderTabs(state)
        when (state.tab) {
            ProfileViewModel.TAB_FAVORITES -> renderFavorites(state)
            ProfileViewModel.TAB_HISTORY -> renderHistory(state)
            ProfileViewModel.TAB_SETTINGS -> renderSettings(state)
            ProfileViewModel.TAB_PASSWORD -> renderPassword(state)
            ProfileViewModel.TAB_SOFTWARE -> renderSoftware(state)
            ProfileViewModel.TAB_ACCOUNT -> renderAccount(state)
        }

        val event = state.event
        if (event != null && event.id != lastEventId) {
            lastEventId = event.id
            Toast.makeText(requireContext(), event.text, Toast.LENGTH_SHORT).show()
            if (event.loggedOut) {
                val ctx = requireContext()
                startActivity(
                    Intent(ctx, LoginActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                    },
                )
                activity?.finish()
            }
        }
    }

    private fun renderHeader(state: ProfileViewModel.UiState) {
        val b = _binding ?: return
        val u = state.user
        val name = u?.displayName?.takeIf { it.isNotBlank() }
            ?: u?.username?.takeIf { it.isNotBlank() }
            ?: "用户"
        b.tvAvatar.text = name.trim().firstOrNull()?.uppercase() ?: "?"
        b.tvUserName.text = name
        b.tvPillDept.text = u?.department?.takeIf { it.isNotBlank() } ?: "未填写部门"
        val createdRaw = u?.createdAt?.takeIf { it.isNotBlank() }?.let { formatDateTime(it) } ?: "暂无日期"
        val createdDate = createdRaw.takeIf { it.length >= 10 && it[4] == '-' && it[7] == '-' }?.take(10)
        b.tvPillCreated.text = if (createdDate != null) "$createdDate 加入" else createdRaw
        val isAdmin = u?.isAdminRole == true
        b.tvAdminTag.visibility = if (isAdmin) View.VISIBLE else View.GONE
        b.tvAdmin.visibility = if (isAdmin) View.VISIBLE else View.GONE
        b.llSoftwareJobs.visibility = if (isAdmin) View.VISIBLE else View.GONE
        // 管理员时右上胶囊占位，给昵称/胶囊行让出右侧空间（对应 IT之家 FlexboxLayout marginEnd 78dp）；
        // 胶囊宽度按实际测量值 + 8dp 计算，字体放大时也不会侵入昵称行。
        val lp = b.llUserInfo.layoutParams as RelativeLayout.LayoutParams
        val wantEnd = if (isAdmin) {
            b.tvAdmin.measure(
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                View.MeasureSpec.makeMeasureSpec(dpInt(36f), View.MeasureSpec.EXACTLY),
            )
            b.tvAdmin.measuredWidth + dpInt(8f)
        } else {
            dpInt(8f)
        }
        if (lp.marginEnd != wantEnd) {
            lp.marginEnd = wantEnd
            b.llUserInfo.layoutParams = lp
        }
    }

    private fun renderTabs(state: ProfileViewModel.UiState) {
        val b = _binding ?: return
        val red = ContextCompat.getColor(requireContext(), R.color.ithome_red)
        val normalIcon = ContextCompat.getColor(requireContext(), R.color.me_icon_tint)
        val normalText = ContextCompat.getColor(requireContext(), R.color.core_text)
        val locked = state.user?.mustChangePassword == true
        for (i in quickTabIcons.indices) {
            val selected = state.panelOpen && i == state.tab
            ImageViewCompat.setImageTintList(
                quickTabIcons[i],
                ColorStateList.valueOf(if (selected) red else normalIcon),
            )
            quickTabLabels[i].setTextColor(if (selected) red else normalText)
            // 初始密码未改时后端只放行改密接口：其余 3 个入口置灰不可进（对齐网页端路由守卫）
            val dim = if (locked && i != ProfileViewModel.TAB_PASSWORD) 0.35f else 1f
            quickTabIcons[i].alpha = dim
            quickTabLabels[i].alpha = dim
        }
        b.llFavPanel.visibility = if (state.panelOpen && state.tab == ProfileViewModel.TAB_FAVORITES) View.VISIBLE else View.GONE
        b.llHistPanel.visibility = if (state.panelOpen && state.tab == ProfileViewModel.TAB_HISTORY) View.VISIBLE else View.GONE
        b.svSettings.visibility = if (state.panelOpen && state.tab == ProfileViewModel.TAB_SETTINGS) View.VISIBLE else View.GONE
        b.svPassword.visibility = if (state.panelOpen && state.tab == ProfileViewModel.TAB_PASSWORD) View.VISIBLE else View.GONE
        b.svSoftware.visibility = if (state.panelOpen && state.tab == ProfileViewModel.TAB_SOFTWARE) View.VISIBLE else View.GONE
        b.svAccount.visibility = if (state.panelOpen && state.tab == ProfileViewModel.TAB_ACCOUNT) View.VISIBLE else View.GONE

        // 快捷入口切 tab 动效（对齐 IT之家「我的」页）：面板 alpha_in_slide（0.6→1，350ms），选中图标回弹
        if (state.panelOpen && lastRenderedTab != state.tab && AppMotion.animationsEnabled(requireContext())) {
            val changed = lastRenderedTab >= 0
            if (changed) {
                val panel = when (state.tab) {
                    ProfileViewModel.TAB_FAVORITES -> b.llFavPanel
                    ProfileViewModel.TAB_HISTORY -> b.llHistPanel
                    ProfileViewModel.TAB_SETTINGS -> b.svSettings
                    ProfileViewModel.TAB_PASSWORD -> b.svPassword
                    ProfileViewModel.TAB_SOFTWARE -> b.svSoftware
                    else -> b.svAccount
                }
                panel.animate().cancel()
                panel.alpha = 0.6f
                panel.animate()
                    .alpha(1f)
                    .setDuration(350L)
                    .setInterpolator(FastOutSlowInInterpolator())
                    .start()
                for (i in quickTabIcons.indices) {
                    val icon = quickTabIcons[i]
                    icon.animate().cancel()
                    if (i == state.tab) {
                        icon.scaleX = 0.86f
                        icon.scaleY = 0.86f
                        icon.animate()
                            .scaleX(1f)
                            .scaleY(1f)
                            .setDuration(300L)
                            .setInterpolator(OvershootInterpolator(2.2f))
                            .start()
                    } else {
                        icon.scaleX = 1f
                        icon.scaleY = 1f
                    }
                }
            }
        }
        lastRenderedTab = if (state.panelOpen) state.tab else -1
    }

    private fun renderFavorites(state: ProfileViewModel.UiState) {
        val b = _binding ?: return
        favAdapter.submit(
            state.favItems,
            state.favSelected,
            state.favRemoving,
            state.favRemoveFailed.keys,
        )

        val ids = state.favItems.map { it.articleId }
        val allSelected = ids.isNotEmpty() && state.favSelected.containsAll(ids)
        b.cbSelectAll.isChecked = allSelected
        val selectable = ids.isNotEmpty() && state.favRemoving.isEmpty() && !state.favStale
        b.cbSelectAll.isEnabled = selectable
        b.cbSelectAll.alpha = if (selectable) 1f else 0.4f

        val selectedCount = state.favSelected.count { it in ids }
        b.cbSelectAll.contentDescription = "全选本页收藏，已选 ${selectedCount} 条，共 ${ids.size} 条"
        val batchEnabled = selectedCount > 0 && !state.favBusy && !state.favStale
        b.tvFavBatch.isEnabled = batchEnabled
        b.tvFavBatch.alpha = if (batchEnabled) 1f else 0.4f
        b.tvFavBatch.text = if (state.favBusy) "处理中…" else "批量取消收藏" + if (selectedCount > 0) "（$selectedCount）" else ""

        // 保留旧列表时明确标「旧页数据」/失败项可重试；加载 pending page 时只提示不改显示页
        val notice = when {
            state.favRemoveFailed.isNotEmpty() -> {
                val n = state.favRemoveFailed.size
                "有 $n 条取消失败，点击重试" + if (state.favStale) "（当前显示旧页数据）" else ""
            }
            state.favRemoveInvalid.isNotEmpty() -> {
                val n = state.favRemoveInvalid.size
                val detail = state.favRemoveInvalid.entries.take(3)
                    .joinToString("；") { "${it.key}：${it.value}" }
                val more = if (n > 3) " 等" else ""
                "有 $n 项无效或未变更（$detail$more）"
            }
            state.favStale -> {
                val err = state.favError?.takeIf { it.isNotBlank() } ?: "更新失败"
                "${UiCopy.staleText(state.favUpdatedAt, "$err，当前显示第 ${state.favPage} 页")}，点击重试"
            }
            state.favLoading && state.favItems.isNotEmpty() -> {
                val target = state.favPendingPage ?: state.favPage
                if (state.favPendingPage != null) "正在加载第 $target 页…" else "正在刷新第 $target 页…"
            }
            else -> ""
        }
        b.tvFavNotice.text = notice
        b.tvFavNotice.visibility = if (notice.isEmpty()) View.GONE else View.VISIBLE
        if (notice.isNotEmpty() && favAnnouncer.shouldAnnounce(notice)) {
            b.tvFavNotice.announceForAccessibility(notice)
        }

        val empty = state.favItems.isEmpty()
        b.llFavState.visibility = if (empty) View.VISIBLE else View.GONE
        b.rvFavorites.visibility = if (empty) View.GONE else View.VISIBLE
        if (empty) {
            val presentation = when {
                state.favLoading -> UiCopy.present(true, false, null)
                state.favError != null -> UiCopy.present(
                    loading = false,
                    hasContent = false,
                    error = null,
                    errorMessage = state.favError,
                    errorPhase = state.favErrorPhase,
                )
                else -> UiCopy.present(
                    loading = false,
                    hasContent = false,
                    error = null,
                    emptyTitle = "还没有收藏任何公告",
                    emptyDescription = "在公告详情页点「收藏」即可加入这里。",
                )
            }
            UiStateBinder.bind(
                b.tvFavStateTitle,
                b.tvFavStateDesc,
                b.btnFavRetry,
                presentation,
                announcer = favStateAnnouncer,
            )
        }

        b.llFavPager.visibility = if (state.favTotal > 0) View.VISIBLE else View.GONE
        if (state.favTotal > 0) {
            val pages = viewModel.pageCountFor(
                state.favTotal, state.favPageSize, state.favTotalScope, state.favHasMore, state.favPage,
            )
            val totalText = viewModel.totalLabelText(state.favTotal, state.favTotalScope)
            val pending = state.favPendingPage != null
            b.tvFavPageInfo.text = if (pending) {
                val target = state.favPendingPage
                val tail = if (state.favLoading) "正在加载第 $target 页" else "第 $target 页未成功，可点击重试"
                "第 ${state.favPage} / $pages 页 · $totalText（$tail）"
            } else {
                "第 ${state.favPage} / $pages 页 · $totalText"
            }
            val canPrev = state.favPage > 1 && !pending && !state.favLoading
            val canNext = state.favPage < pages && !pending && !state.favLoading
            b.btnFavPrev.isEnabled = canPrev
            b.btnFavPrev.alpha = if (canPrev) 1f else 0.4f
            b.btnFavNext.isEnabled = canNext
            b.btnFavNext.alpha = if (canNext) 1f else 0.4f
            renderPageSizeChips(b.flFavPageSize, state.favPendingPageSize ?: state.favPageSize) { size ->
                viewModel.changeFavPageSize(size)
            }
        }
    }

    private fun renderHistory(state: ProfileViewModel.UiState) {
        val b = _binding ?: return
        histAdapter.submit(state.histItems)

        b.tvHistHint.text = viewModel.historyHeaderText(state.histTotal, state.histTotalScope)
        b.tvClearHistory.visibility = if (state.histItems.isNotEmpty()) View.VISIBLE else View.GONE
        b.tvClearHistory.isEnabled = !state.histBusy
        b.tvClearHistory.alpha = if (state.histBusy) 0.5f else 1f
        b.tvClearHistory.text = if (state.histBusy) "清空中…" else "清空历史"

        val empty = state.histItems.isEmpty()
        b.llHistState.visibility = if (empty) View.VISIBLE else View.GONE
        b.rvHistory.visibility = if (empty) View.GONE else View.VISIBLE
        if (empty) {
            val presentation = when {
                state.histLoading -> UiCopy.present(true, false, null)
                state.histError != null -> UiCopy.present(
                    loading = false,
                    hasContent = false,
                    error = null,
                    errorMessage = state.histError,
                    errorPhase = state.histErrorPhase,
                )
                else -> UiCopy.present(
                    loading = false,
                    hasContent = false,
                    error = null,
                    emptyTitle = "还没有浏览记录",
                    emptyDescription = "浏览过的公告会自动记录在这里。",
                )
            }
            UiStateBinder.bind(
                b.tvHistStateTitle,
                b.tvHistStateDesc,
                b.btnHistRetry,
                presentation,
                announcer = histStateAnnouncer,
            )
        }

        b.llHistPager.visibility = if (state.histTotal > 0) View.VISIBLE else View.GONE
        if (state.histTotal > 0) {
            val pages = viewModel.pageCountFor(
                state.histTotal, state.histPageSize, state.histTotalScope, state.histHasMore, state.histPage,
            )
            val totalText = viewModel.totalLabelText(state.histTotal, state.histTotalScope)
            b.tvHistPageInfo.text = "第 ${state.histPage} / $pages 页 · $totalText"
            b.btnHistPrev.isEnabled = state.histPage > 1
            b.btnHistPrev.alpha = if (state.histPage > 1) 1f else 0.4f
            b.btnHistNext.isEnabled = state.histPage < pages
            b.btnHistNext.alpha = if (state.histPage < pages) 1f else 0.4f
            renderPageSizeChips(b.flHistPageSize, state.histPageSize) { size -> viewModel.changeHistPageSize(size) }
        }
    }

    private fun renderPageSizeChips(container: FlexboxLayout, current: Int, onClick: (Int) -> Unit) {
        container.removeAllViews()
        for (size in ProfileViewModel.PAGE_SIZES) {
            val chip = layoutInflater.inflate(R.layout.view_filter_chip, container, false) as TextView
            chip.text = "$size 条"
            chip.isSelected = size == current
            chip.setOnClickListener { onClick(size) }
            container.addView(chip)
        }
    }

    private fun renderSoftware(state: ProfileViewModel.UiState) {
        val b = _binding ?: return
        val u = state.user
        val name = u?.displayName?.takeIf { it.isNotBlank() }
            ?: u?.username?.takeIf { it.isNotBlank() }
            ?: "当前账号"
        val roleKey = u?.role?.takeIf { it.isNotBlank() }
            ?: if (u?.isAdminRole == true) "admin" else "user"
        b.tvSoftwareAccountSummary.text = "$name · ${AdminText.roleLabel(roleKey)}"
        if (isHidden || !state.panelOpen || state.tab != ProfileViewModel.TAB_SOFTWARE) return
        refreshCacheSize()
    }

    private fun renderAccount(state: ProfileViewModel.UiState) {
        val b = _binding ?: return
        val u = state.user
        b.tvAccountUsername.text = u?.username?.takeIf { it.isNotBlank() } ?: "—"
        b.tvAccountName.text = u?.displayName?.takeIf { it.isNotBlank() } ?: "—"
        b.tvAccountDept.text = u?.department?.takeIf { it.isNotBlank() } ?: "未填写"
        val roleKey = u?.role?.takeIf { it.isNotBlank() }
            ?: if (u?.isAdminRole == true) "admin" else "user"
        b.tvAccountRole.text = AdminText.roleLabel(roleKey)
    }

    private fun renderSettings(state: ProfileViewModel.UiState) {
        val b = _binding ?: return
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        suppressSwTheme = true
        if (b.swTheme.isChecked != night) b.swTheme.isChecked = night
        suppressSwTheme = false
        b.tvPrefError.visibility = if (state.prefError != null) View.VISIBLE else View.GONE
        b.tvPrefError.text = state.prefError.orEmpty()
        b.tvPrefLoading.visibility = if (state.prefLoading) View.VISIBLE else View.GONE
        b.llPrefContent.visibility = if (state.prefLoading) View.GONE else View.VISIBLE

        // 关注领域胶囊
        b.flIndustries.removeAllViews()
        for (item in state.industries) {
            val chip = layoutInflater.inflate(R.layout.view_filter_chip, b.flIndustries, false) as TextView
            chip.text = item.name.ifBlank { item.id }
            chip.isSelected = item.id in state.prefFields
            chip.setOnClickListener { viewModel.togglePrefIndustry(item.id) }
            b.flIndustries.addView(chip)
        }
        val hint = when {
            state.industriesError != null -> state.industriesError
            state.industriesLoaded && state.industries.isEmpty() -> "暂无可选行业"
            else -> null
        }
        if (hint != null) {
            b.tvIndustriesHint.visibility = View.VISIBLE
            b.tvIndustriesHint.text = hint
            b.tvIndustriesHint.setTextColor(
                ContextCompat.getColor(
                    requireContext(),
                    if (state.industriesError != null) R.color.error_text else R.color.desc_text,
                ),
            )
        } else {
            b.tvIndustriesHint.visibility = View.GONE
        }

        suppressSwPush = true
        b.swPush.isChecked = state.prefPushEnabled
        suppressSwPush = false
        b.swPush.isEnabled = !state.prefSaving

        b.tvDigestTime.text = state.prefDigestTime.ifBlank { "09:00" }
        b.llDigestRow.isEnabled = !state.prefSaving
        b.llDigestRow.alpha = if (state.prefSaving) 0.5f else 1f

        b.btnSavePref.isEnabled = !state.prefSaving
        b.btnSavePref.alpha = if (state.prefSaving) 0.6f else 1f
        b.btnSavePref.text = if (state.prefSaving) "保存中…" else "保存设置"
    }

    private fun renderPassword(state: ProfileViewModel.UiState) {
        val b = _binding ?: return
        // 改密成功后 VM 清空三个输入：同步清掉输入框（否则圆点还在、再点提交却提示「请输入原密码」）
        syncField(b.etOldPwd, state.oldPwd)
        syncField(b.etNewPwd, state.newPwd)
        syncField(b.etConfirmPwd, state.confirmPwd)
        val rules = PasswordRules.check(state.newPwd)
        val okColor = ContextCompat.getColor(requireContext(), R.color.score_high)
        val dimColor = ContextCompat.getColor(requireContext(), R.color.desc_text)
        for (i in ruleViews.indices) {
            val rule = rules.getOrNull(i) ?: continue
            ruleViews[i].text = (if (rule.ok) "✓ " else "· ") + rule.label
            ruleViews[i].setTextColor(if (rule.ok) okColor else dimColor)
        }
        b.tvPwdError.visibility = if (state.pwdError != null) View.VISIBLE else View.GONE
        b.tvPwdError.text = state.pwdError.orEmpty()
        b.btnSubmitPwd.isEnabled = !state.pwdSubmitting
        b.btnSubmitPwd.alpha = if (state.pwdSubmitting) 0.6f else 1f
        b.btnSubmitPwd.text = if (state.pwdSubmitting) "提交中…" else "提交修改"
    }

    /** 只在输入框内容与 VM 不一致时写入（用户打字时两者一致，不会打断光标）。 */
    private fun syncField(et: EditText, value: String) {
        if (et.text.toString() == value) return
        et.setText(value)
        et.setSelection(value.length)
    }
}
