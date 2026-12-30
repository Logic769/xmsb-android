package com.xmsb.app.ui.main

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.interpolator.view.animation.FastOutSlowInInterpolator
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.data.SessionBus
import com.xmsb.app.databinding.ActivityMainBinding
import com.xmsb.app.ui.article.ArticleActivity
import com.xmsb.app.ui.category.CategoryFragment
import com.xmsb.app.ui.home.HomeFragment
import com.xmsb.app.ui.login.LoginActivity
import com.xmsb.app.ui.notification.NotificationsActivity
import com.xmsb.app.ui.profile.ProfileFragment
import com.xmsb.app.ui.search.SearchFragment
import com.xmsb.app.ui.search.SearchHomeFragment
import com.xmsb.app.ui.todo.TodoFragment
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 主壳（IT之家风格）：
 * - 顶栏（IT之家 9.56 layout_search_home）：18sp 红色品牌字 + 35dp 全圆角搜索胶囊（点击打开搜索页）+ 35dp 铃铛（22dp 图标 / 14dp 9sp 角标 tvBellBadge）；
 *   列表滚离顶部时按 IT之家 appbar_elevation（4dp）动画抬升/落下投影
 * - 内容：4 个 tab fragment（首页/分类/待办/我的，show/hide 保留状态，不做 replace 以免切 tab 丢列表）；
 *   切 tab 时目标页按 IT之家 alpha_in_slide（0.6→1，350ms fast_out_slow_in）淡入，底栏 tab 图标回弹
 * - 搜索两段式（都不是底栏 tab；打开时隐藏主壳顶栏与底栏）：
 *   1) 搜索页 SearchHomeFragment：最近搜索 + 热门搜索，输入框自动聚焦；由顶栏搜索胶囊 / 首页搜索入口打开；
 *      从右滑入 300ms（IT之家 h_fragment_enter 参数）
 *   2) 检索结果页 SearchFragment：搜索页提交关键词后进入（同样从右滑入并覆盖搜索页），保留分类筛选 / 高级搜索 / 翻页；
 *      结果页返回（返回键或左上角返回箭头）结果页向右滑出 250ms 回到搜索页；
 *      搜索页再返回向右滑出 250ms 回到原 tab（底下 tab 以 alpha_in_slide 出现）；
 *      点底栏任一 tab 时直接切回该 tab 并隐藏搜索页
 * - 底栏（IT之家 9.56 实机）：全宽白底平铺 56dp、顶部分隔线，等宽 5 项（首页/分类/检索/待办/我的），选中红色 #D22222；
 *   检索项打开两段式搜索，不占内容 tab 索引
 * - 页面转场：打开详情/消息中心 / 返回 应用 IT之家 in_right/out_left 与 in_left/out_right（500ms）
 * - 全局 401：SessionBus.expired → 清任务栈回 LoginActivity
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private var currentTab: Int = TAB_HOME_INDEX
    /** 是否有搜索相关页面（搜索页或检索结果页）覆盖在 tab 之上 */
    private var searchOpen: Boolean = false
    /** true = 当前显示检索结果页；false = 当前显示搜索页（仅 searchOpen 时有意义） */
    private var searchResults: Boolean = false
    private var pendingCategoryForNewTab: String? = null
    private var leavingToLogin = false
    private var unreadCount: Int = 0
    private var unreadJob: Job? = null
    private val prefs get() = (application as App).container.prefs

    // 动效状态
    private var lastShownTab: Int = -1
    private var contentShownOnce: Boolean = false
    private var sessionValidated: Boolean = false
    private var topBarElevated: Boolean = false
    private var topBarElevationAnim: ValueAnimator? = null

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { /* 授权结果不影响主流程：拒绝则后台轮询不发本地通知 */ }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.llTopBar.elevation = 0f

        binding.llSearchPill.setOnClickListener { openSearchEntry() }
        binding.flBell.setOnClickListener {
            val user = (application as App).container.authRepository.currentUser()
            if (user?.mustChangePassword == true) {
                Toast.makeText(this, "请先修改初始密码", Toast.LENGTH_SHORT).show()
            } else {
                pushActivity(Intent(this, NotificationsActivity::class.java))
            }
        }
        binding.navHome.setOnClickListener { selectTab(TAB_HOME_INDEX) }
        binding.navCategory.setOnClickListener { selectTab(TAB_CATEGORY_INDEX) }
        binding.navSearch.setOnClickListener { openSearchEntry() }
        binding.navTodo.setOnClickListener { selectTab(TAB_TODO_INDEX) }
        binding.navProfile.setOnClickListener { selectTab(TAB_PROFILE_INDEX) }

        val savedTab = savedInstanceState?.getString(KEY_TAB_TAG)?.let { saved ->
            TAGS.indexOf(saved).takeIf { it >= 0 }
        }
        currentTab = savedTab ?: when {
            // 临时密码强制改密：初始化必须落「我的」
            intent.getStringExtra(EXTRA_START_TAB) == TAB_PROFILE -> TAB_PROFILE_INDEX
            // 进程被回收后从启动器重进：Bundle 为空，回退上次主 Tab（登出/401 已在 clearSession 清除）
            else -> prefs.mainTab.coerceIn(0, TAGS.size - 1)
        }
        val savedSearch = savedInstanceState?.getBoolean(KEY_SEARCH_OPEN, false) == true
        val savedResults = savedInstanceState?.getBoolean(KEY_SEARCH_RESULTS, false) == true
        val restoredSearchPage = if (savedSearch) {
            supportFragmentManager.findFragmentByTag(if (savedResults) TAG_SEARCH else TAG_SEARCH_ENTRY)
        } else {
            null
        }
        if (savedSearch && restoredSearchPage != null) {
            // 恢复现场：FragmentManager 已按保存的显隐状态还原（搜索页在前、原 tab 隐藏），
            // 这里只还原标志位、顶栏与底栏选中态，不再提交新的显隐事务（避免事务尚未执行时读到旧的 isHidden）
            searchOpen = true
            searchResults = savedResults
            binding.llTopBar.visibility = View.GONE
            binding.bottomBarWrap.visibility = View.GONE
            bindTabSelection(-1)
            tabViews().forEach { view -> resetTabScale(view) }
        } else {
            showTab(currentTab)
        }

        // 用 OnBackPressedDispatcher 而不是重写 onBackPressed：targetSdk 35 的预测性返回
        // 会绕过 Activity.onBackPressed 直接派发给 dispatcher
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (searchOpen) {
                    // 结果页 → 搜索页 → 原 tab
                    onSearchBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SessionBus.expired.collect { navigateToLogin() }
            }
        }
        // 缓存用户可立即进主壳；在 STARTED 生命周期后台复核 /v1/auth/me，
        // 瞬时失败留待下次回到前台重试，避免状态保存后 commit 崩溃与永不重试。
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                if (!sessionValidated) {
                    val auth = (application as App).container.authRepository
                    auth.resumeSession().onSuccess { user ->
                        sessionValidated = true
                        val current = auth.currentUser() ?: user
                        if (current.mustChangePassword && currentTab != TAB_PROFILE_INDEX) {
                            selectTab(TAB_PROFILE_INDEX, remember = false)
                        }
                    }
                }
            }
        }
        // 顶栏铃铛未读角标：前台每 60 秒轮询一次（页面回到前台立即刷新；离开前台自动停）
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    refreshUnread()
                    delay(UNREAD_POLL_INTERVAL_MS)
                }
            }
        }
        requestNotificationPermissionIfNeeded()
    }

    private fun bounceTab(view: View) {
        view.animate().cancel()
        view.scaleX = 0.88f
        view.scaleY = 0.88f
        view.animate()
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(340L)
            .setInterpolator(OvershootInterpolator(2.2f))
            .start()
    }

    private fun resetTabScale(view: View) {
        view.animate().cancel()
        view.scaleX = 1f
        view.scaleY = 1f
    }

    /** 列表滚动联动顶栏投影：按 IT之家 appbar_elevation 4dp，180ms fast_out_slow_in 过渡。 */
    fun setTopBarElevated(elevated: Boolean) {
        if (topBarElevated == elevated) return
        topBarElevated = elevated
        val target = if (elevated) TOP_BAR_ELEVATION_DP * resources.displayMetrics.density else 0f
        topBarElevationAnim?.cancel()
        val start = binding.llTopBar.elevation
        if (abs(target - start) < 0.01f) {
            binding.llTopBar.elevation = target
            topBarElevationAnim = null
            return
        }
        val anim = ValueAnimator.ofFloat(start, target).apply {
            duration = 180L
            interpolator = FastOutSlowInInterpolator()
            addUpdateListener { binding.llTopBar.elevation = it.animatedValue as Float }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (topBarElevationAnim === animation) topBarElevationAnim = null
                }
            })
        }
        topBarElevationAnim = anim
        anim.start()
    }

    private fun refreshUnread() {
        if (leavingToLogin) return
        val app = application as App
        val auth = app.container.authRepository
        if (!auth.isLoggedIn) return
        // 临时密码未改：后端只放行改密接口，不轮询通知（否则 403）
        if (auth.currentUser()?.mustChangePassword == true) {
            if (unreadCount != 0) {
                unreadCount = 0
                renderBellBadge()
            }
            return
        }
        // 解锁后补一次通知权限询问（Android 13+，只在首次进入时问过一次）
        requestNotificationPermissionIfNeeded()
        if (unreadJob?.isActive == true) return
        unreadJob = lifecycleScope.launch {
            val page = app.container.meRepository.notifications(limit = 1, unreadOnly = false).getOrNull()
                ?: return@launch
            unreadCount = page.unread
            // 前台已知最新未读数与最新通知 id：同步后台轮询基线，避免对已看到的通知重复弹本地通知
            app.container.prefs.notifyLastUnread = page.unread
            val newestId = page.items.maxOfOrNull { it.id } ?: 0L
            if (newestId > 0L && newestId > app.container.prefs.notifyLastId) {
                app.container.prefs.notifyLastId = newestId
            } else if (newestId == 0L && app.container.prefs.notifyLastId == 0L) {
                app.container.prefs.notifyLastId = -1L
            }
            renderBellBadge()
        }
    }

    private fun renderBellBadge() {
        val badge = binding.tvBellBadge
        if (unreadCount > 0) {
            badge.visibility = View.VISIBLE
            badge.text = if (unreadCount > 99) "99+" else unreadCount.toString()
        } else {
            badge.visibility = View.GONE
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val app = application as App
        if (app.container.authRepository.currentUser()?.mustChangePassword == true) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (granted) return
        val prefs = (application as App).container.prefs
        if (prefs.notifyPermissionAsked) return
        prefs.notifyPermissionAsked = true
        runCatching { notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_TAB_TAG, TAGS.getOrElse(currentTab) { TAB_HOME })
        outState.putBoolean(KEY_SEARCH_OPEN, searchOpen)
        outState.putBoolean(KEY_SEARCH_RESULTS, searchResults)
    }

    override fun onStart() {
        super.onStart()
        // 补漏：Activity 处于 STOPPED 时 SessionBus.expired 的 SharedFlow 可能丢掉事件；
        // 每次回到前台校验一次本地会话，已清空则回登录页。
        val auth = (application as App).container.authRepository
        if (!auth.isLoggedIn) {
            navigateToLogin()
            return
        }
    }

    override fun onResume() {
        super.onResume()
        // 401 事件在 STOPPED/无订阅者时可能丢失：回前台再以本地会话兜底一次
        if (!(application as App).container.authRepository.isLoggedIn) navigateToLogin()
    }

    override fun onDestroy() {
        topBarElevationAnim?.cancel()
        topBarElevationAnim = null
        super.onDestroy()
    }

    /** 临时密码未改：后端除 auth/me|password|logout 外全部 403，前端按网页路由守卫锁在主壳「我的」改密页。 */
    private fun passwordLocked(): Boolean =
        (application as App).container.authRepository.currentUser()?.mustChangePassword == true

    private fun showPasswordLockedToast() {
        Toast.makeText(this, "请先修改初始密码", Toast.LENGTH_SHORT).show()
    }

    private fun selectTab(index: Int, remember: Boolean = true) {
        if (passwordLocked() && index != TAB_PROFILE_INDEX) {
            showPasswordLockedToast()
            if (currentTab != TAB_PROFILE_INDEX || searchOpen) selectTab(TAB_PROFILE_INDEX, remember = false)
            return
        }
        if (index == currentTab && !searchOpen) return
        currentTab = index
        if (remember) prefs.mainTab = index
        showTab(index)
    }

    private fun tabViews(): List<View> = listOf(
        binding.navHome,
        binding.navCategory,
        binding.navTodo,
        binding.navProfile,
    )

    /** 底栏选中态：仅 4 个内容 tab 参与索引；搜索打开时 index=-1 且检索项也不选中。 */
    private fun bindTabSelection(index: Int) {
        tabViews().forEachIndexed { i, view -> view.isSelected = i == index }
        binding.navSearch.isSelected = false
    }

    /**
     * 切到某个底栏 tab：同时关闭搜索页/结果页（若打开）、恢复主壳顶栏并把底栏选中态还原到该 tab。
     * @param leaveVisible 搜索页正在做滑出动画时传入其根 view：本次事务先不隐藏它，动画结束后再隐藏。
     */
    private fun showTab(index: Int, leaveVisible: View? = null, revealBottomBar: Boolean = true) {
        hideIme()
        val wasSearchOpen = searchOpen
        searchOpen = false
        searchResults = false
        binding.llTopBar.visibility = if (index == TAB_PROFILE_INDEX) View.GONE else View.VISIBLE
        binding.bottomBarWrap.visibility = if (revealBottomBar) View.VISIBLE else View.GONE
        setTopBarElevated(false)
        bindTabSelection(index)
        // 取消搜索页遗留动画（滑入/滑出），避免旧 endAction 在之后把刚显示的搜索页隐藏；滑出中的 leaveVisible 除外
        val fm = supportFragmentManager
        for (searchTag in SEARCH_TAGS) {
            val v = fm.findFragmentByTag(searchTag)?.view
            if (v != null && v !== leaveVisible) {
                v.animate().cancel()
                v.translationX = 0f
                v.alpha = 1f
            }
        }
        val tx = fm.beginTransaction()
        val tag = TAGS[index]
        // 事务异步执行：隐藏/显示都无条件提交（对已隐藏/已显示 fragment 是幂等空操作），
        // 避免同一帧多次操作时读到旧的 isHidden 导致漏 hide/show、双页叠显或残留可见
        for (t in TAGS) {
            if (t == tag) continue
            val f = fm.findFragmentByTag(t)
            if (f != null && f.isAdded) tx.hide(f)
        }
        for (searchTag in SEARCH_TAGS) {
            val f = fm.findFragmentByTag(searchTag)
            if (f != null && f.isAdded) {
                if (leaveVisible != null && f.view === leaveVisible) continue
                tx.hide(f)
            }
        }
        val target = fm.findFragmentByTag(tag)
        if (target == null) {
            tx.add(R.id.fragmentContainer, createFragment(index), tag)
        } else {
            tx.show(target)
        }
        tx.commit()

        val prevTab = lastShownTab
        // tab 图标回弹：从搜索页返回同一 tab 也算一次切换
        val shouldBounce = contentShownOnce && (prevTab != index || wasSearchOpen)
        tabViews().forEachIndexed { i, view ->
            if (i == index) {
                if (shouldBounce) bounceTab(view) else resetTabScale(view)
            } else {
                resetTabScale(view)
            }
        }
        lastShownTab = index

        // 内容页 alpha_in_slide（0.6 → 1，350ms fast_out_slow_in）
        if (contentShownOnce) {
            binding.fragmentContainer.post {
                val fv = supportFragmentManager.findFragmentByTag(tag)?.view ?: return@post
                fv.animate().cancel()
                fv.alpha = 0.6f
                fv.animate()
                    .alpha(1f)
                    .setDuration(350L)
                    .setInterpolator(FastOutSlowInInterpolator())
                    .start()
            }
        }
        contentShownOnce = true
    }

    private fun screenWidthPx(): Float = resources.displayMetrics.widthPixels.toFloat()

    /** 从右滑入：IT之家 h_fragment_enter 参数（100%p → 0，300ms fast_out_slow_in）。 */
    private fun slideInFromRight(view: View, fromX: Float, duration: Long = 300L, onEnd: (() -> Unit)? = null) {
        view.animate().cancel()
        view.translationX = fromX
        view.alpha = 1f
        view.animate()
            .translationX(0f)
            .setDuration(duration)
            .setInterpolator(FastOutSlowInInterpolator())
            .withEndAction {
                view.translationX = 0f
                onEnd?.invoke()
            }
            .start()
    }

    /** 向右滑出（IT之家 close_exit 250ms），结束后执行 onEnd。 */
    private fun slideOutToRight(view: View, duration: Long = 250L, onEnd: (() -> Unit)? = null) {
        val widthPx = if (view.width > 0) view.width.toFloat() else screenWidthPx()
        view.animate().cancel()
        view.animate()
            .translationX(widthPx)
            .setDuration(duration)
            .setInterpolator(FastOutSlowInInterpolator())
            .withEndAction {
                // 不复位 translationX：隐藏事务异步执行，提前复位会导致滑出的页面在旧位置闪一帧；
                // 下次显示前各入口都会先 cancelFragmentAnim()/重设起始位移
                onEnd?.invoke()
            }
            .start()
    }

    private fun cancelFragmentAnim(tag: String) {
        val v = supportFragmentManager.findFragmentByTag(tag)?.view ?: return
        v.animate().cancel()
        v.translationX = 0f
        v.alpha = 1f
    }

    private fun hideFragmentQuietly(tag: String) {
        // 动画结束回调可能已过期：若该搜索页当前正处于活动态，跳过隐藏，避免把刚重新打开的页隐藏掉
        if (tag == TAG_SEARCH_ENTRY && searchOpen && !searchResults) return
        if (tag == TAG_SEARCH && searchOpen && searchResults) return
        val fm = supportFragmentManager
        val f = fm.findFragmentByTag(tag) ?: return
        if (f.isAdded && !f.isHidden) {
            fm.beginTransaction().hide(f).commitAllowingStateLoss()
        }
    }

    /**
     * 打开 IT之家风格搜索页（最近搜索 + 热门搜索；隐藏主壳顶栏，底栏不选中，从右滑入 300ms）。
     * 已在搜索页时无操作；在结果页时回到搜索页（结果页右滑退出）。
     */
    private fun openSearchEntry() {
        if (passwordLocked()) {
            showPasswordLockedToast()
            return
        }
        if (searchOpen && !searchResults) return
        if (searchOpen && searchResults) {
            returnToSearchEntry()
            return
        }
        searchOpen = true
        searchResults = false
        binding.llTopBar.visibility = View.GONE
        binding.bottomBarWrap.visibility = View.GONE
        bindTabSelection(-1)
        // 取消两段搜索页可能残留的滑入/滑出动画，避免旧 endAction 干扰本次打开
        cancelFragmentAnim(TAG_SEARCH_ENTRY)
        cancelFragmentAnim(TAG_SEARCH)
        val fm = supportFragmentManager
        val tx = fm.beginTransaction()
        for (t in TAGS) {
            val f = fm.findFragmentByTag(t)
            if (f != null && f.isAdded) tx.hide(f)
        }
        val results = fm.findFragmentByTag(TAG_SEARCH)
        if (results != null && results.isAdded) tx.hide(results)
        val entry = fm.findFragmentByTag(TAG_SEARCH_ENTRY)
        val widthPx = screenWidthPx()
        if (entry == null) {
            tx.add(R.id.fragmentContainer, SearchHomeFragment(), TAG_SEARCH_ENTRY)
            tx.commit()
            binding.fragmentContainer.post {
                val f = supportFragmentManager.findFragmentByTag(TAG_SEARCH_ENTRY) ?: return@post
                if (!f.isAdded || f.isHidden) return@post
                val view = f.view ?: return@post
                slideInFromRight(view, widthPx, 300L)
            }
        } else {
            tx.show(entry)
            tx.commit()
            entry.view?.let { view ->
                view.animate().cancel()
                view.translationX = widthPx
                binding.fragmentContainer.post {
                    val f = supportFragmentManager.findFragmentByTag(TAG_SEARCH_ENTRY) ?: return@post
                    if (!f.isAdded || f.isHidden) return@post
                    val v = f.view ?: return@post
                    slideInFromRight(v, if (v.width > 0) v.width.toFloat() else widthPx, 300L)
                }
            }
        }
    }

    /** 搜索页提交关键词：切到检索结果页（首次新建后立即提交该关键词，已有实例直接提交并刷新）。 */
    fun showSearchResults(keyword: String) {
        if (passwordLocked()) return
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        hideIme()
        searchOpen = true
        searchResults = true
        binding.llTopBar.visibility = View.GONE
        binding.bottomBarWrap.visibility = View.GONE
        bindTabSelection(-1)
        // 取消两段搜索页遗留动画（如搜索页滑入、结果页滑出），避免旧 endAction 误隐藏
        cancelFragmentAnim(TAG_SEARCH_ENTRY)
        cancelFragmentAnim(TAG_SEARCH)
        val fm = supportFragmentManager
        val existing = fm.findFragmentByTag(TAG_SEARCH) as? SearchFragment
        val entry = fm.findFragmentByTag(TAG_SEARCH_ENTRY)
        if (entry != null && entry.isAdded && !entry.isHidden) {
            // 搜索页输入框还持有焦点：失焦，避免结果页输入框抢焦点把键盘又弹出来
            (entry.view as? ViewGroup)?.let { root ->
                root.findFocus()?.clearFocus()
            }
        }
        val widthPx = screenWidthPx()
        if (existing == null) {
            val created = SearchFragment()
            val tx = fm.beginTransaction()
            // 不先隐藏搜索页：等结果页从右侧滑入覆盖后再隐藏搜索页，避免滑入途中露出空白
            tx.add(R.id.fragmentContainer, created, TAG_SEARCH)
            // commitNow：立刻创建视图，紧接着提交关键词；也避免快速连点重复 add 同一 tag
            tx.commitNow()
            created.submitKeywordFromEntry(kw)
            val rv = created.view
            rv?.translationX = widthPx
            binding.fragmentContainer.post {
                val view = created.view ?: return@post
                if (!created.isAdded || created.isHidden) return@post
                slideInFromRight(view, if (view.width > 0) view.width.toFloat() else widthPx, 300L) {
                    hideFragmentQuietly(TAG_SEARCH_ENTRY)
                }
            }
        } else {
            val tx = fm.beginTransaction()
            tx.show(existing)
            tx.commit()
            existing.submitKeywordFromEntry(kw)
            val rv = existing.view
            rv?.animate()?.cancel()
            rv?.translationX = widthPx
            binding.fragmentContainer.post {
                val view = existing.view ?: return@post
                if (!existing.isAdded || existing.isHidden) return@post
                slideInFromRight(view, if (view.width > 0) view.width.toFloat() else widthPx, 250L) {
                    hideFragmentQuietly(TAG_SEARCH_ENTRY)
                }
            }
        }
    }

    /** 结果页 → 搜索页：露出搜索页，结果页向右滑出 250ms 后隐藏。 */
    private fun returnToSearchEntry() {
        searchOpen = true
        searchResults = false
        binding.llTopBar.visibility = View.GONE
        binding.bottomBarWrap.visibility = View.GONE
        bindTabSelection(-1)
        cancelFragmentAnim(TAG_SEARCH)
        cancelFragmentAnim(TAG_SEARCH_ENTRY)
        val fm = supportFragmentManager
        val entry = fm.findFragmentByTag(TAG_SEARCH_ENTRY)
        if (entry != null && entry.isAdded) {
            // 立即显示搜索页（垫在结果页下方）：避免 commit 尚未执行时紧接的返回读到旧的 isHidden
            if (fm.isStateSaved) {
                fm.beginTransaction().show(entry).commitAllowingStateLoss()
            } else {
                fm.beginTransaction().show(entry).commitNow()
            }
        }
        val results = fm.findFragmentByTag(TAG_SEARCH)
        val resultsView = results?.view
        if (results != null && results.isAdded && !results.isHidden && resultsView != null) {
            slideOutToRight(resultsView, 250L) {
                hideFragmentQuietly(TAG_SEARCH)
            }
        }
    }

    /** 搜索页 → 原 tab：底下的 tab 立即显示，搜索页向右滑出 250ms 后隐藏。 */
    private fun backToTabAnimated() {
        val fm = supportFragmentManager
        val entry = fm.findFragmentByTag(TAG_SEARCH_ENTRY)
        val entryView = entry?.view
        if (entry == null || !entry.isAdded || entryView == null) {
            showTab(currentTab)
            return
        }
        // 事务里先不隐藏搜索页（leaveVisible）；搜索页滑出时露出底下已完成切 tab 的内容
        showTab(currentTab, leaveVisible = entryView, revealBottomBar = false)
        slideOutToRight(entryView, 250L) {
            hideFragmentQuietly(TAG_SEARCH_ENTRY)
            hideFragmentQuietly(TAG_SEARCH)
            val profile = supportFragmentManager.findFragmentByTag("profile") as? ProfileFragment
            val hideForPanel = currentTab == TAB_PROFILE_INDEX && profile?.isPanelOpen == true
            binding.bottomBarWrap.visibility = if (hideForPanel) View.GONE else View.VISIBLE
        }
    }

    /** 搜索相关页面的返回：结果页 → 搜索页；搜索页 → 回到原 tab。 */
    fun onSearchBack() {
        if (!searchOpen) return
        if (searchResults) {
            returnToSearchEntry()
        } else {
            backToTabAnimated()
        }
    }

    private fun hideIme() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager ?: return
        imm.hideSoftInputFromWindow(binding.root.windowToken, 0)
    }

    private fun createFragment(index: Int): Fragment = when (index) {
        TAB_HOME_INDEX -> HomeFragment()
        TAB_CATEGORY_INDEX -> {
            // 首次创建时若由首页/统计卡指定了目标大类，直接随参数带入，
            // 避免先按“全部”请求一次再重置（网页端即直接打开 /category?cat=X）
            val initial = pendingCategoryForNewTab
            pendingCategoryForNewTab = null
            CategoryFragment.newInstance(initial)
        }
        TAB_TODO_INDEX -> TodoFragment()
        else -> ProfileFragment()
    }

    /** 首页/分类分布跳转：切到「分类」tab 并指定大类（null = 全部），重置该页其它筛选并刷新。 */
    fun openCategory(category: String?) {
        if (passwordLocked()) {
            showPasswordLockedToast()
            return
        }
        val target = category ?: ""
        val fm = supportFragmentManager
        if (currentTab != TAB_CATEGORY_INDEX) {
            val existing = fm.findFragmentByTag(TAG_CATEGORY) as? CategoryFragment
            if (existing == null) {
                // 首次创建：目标大类随 arguments 直接交给新 Fragment，只发一次请求
                pendingCategoryForNewTab = target
                currentTab = TAB_CATEGORY_INDEX
                prefs.mainTab = TAB_CATEGORY_INDEX
                showTab(currentTab)
                fm.executePendingTransactions()
                if (pendingCategoryForNewTab != null) {
                    // 未消费（Fragment 因状态保存等原因未创建）：清掉标记并退化为普通应用
                    pendingCategoryForNewTab = null
                    (fm.findFragmentByTag(TAG_CATEGORY) as? CategoryFragment)?.applyCategory(target)
                }
                return
            }
            // 已有旧实例：切过去后走 applyCategory 重置筛选并刷新
            currentTab = TAB_CATEGORY_INDEX
            prefs.mainTab = TAB_CATEGORY_INDEX
            showTab(currentTab)
        }
        fm.executePendingTransactions()
        (fm.findFragmentByTag(TAG_CATEGORY) as? CategoryFragment)?.applyCategory(target)
    }

    fun openSearch() {
        openSearchEntry()
    }

    fun openProfile() {
        selectTab(TAB_PROFILE_INDEX)
    }

    fun openTodo() {
        selectTab(TAB_TODO_INDEX)
    }

    /** 我的页打开子面板时隐藏底栏；搜索打开期间保持隐藏，避免错误恢复。 */
    fun setBottomBarVisible(visible: Boolean) {
        if (searchOpen) {
            binding.bottomBarWrap.visibility = View.GONE
            return
        }
        binding.bottomBarWrap.visibility = if (visible) View.VISIBLE else View.GONE
    }

    /** 打开公告详情（整页 WebView 模板，M4；IT之家 in_right/out_left 推入转场）。 */
    fun openArticle(articleId: String, title: String) {
        if (articleId.isBlank()) return
        if (passwordLocked()) {
            showPasswordLockedToast()
            return
        }
        pushActivity(ArticleActivity.intent(this, articleId))
    }

    @Suppress("DEPRECATION")
    private fun pushActivity(intent: Intent) {
        startActivity(intent)
        overridePendingTransition(R.anim.in_right, R.anim.out_left)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // 被锁定时详情页等入口会 CLEAR_TOP 回主壳并带「我的」标志：确保停在个人中心
        if (intent.getStringExtra(EXTRA_START_TAB) == TAB_PROFILE) {
            // 该 extra 仅由锁定 CLEAR_TOP / 强制改密传入，不覆盖用户原 main.tab
            selectTab(TAB_PROFILE_INDEX, remember = false)
        }
    }

    @Suppress("DEPRECATION")
    private fun navigateToLogin() {
        if (leavingToLogin) return
        leavingToLogin = true
        startActivity(
            Intent(this, LoginActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )
        finish()
        overridePendingTransition(R.anim.in_right, R.anim.out_left)
    }

    companion object {
        const val EXTRA_START_TAB = "start_tab"
        const val TAB_HOME = "home"
        const val TAB_PROFILE = "profile"

        private const val KEY_TAB_TAG = "selected_tab_tag"
        private const val KEY_SEARCH_OPEN = "search_open"
        private const val KEY_SEARCH_RESULTS = "search_results"
        private const val TAB_HOME_INDEX = 0
        private const val TAB_CATEGORY_INDEX = 1
        private const val TAB_TODO_INDEX = 2
        private const val TAB_PROFILE_INDEX = 3
        private const val TOP_BAR_ELEVATION_DP = 4f
        private const val TAG_CATEGORY = "category"
        private const val TAG_TODO = "todo"
        private const val TAG_SEARCH = "search"
        private const val TAG_SEARCH_ENTRY = "search_entry"
        private val TAGS = arrayOf(TAB_HOME, TAG_CATEGORY, TAG_TODO, "profile")
        private val SEARCH_TAGS = arrayOf(TAG_SEARCH_ENTRY, TAG_SEARCH)
        private const val UNREAD_POLL_INTERVAL_MS = 60_000L
    }
}
