package com.xmsb.app.ui.admin

import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.TextView
import android.widget.EditText
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.RecyclerView
import com.xmsb.app.App
import com.xmsb.app.AppContainer
import com.xmsb.app.R
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.ok
import com.xmsb.app.TestSupport.okWithMeta
import com.xmsb.app.data.model.AdminCreatedUser
import com.xmsb.app.data.model.AdminDeletedSite
import com.xmsb.app.data.model.AdminSite
import com.xmsb.app.data.model.User
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.repo.AdminRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import java.util.concurrent.atomic.AtomicInteger

/** 真实 Fragment/View 点击测试：错误空态只给重试，成功空列表才可新增，恢复后合法写恰好一次。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = App::class)
class AdminStaleGuardUiTest {

    class HostActivity : FragmentActivity() {
        override fun onCreate(savedInstanceState: Bundle?) {
            setTheme(R.style.Theme_Xmsb)
            super.onCreate(savedInstanceState)
        }
    }

    private fun site(): AdminSite = AdminSite(
        name = "site-a",
        listUrl = "https://example.com/list",
        category = "industry_policy",
        region = "全国",
        timezone = "Asia/Shanghai",
        itemXpath = "//li",
        titleXpath = ".//a",
        urlXpath = ".//a/@href",
        enabled = true,
    )

    private fun installAdminRepository(api: ApiService) {
        val app = RuntimeEnvironment.getApplication() as App
        val field = AppContainer::class.java.getDeclaredField("adminRepository")
        field.isAccessible = true
        field.set(app.container, AdminRepository(api, TestSupport.json))
    }

    private fun launchActivity(): HostActivity =
        Robolectric.buildActivity(HostActivity::class.java).setup().get()

    private fun idle() {
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun awaitUi(timeoutMs: Long = 10_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            idle()
            if (condition()) return
            Thread.sleep(10)
        }
        idle()
        assertTrue("条件在 ${timeoutMs}ms 内未满足", condition())
    }


    @Test
    fun usersErrorEmptyState_onlyRetry_thenRecoveryAllowsCreateExactlyOnce() {
        var fail = true
        val createCalls = AtomicInteger(0)
        val api = TestSupport.apiProxy { name, _ ->
            when (name) {
                "adminUsers" -> if (fail) {
                    throw RuntimeException("backend down")
                } else {
                    okWithMeta(emptyList<User>(), 0, 0)
                }
                "adminCreateUser" -> {
                    createCalls.incrementAndGet()
                    ok(AdminCreatedUser(id = 7, username = "synthetic-user", role = "user", status = "active"))
                }
                else -> error("unexpected $name")
            }
        }
        installAdminRepository(api)
        val activity = launchActivity()
        val fragment = AdminUsersFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()
        val vm = ViewModelProvider(fragment)[AdminUsersViewModel::class.java]
        fragment.refresh()
        awaitUi { vm.state.value.error != null && !vm.state.value.loading }

        val btnRetry = activity.findViewById<View>(R.id.btnRetry)
        val btnStateAdd = activity.findViewById<View>(R.id.btnStateAddUser)
        val btnAdd = activity.findViewById<View>(R.id.btnAddUser)
        val btnStaleRefresh = activity.findViewById<View>(R.id.btnStaleRefresh)
        assertEquals(View.VISIBLE, btnRetry.visibility)
        assertEquals(View.GONE, btnStateAdd.visibility)
        assertFalse("错误空态顶部新增必须禁用", btnAdd.isEnabled)
        assertEquals(View.GONE, btnStaleRefresh.visibility)

        // 真实点击错误空态的新增入口（隐藏/禁用）：不得打开表单，不得发起写请求
        btnStateAdd.performClick()
        btnAdd.performClick()
        idle()
        assertNull("错误空态点击新增不得打开表单", ShadowDialog.getLatestDialog())
        assertEquals(0, createCalls.get())

        fail = false
        btnRetry.performClick()
        awaitUi {
            val st = vm.state.value
            !st.loading && !st.stale && st.error == null && st.items.isEmpty()
        }
        idle()
        assertEquals(View.GONE, btnRetry.visibility)
        assertEquals(View.VISIBLE, btnStateAdd.visibility)
        assertTrue("成功空列表才恢复新增入口", btnAdd.isEnabled)

        btnStateAdd.performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)
        dialog.findViewById<EditText>(R.id.etUsername).setText("synthetic-user")
        val submit = dialog.findViewById<View>(R.id.btnSubmit)
        submit.performClick()
        submit.performClick()
        awaitUi { createCalls.get() == 1 }
        repeat(20) {
            idle()
            Thread.sleep(5)
        }
        assertEquals("恢复后合法创建恰好一次", 1, createCalls.get())
    }

    @Test
    fun sitesErrorEmptyState_onlyRetry_thenRecoveryAllowsCreateExactlyOnce() {
        var fail = true
        val createCalls = AtomicInteger(0)
        val api = TestSupport.apiProxy { name, _ ->
            when (name) {
                "adminSites" -> if (fail) {
                    throw RuntimeException("backend down")
                } else {
                    okWithMeta(emptyList<AdminSite>(), 0, 0)
                }
                "adminCreateSite" -> {
                    createCalls.incrementAndGet()
                    ok(site())
                }
                else -> error("unexpected $name")
            }
        }
        installAdminRepository(api)
        val activity = launchActivity()
        val fragment = AdminSitesFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()
        val vm = ViewModelProvider(fragment)[AdminSitesViewModel::class.java]
        fragment.refresh()
        awaitUi { vm.state.value.error != null && !vm.state.value.loading }

        val btnRetry = activity.findViewById<View>(R.id.btnRetry)
        val btnStateAdd = activity.findViewById<View>(R.id.btnStateAdd)
        val btnAdd = activity.findViewById<View>(R.id.btnAddSite)
        assertEquals(View.VISIBLE, btnRetry.visibility)
        assertEquals(View.GONE, btnStateAdd.visibility)
        assertFalse("错误空态顶部新增必须禁用", btnAdd.isEnabled)

        btnStateAdd.performClick()
        btnAdd.performClick()
        idle()
        assertNull("错误空态点击新增不得打开表单", ShadowDialog.getLatestDialog())
        assertEquals(0, createCalls.get())

        fail = false
        btnRetry.performClick()
        awaitUi {
            val st = vm.state.value
            !st.loading && !st.stale && st.error == null && st.sites.isEmpty()
        }
        idle()
        assertEquals(View.GONE, btnRetry.visibility)
        assertEquals(View.VISIBLE, btnStateAdd.visibility)
        assertTrue("成功空列表才恢复新增入口", btnAdd.isEnabled)

        btnStateAdd.performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)
        dialog.findViewById<EditText>(R.id.etName).setText("synthetic-site")
        dialog.findViewById<EditText>(R.id.etListUrl).setText("https://example.com/list")
        val save = dialog.findViewById<View>(R.id.btnSave)
        save.performClick()
        save.performClick()
        awaitUi { createCalls.get() == 1 }
        repeat(20) {
            idle()
            Thread.sleep(5)
        }
        assertEquals("恢复后合法新增站点恰好一次", 1, createCalls.get())
    }

    private fun layoutRows(activity: HostActivity, rvId: Int) {
        val rv = activity.findViewById<RecyclerView>(rvId)
        rv.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.AT_MOST),
        )
        rv.layout(0, 0, 1080, rv.measuredHeight.coerceAtLeast(600))
    }

    private fun awaitRow(activity: HostActivity, rvId: Int): RecyclerView.ViewHolder {
        val rv = activity.findViewById<RecyclerView>(rvId)
        var holder: RecyclerView.ViewHolder? = null
        awaitUi {
            idle()
            if (rv.adapter?.itemCount == 1) {
                layoutRows(activity, rvId)
                holder = rv.findViewHolderForAdapterPosition(0)
            }
            holder != null
        }
        return holder ?: error("row not laid out")
    }

    @Test
    fun usersCachedStale_isReadOnly_thenRefreshRecoveryAllowsRowActionOnce() {
        var fail = false
        val updateCalls = AtomicInteger(0)
        val createCalls = AtomicInteger(0)
        val user = TestSupport.user(id = 2, username = "alice", role = "user")
        val api = TestSupport.apiProxy { name, _ ->
            when (name) {
                "adminUsers" -> if (fail) {
                    throw RuntimeException("backend down")
                } else {
                    okWithMeta(listOf(user), 1, 0)
                }
                "adminUpdateUser" -> {
                    updateCalls.incrementAndGet()
                    ok(user.copy(status = "disabled"))
                }
                "adminCreateUser" -> {
                    createCalls.incrementAndGet()
                    ok(AdminCreatedUser(id = 9, username = "x", role = "user", status = "active"))
                }
                else -> error("unexpected $name")
            }
        }
        installAdminRepository(api)
        val activity = launchActivity()
        val fragment = AdminUsersFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()
        val vm = ViewModelProvider(fragment)[AdminUsersViewModel::class.java]
        fragment.refresh()
        awaitUi { vm.state.value.items.size == 1 && !vm.state.value.loading && !vm.state.value.stale }
        var holder = awaitRow(activity, R.id.rvUsers)
        assertEquals("alice", holder.itemView.findViewById<TextView>(R.id.tvUsername).text.toString())

        fail = true
        fragment.refresh()
        awaitUi { vm.state.value.error != null && !vm.state.value.loading && vm.state.value.stale }
        val btnStaleRefresh = activity.findViewById<View>(R.id.btnStaleRefresh)
        val btnAdd = activity.findViewById<View>(R.id.btnAddUser)
        val count = activity.findViewById<TextView>(R.id.tvUsersCount)
        val rv = activity.findViewById<RecyclerView>(R.id.rvUsers)
        awaitUi {
            idle()
            layoutRows(activity, R.id.rvUsers)
            val vh = rv.findViewHolderForAdapterPosition(0)
            if (vh != null) holder = vh
            vh != null && !vh.itemView.findViewById<View>(R.id.tvUserStatusAction).isEnabled
        }
        holder = rv.findViewHolderForAdapterPosition(0) ?: holder
        assertEquals(View.VISIBLE, btnStaleRefresh.visibility)
        assertTrue("旧缓存应提示更新失败", count.text.contains("更新失败"))
        assertTrue("旧缓存应提示上次结果", count.text.contains("上次结果"))
        assertEquals("旧缓存仍应只读展示", View.VISIBLE, rv.visibility)
        assertFalse(btnAdd.isEnabled)
        val statusAction = holder.itemView.findViewById<View>(R.id.tvUserStatusAction)
        val resetAction = holder.itemView.findViewById<View>(R.id.tvUserResetAction)
        val roleAction = holder.itemView.findViewById<View>(R.id.tvUserRoleAction)
        assertFalse("旧缓存行状态操作必须禁用", statusAction.isEnabled)
        assertFalse("旧缓存行重置密码必须禁用", resetAction.isEnabled)
        assertFalse("旧缓存行角色操作必须禁用", roleAction.isEnabled)
        statusAction.performClick()
        resetAction.performClick()
        roleAction.performClick()
        idle()
        assertEquals(0, updateCalls.get())
        assertEquals(0, createCalls.get())
        assertNull("旧缓存行点击不得打开写弹窗", ShadowDialog.getLatestDialog())

        fail = false
        btnStaleRefresh.performClick()
        awaitUi { !vm.state.value.loading && !vm.state.value.stale && vm.state.value.error == null }
        awaitUi {
            idle()
            layoutRows(activity, R.id.rvUsers)
            val vh = rv.findViewHolderForAdapterPosition(0)
            if (vh != null) holder = vh
            vh != null && vh.itemView.findViewById<View>(R.id.tvUserStatusAction).isEnabled
        }
        holder = rv.findViewHolderForAdapterPosition(0) ?: holder
        assertEquals(View.GONE, btnStaleRefresh.visibility)
        assertTrue("刷新成功后恢复新增", btnAdd.isEnabled)
        val recoveredStatus = holder.itemView.findViewById<View>(R.id.tvUserStatusAction)
        assertTrue(recoveredStatus.isEnabled)
        recoveredStatus.performClick()
        awaitUi { updateCalls.get() == 1 }
        awaitUi { vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale }
        repeat(20) {
            idle()
            Thread.sleep(5)
        }
        assertEquals("恢复后行内合法动作恰好一次", 1, updateCalls.get())
    }

    @Test
    fun sitesCachedStale_isReadOnly_thenRefreshRecoveryAllowsRowActionOnce() {
        var fail = false
        val updateCalls = AtomicInteger(0)
        val deleteCalls = AtomicInteger(0)
        val createCalls = AtomicInteger(0)
        val api = TestSupport.apiProxy { name, _ ->
            when (name) {
                "adminSites" -> if (fail) {
                    throw RuntimeException("backend down")
                } else {
                    okWithMeta(listOf(site()), 1, 0)
                }
                "adminUpdateSite" -> {
                    updateCalls.incrementAndGet()
                    ok(site().copy(enabled = false))
                }
                "adminDeleteSite" -> {
                    deleteCalls.incrementAndGet()
                    ok(AdminDeletedSite(name = "site-a", deleted = true))
                }
                "adminCreateSite" -> {
                    createCalls.incrementAndGet()
                    ok(site())
                }
                else -> error("unexpected $name")
            }
        }
        installAdminRepository(api)
        val activity = launchActivity()
        val fragment = AdminSitesFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()
        val vm = ViewModelProvider(fragment)[AdminSitesViewModel::class.java]
        fragment.refresh()
        awaitUi { vm.state.value.sites.size == 1 && !vm.state.value.loading && !vm.state.value.stale }
        var holder = awaitRow(activity, R.id.rvSites)
        assertEquals("site-a", holder.itemView.findViewById<TextView>(R.id.tvSiteName).text.toString())

        fail = true
        fragment.refresh()
        awaitUi { vm.state.value.error != null && !vm.state.value.loading && vm.state.value.stale }
        val btnStaleRefresh = activity.findViewById<View>(R.id.btnStaleRefresh)
        val btnAdd = activity.findViewById<View>(R.id.btnAddSite)
        val count = activity.findViewById<TextView>(R.id.tvSitesCount)
        val rv = activity.findViewById<RecyclerView>(R.id.rvSites)
        awaitUi {
            idle()
            layoutRows(activity, R.id.rvSites)
            val vh = rv.findViewHolderForAdapterPosition(0)
            if (vh != null) holder = vh
            vh != null && !vh.itemView.findViewById<View>(R.id.tvSiteToggle).isEnabled
        }
        holder = rv.findViewHolderForAdapterPosition(0) ?: holder
        assertEquals(View.VISIBLE, btnStaleRefresh.visibility)
        assertTrue(count.text.contains("更新失败"))
        assertTrue(count.text.contains("上次结果"))
        assertEquals("旧缓存仍应只读展示", View.VISIBLE, rv.visibility)
        assertFalse(btnAdd.isEnabled)
        val editAction = holder.itemView.findViewById<View>(R.id.tvSiteEdit)
        val toggleAction = holder.itemView.findViewById<View>(R.id.tvSiteToggle)
        val deleteAction = holder.itemView.findViewById<View>(R.id.tvSiteDelete)
        assertFalse("旧缓存行编辑必须禁用", editAction.isEnabled)
        assertFalse("旧缓存行启停必须禁用", toggleAction.isEnabled)
        assertFalse("旧缓存行删除必须禁用", deleteAction.isEnabled)
        editAction.performClick()
        toggleAction.performClick()
        deleteAction.performClick()
        idle()
        assertEquals(0, updateCalls.get())
        assertEquals(0, deleteCalls.get())
        assertEquals(0, createCalls.get())
        assertNull("旧缓存行点击不得打开编辑/删除弹窗", ShadowDialog.getLatestDialog())

        fail = false
        btnStaleRefresh.performClick()
        awaitUi { !vm.state.value.loading && !vm.state.value.stale && vm.state.value.error == null }
        awaitUi {
            idle()
            layoutRows(activity, R.id.rvSites)
            val vh = rv.findViewHolderForAdapterPosition(0)
            if (vh != null) holder = vh
            vh != null && vh.itemView.findViewById<View>(R.id.tvSiteToggle).isEnabled
        }
        holder = rv.findViewHolderForAdapterPosition(0) ?: holder
        assertEquals(View.GONE, btnStaleRefresh.visibility)
        assertTrue("刷新成功后恢复新增", btnAdd.isEnabled)
        val recoveredToggle = holder.itemView.findViewById<View>(R.id.tvSiteToggle)
        assertTrue(recoveredToggle.isEnabled)
        recoveredToggle.performClick()
        awaitUi { updateCalls.get() == 1 }
        awaitUi { vm.state.value.inFlight.isEmpty() && !vm.state.value.loading && !vm.state.value.stale }
        repeat(20) {
            idle()
            Thread.sleep(5)
        }
        assertEquals("恢复后行内合法动作恰好一次", 1, updateCalls.get())
    }

    @Test
    fun usersOpenCreateSheet_thenRefreshFails_submitBlocked_thenRecoveryCreatesOnce() {
        var fail = false
        val createCalls = AtomicInteger(0)
        val api = TestSupport.apiProxy { name, _ ->
            when (name) {
                "adminUsers" -> if (fail) {
                    throw RuntimeException("backend down")
                } else {
                    okWithMeta(emptyList<User>(), 0, 0)
                }
                "adminCreateUser" -> {
                    createCalls.incrementAndGet()
                    ok(AdminCreatedUser(id = 9, username = "synthetic-user", role = "user", status = "active"))
                }
                else -> error("unexpected $name")
            }
        }
        installAdminRepository(api)
        val activity = launchActivity()
        val fragment = AdminUsersFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()
        val vm = ViewModelProvider(fragment)[AdminUsersViewModel::class.java]
        fragment.refresh()
        awaitUi { !vm.state.value.loading && vm.state.value.error == null && vm.state.value.stale.not() }
        activity.findViewById<View>(R.id.btnAddUser).performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)
        dialog.findViewById<EditText>(R.id.etUsername).setText("synthetic-user")

        fail = true
        fragment.refresh()
        awaitUi { vm.state.value.error != null && !vm.state.value.loading && vm.state.value.stale }
        idle()
        assertTrue("刷新失败不得关闭已打开表单", dialog.isShowing)
        val submit = dialog.findViewById<View>(R.id.btnSubmit)
        val formError = dialog.findViewById<TextView>(R.id.tvFormError)
        submit.performClick()
        idle()
        assertEquals(AdminUsersViewModel.STALE_WRITE_MESSAGE, formError.text.toString())
        assertEquals(View.VISIBLE, formError.visibility)
        assertEquals("失败期间表单提交写调用必须为零", 0, createCalls.get())

        fail = false
        activity.findViewById<View>(R.id.btnRetry).performClick()
        awaitUi {
            val st = vm.state.value
            !st.loading && !st.stale && st.error == null && st.items.isEmpty()
        }
        idle()
        submit.performClick()
        awaitUi {
            createCalls.get() == 1 && !dialog.isShowing &&
                vm.state.value.inFlight.isEmpty() && !vm.state.value.loading
        }
        repeat(20) {
            idle()
            Thread.sleep(5)
        }
        assertEquals("恢复后表单合法提交恰好一次", 1, createCalls.get())
    }

    @Test
    fun sitesOpenSiteSheet_thenRefreshFails_submitBlocked_thenRecoverySavesOnce() {
        var fail = false
        val createCalls = AtomicInteger(0)
        val api = TestSupport.apiProxy { name, _ ->
            when (name) {
                "adminSites" -> if (fail) {
                    throw RuntimeException("backend down")
                } else {
                    okWithMeta(emptyList<AdminSite>(), 0, 0)
                }
                "adminCreateSite" -> {
                    createCalls.incrementAndGet()
                    ok(site())
                }
                else -> error("unexpected $name")
            }
        }
        installAdminRepository(api)
        val activity = launchActivity()
        val fragment = AdminSitesFragment()
        activity.supportFragmentManager.beginTransaction()
            .add(android.R.id.content, fragment)
            .commitNow()
        val vm = ViewModelProvider(fragment)[AdminSitesViewModel::class.java]
        fragment.refresh()
        awaitUi { !vm.state.value.loading && vm.state.value.error == null && vm.state.value.stale.not() }
        activity.findViewById<View>(R.id.btnAddSite).performClick()
        idle()
        val dialog = ShadowDialog.getLatestDialog()
        assertNotNull(dialog)
        assertTrue(dialog.isShowing)
        dialog.findViewById<EditText>(R.id.etName).setText("synthetic-site")
        dialog.findViewById<EditText>(R.id.etListUrl).setText("https://example.com/list")

        fail = true
        fragment.refresh()
        awaitUi { vm.state.value.error != null && !vm.state.value.loading && vm.state.value.stale }
        idle()
        assertTrue("刷新失败不得关闭已打开表单", dialog.isShowing)
        val save = dialog.findViewById<View>(R.id.btnSave)
        val formError = dialog.findViewById<TextView>(R.id.tvFormError)
        save.performClick()
        idle()
        assertEquals(AdminSitesViewModel.STALE_WRITE_MESSAGE, formError.text.toString())
        assertEquals(View.VISIBLE, formError.visibility)
        assertEquals("失败期间表单提交写调用必须为零", 0, createCalls.get())

        fail = false
        activity.findViewById<View>(R.id.btnRetry).performClick()
        awaitUi {
            val st = vm.state.value
            !st.loading && !st.stale && st.error == null && st.sites.isEmpty()
        }
        idle()
        save.performClick()
        awaitUi {
            createCalls.get() == 1 && !dialog.isShowing &&
                vm.state.value.inFlight.isEmpty() && !vm.state.value.loading
        }
        repeat(20) {
            idle()
            Thread.sleep(5)
        }
        assertEquals("恢复后表单合法提交恰好一次", 1, createCalls.get())
    }
}
