package com.xmsb.app.ui.admin

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.data.SessionBus
import com.xmsb.app.databinding.ActivityAdminBinding
import com.xmsb.app.ui.login.LoginActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 管理控制台（M6 第一批只读闭环）：
 * - 仅 admin 且无需强制改密可进；先检查本地快照，再以 /v1/auth/me 复核；
 * - 4 个等宽 Tab：统计看板 / 站点管理 / 账号管理 / 操作日志；FragmentManager 懒加载 + show/hide，切 Tab 刷新一次；
 * - currentTab 用字符串 tag 在 onSaveInstanceState 保存并恢复；
 * - 401 回登录页（不重复触发）；403 统一提示无权限并 finish（不登出）；网络/5xx 留在可重试门禁页。
 */
class AdminActivity : AppCompatActivity() {

    private lateinit var binding: ActivityAdminBinding
    private val container get() = (application as App).container

    private var currentTab: String = TAG_STATS
    private var leavingToLogin = false
    private var forbiddenHandled = false
    private var pendingSessionExpired = false
    private var verifying = false
    private var verified = false
    private var verifySeq = 0
    private var verifyJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityAdminBinding.inflate(layoutInflater)
        setContentView(binding.root)
        currentTab = savedInstanceState?.getString(KEY_CURRENT_TAB)
            ?.takeIf { it in TAB_TAGS } ?: TAG_STATS
        setupClicks()

        // 1) 本地快照先做第一道门槛：非管理员或仍需改密时直接提示并关闭。
        val localUser = container.authRepository.currentUser()
        if (localUser == null || !localUser.isAdminRole) {
            denyAndFinish("无权限访问管理控制台")
            return
        }
        if (localUser.mustChangePassword) {
            denyAndFinish("请先修改初始密码")
            return
        }

        // 2) 先建立会话失效 / 权限拒绝监听（leavingToLogin 防重），再发起复核请求。
        lifecycleScope.launch {
            SessionBus.expired.collect {
                if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                    navigateToLogin()
                } else {
                    // 启动瞬间/后台收到的失效事件先挂起，onStart 统一兜底跳转
                    pendingSessionExpired = true
                }
            }
        }
        lifecycleScope.launch {
            AdminUiBus.forbidden.collect { onForbidden() }
        }

        // 3) 调 /v1/auth/me 复核；成功且仍是管理员、无需改密，才显示 Tab 并创建 Fragment 发请求。
        startVerify()
    }

    private fun setupClicks() {
        binding.ivBack.setOnClickListener { finish() }
        binding.btnAuthRetry.setOnClickListener { startVerify() }
        binding.tabStats.setOnClickListener { onTabClicked(TAG_STATS) }
        binding.tabSites.setOnClickListener { onTabClicked(TAG_SITES) }
        binding.tabUsers.setOnClickListener { onTabClicked(TAG_USERS) }
        binding.tabLogs.setOnClickListener { onTabClicked(TAG_LOGS) }
    }

    private fun startVerify() {
        if (verified || verifying || leavingToLogin || isFinishing || isDestroyed) return
        verifying = true
        val seq = ++verifySeq
        verifyJob?.cancel()
        showGateLoading()
        verifyJob = lifecycleScope.launch {
            val result = container.authRepository.resumeSession()
            if (seq != verifySeq) return@launch
            verifying = false
            if (leavingToLogin || isFinishing || isDestroyed) return@launch
            result.fold(
                onSuccess = { user ->
                    when {
                        user.mustChangePassword -> denyAndFinish("请先修改初始密码")
                        !user.isAdminRole -> denyAndFinish("无权限访问管理控制台")
                        else -> enterAdmin()
                    }
                },
                onFailure = { e ->
                    when {
                        e.isAdminUnauthorized() -> navigateToLogin()
                        e.isAdminForbidden() -> onForbidden()
                        else -> showGateError(
                            e.message?.takeIf { it.isNotBlank() } ?: "身份验证失败，请稍后重试",
                        )
                    }
                },
            )
        }
    }

    private fun enterAdmin() {
        if (verified || leavingToLogin || isFinishing || isDestroyed) return
        verified = true
        verifying = false
        binding.llAuthGate.visibility = View.GONE
        binding.adminContent.visibility = View.VISIBLE
        // 只有复核通过才初次创建所选 Tab 的 Fragment 并触发一次加载
        selectTab(currentTab, refresh = true)
    }

    private fun onTabClicked(tag: String) {
        if (tag == currentTab) return
        selectTab(tag, refresh = true)
    }

    /** 懒加载：只创建当前 Tab 的 Fragment；已创建的用 show/hide 保留状态；切换后刷新一次。 */
    private fun selectTab(tag: String, refresh: Boolean) {
        if (tag !in TAB_TAGS) return
        currentTab = tag
        renderTabs()
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()
        for (t in TAB_TAGS) {
            if (t == tag) continue
            val f = fm.findFragmentByTag(fragmentTag(t)) ?: continue
            if (!f.isHidden) tx.hide(f)
        }
        val ftag = fragmentTag(tag)
        var selected = fm.findFragmentByTag(ftag)
        if (selected == null) {
            val created = createFragment(tag)
            selected = created
            tx.add(R.id.fragmentContainer, created, ftag)
        } else if (selected.isHidden) {
            tx.show(selected)
        }
        tx.commitNowAllowingStateLoss()
        if (refresh) {
            val shown = fm.findFragmentByTag(ftag)
            (shown as? AdminRefreshable)?.refresh()
        }
    }

    private fun createFragment(tag: String): Fragment = when (tag) {
        TAG_SITES -> AdminSitesFragment()
        TAG_USERS -> AdminUsersFragment()
        TAG_LOGS -> AdminLogsFragment()
        else -> AdminStatsFragment()
    }

    private fun fragmentTag(tag: String): String = "admin_fragment_$tag"

    private fun renderTabs() {
        val red = ContextCompat.getColor(this, R.color.ithome_red)
        val normal = ContextCompat.getColor(this, R.color.core_text)
        val tabs = listOf(
            Triple(TAG_STATS, binding.tabStats, binding.tvTabStats) to binding.viewTabStats,
            Triple(TAG_SITES, binding.tabSites, binding.tvTabSites) to binding.viewTabSites,
            Triple(TAG_USERS, binding.tabUsers, binding.tvTabUsers) to binding.viewTabUsers,
            Triple(TAG_LOGS, binding.tabLogs, binding.tvTabLogs) to binding.viewTabLogs,
        )
        for ((triple, underline) in tabs) {
            val (tag, tab, label) = triple
            val selected = tag == currentTab
            tab.isSelected = selected
            label.setTextColor(if (selected) red else normal)
            label.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
            underline.visibility = if (selected) View.VISIBLE else View.INVISIBLE
        }
    }

    private fun showGateLoading() {
        binding.adminContent.visibility = View.GONE
        binding.llAuthGate.visibility = View.VISIBLE
        binding.pbAuthGate.visibility = View.VISIBLE
        binding.tvAuthGateTitle.text = "正在验证管理员权限…"
        binding.tvAuthGateDesc.text = ""
        binding.tvAuthGateDesc.visibility = View.GONE
        binding.btnAuthRetry.visibility = View.GONE
    }

    private fun showGateError(message: String) {
        binding.adminContent.visibility = View.GONE
        binding.llAuthGate.visibility = View.VISIBLE
        binding.pbAuthGate.visibility = View.GONE
        binding.tvAuthGateTitle.text = "无法验证管理员身份"
        binding.tvAuthGateDesc.text = message
        binding.tvAuthGateDesc.visibility = View.VISIBLE
        binding.btnAuthRetry.visibility = View.VISIBLE
    }

    private fun denyAndFinish(message: String) {
        if (isFinishing || isDestroyed) return
        Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()
        finish()
    }

    /** 403 统一处理：提示无权限并 finish，不登出、不清会话。 */
    private fun onForbidden() {
        if (forbiddenHandled || leavingToLogin || isFinishing || isDestroyed) return
        forbiddenHandled = true
        Toast.makeText(applicationContext, "无权限访问管理控制台", Toast.LENGTH_SHORT).show()
        finish()
    }

    @Suppress("DEPRECATION")
    private fun navigateToLogin() {
        if (leavingToLogin || isFinishing || isDestroyed) return
        leavingToLogin = true
        startActivity(
            Intent(this, LoginActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )
        finish()
        overridePendingTransition(R.anim.in_right, R.anim.out_left)
    }

    override fun onStart() {
        super.onStart()
        // 兜底：会话在启动/后台期间失效时，即便事件未送达也回登录页
        if (pendingSessionExpired || !container.authRepository.isLoggedIn) {
            pendingSessionExpired = false
            navigateToLogin()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(KEY_CURRENT_TAB, currentTab)
        super.onSaveInstanceState(outState)
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (!leavingToLogin) {
            overridePendingTransition(R.anim.in_left, R.anim.out_right)
        }
    }

    override fun onDestroy() {
        verifySeq++
        verifyJob?.cancel()
        verifyJob = null
        super.onDestroy()
    }

    companion object {
        private const val KEY_CURRENT_TAB = "admin_current_tab"
        private const val TAG_STATS = "stats"
        private const val TAG_SITES = "sites"
        private const val TAG_USERS = "users"
        private const val TAG_LOGS = "logs"
        private val TAB_TAGS = listOf(TAG_STATS, TAG_SITES, TAG_USERS, TAG_LOGS)
    }
}
