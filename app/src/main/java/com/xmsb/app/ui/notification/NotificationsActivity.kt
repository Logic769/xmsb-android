package com.xmsb.app.ui.notification

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.recyclerview.widget.LinearLayoutManager
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.data.SessionBus
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.databinding.ActivityNotificationsBinding
import com.xmsb.app.ui.article.ArticleActivity
import com.xmsb.app.ui.common.UiAnnouncer
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.UiStateBinder
import com.xmsb.app.ui.login.LoginActivity
import com.xmsb.app.util.NetworkWatcher
import kotlinx.coroutines.launch

/**
 * 列表滚动位置恢复门闩：只有适配器确认非空列表已应用后才消费一次恢复机会。
 * 进程重建后先提交空列表、再提交网络列表时，空列表的提交不会提前清掉待恢复状态。
 */
internal class NotificationScrollRestore {
    private var restored = false
    val isRestored: Boolean get() = restored

    fun onListCommitted(appliedCount: Int, scrollPosition: Int, scrollTo: (Int) -> Unit) {
        if (restored || appliedCount <= 0) return
        restored = true
        if (scrollPosition > 0) scrollTo(scrollPosition)
    }
}

/**
 * 消息中心（M5，顶栏铃铛进入）：
 * - 原生顶栏：返回 / 消息通知 / 全部已读
 * - 下拉刷新 + 进入/回到前台刷新；未读红点 + 加粗标题；点一条 → 乐观已读并打开公告详情
 * - 空态 / 错误重试 / loading；401 自动退出回登录由 MainActivity 接管
 */
class NotificationsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityNotificationsBinding
    private val container get() = (application as App).container

    private val viewModel: NotificationsViewModel by lazy {
        ViewModelProvider(this, NotificationsViewModel.factory(container))[NotificationsViewModel::class.java]
    }

    private lateinit var adapter: NotificationAdapter
    private var firstStart = true
    private var lastEventId = -1L
    private val stateAnnouncer = UiAnnouncer()
    private val emptyStateAnnouncer = UiAnnouncer()
    private var networkWatcher: NetworkWatcher? = null
    private val scrollRestore = NotificationScrollRestore()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityNotificationsBinding.inflate(layoutInflater)
        setContentView(binding.root)
        // 旋转重建时 VM 里可能还留着上一条一次性提示：不重复弹
        lastEventId = viewModel.state.value.event?.id ?: -1L

        binding.ivBack.setOnClickListener { finish() }
        binding.tvReadAll.setOnClickListener { viewModel.markAllRead() }
        binding.btnRetry.setOnClickListener { viewModel.load() }
        binding.swipeRefresh.setColorSchemeResources(R.color.ithome_red)
        binding.swipeRefresh.setOnRefreshListener { viewModel.refresh() }

        adapter = NotificationAdapter(
            onClick = { item -> openItem(item) },
            onRetry = { item -> viewModel.retryMarkRead(item.id) },
        )
        binding.rvList.layoutManager = LinearLayoutManager(this)
        binding.rvList.adapter = adapter
        binding.rvList.itemAnimator = null
        binding.rvList.addOnScrollListener(object : androidx.recyclerview.widget.RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: androidx.recyclerview.widget.RecyclerView, dx: Int, dy: Int) {
                val lm = recyclerView.layoutManager as? LinearLayoutManager ?: return
                viewModel.setScrollPosition(lm.findFirstVisibleItemPosition().coerceAtLeast(0))
            }
        })

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                SessionBus.expired.collect { navigateToLogin() }
            }
        }
    }

    private var leavingToLogin = false

    private fun navigateToLogin() {
        if (leavingToLogin) return
        leavingToLogin = true
        startActivity(
            Intent(this, LoginActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
            },
        )
        finish()
    }

    override fun onStart() {
        super.onStart()
        // 从公告详情返回时静默同步一次（首次进入由 VM init 负责）
        if (firstStart) {
            firstStart = false
        } else {
            viewModel.load()
        }
        if (networkWatcher == null) {
            networkWatcher = NetworkWatcher(this) {
                if (viewModel.state.value.error != null) viewModel.load()
            }
        }
        networkWatcher?.start()
    }

    override fun onStop() {
        networkWatcher?.stop()
        super.onStop()
    }

    override fun onDestroy() {
        networkWatcher?.stop()
        networkWatcher = null
        super.onDestroy()
    }

    private fun openItem(item: NotificationItem) {
        viewModel.markRead(item)
        val articleId = item.articleId.orEmpty()
        if (articleId.isNotBlank()) {
            pushActivity(ArticleActivity.intent(this, articleId))
            return
        }
        val url = item.url.orEmpty()
        if (url.startsWith("http://") || url.startsWith("https://")) {
            runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
        } else {
            Toast.makeText(this, "该通知没有关联的公告", Toast.LENGTH_SHORT).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun pushActivity(intent: Intent) {
        startActivity(intent)
        overridePendingTransition(R.anim.in_right, R.anim.out_left)
    }

    @Suppress("DEPRECATION")
    override fun finish() {
        super.finish()
        if (!leavingToLogin) {
            overridePendingTransition(R.anim.in_left, R.anim.out_right)
        }
    }

    private fun render(state: NotificationsViewModel.UiState) {
        val b = binding
        b.swipeRefresh.isRefreshing = state.refreshing
        if (!scrollRestore.isRestored && state.items.isNotEmpty()) {
            // 仅在适配器确认非空列表已应用后消费恢复机会；空列表/未应用前的布局不会清掉待恢复状态
            adapter.submit(state.items, state.pendingReadIds, state.readFailures) {
                scrollRestore.onListCommitted(adapter.itemCount, viewModel.state.value.scrollPosition) { position ->
                    (b.rvList.layoutManager as? LinearLayoutManager)?.scrollToPositionWithOffset(position, 0)
                }
            }
        } else {
            adapter.submit(state.items, state.pendingReadIds, state.readFailures)
        }

        val empty = state.items.isEmpty()
        b.llState.visibility = if (empty) View.VISIBLE else View.GONE
        b.rvList.visibility = if (empty) View.GONE else View.VISIBLE
        if (empty) {
            val presentation = when {
                state.loading -> UiCopy.present(true, false, null)
                state.error != null -> UiCopy.present(
                    loading = false,
                    hasContent = false,
                    error = null,
                    errorMessage = state.error,
                    errorPhase = state.errorPhase,
                )
                else -> UiCopy.present(
                    loading = false,
                    hasContent = false,
                    error = null,
                    emptyTitle = "暂无新消息",
                    emptyDescription = "新分析出的项目申报类公告会出现在这里。",
                )
            }
            UiStateBinder.bind(
                b.tvStateTitle,
                b.tvStateDesc,
                b.btnRetry,
                presentation,
                announcer = emptyStateAnnouncer,
            )
        }

        b.tvReadAll.visibility = if (state.unread > 0) View.VISIBLE else View.GONE
        b.tvReadAll.isEnabled = !state.readAllBusy
        b.tvReadAll.contentDescription = if (state.unread > 0) "全部标为已读，当前 ${state.unread} 条未读" else "全部已读"
        b.tvReadAll.text = if (state.readAllBusy) "处理中…" else "全部已读"

        val overflow = state.total > state.items.size
        val stale = if (!empty && state.error != null) UiCopy.staleText(null, state.error) else null
        val footerText = listOfNotNull(
            stale,
            if (overflow && !empty) "仅显示最近 ${state.items.size} 条，共 ${state.total} 条" else null,
        ).joinToString(" · ")
        b.tvFooter.visibility = if (footerText.isNotEmpty()) View.VISIBLE else View.GONE
        b.tvFooter.text = footerText
        if (footerText.isNotEmpty() && stateAnnouncer.shouldAnnounce(footerText)) {
            b.tvFooter.announceForAccessibility(footerText)
        }

        val event = state.event
        if (event != null && event.id != lastEventId) {
            lastEventId = event.id
            Toast.makeText(this, event.text, Toast.LENGTH_SHORT).show()
        }
    }
}
