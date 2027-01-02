package com.xmsb.app

import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.webkit.WebView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.espresso.Espresso
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.UiController
import androidx.test.espresso.ViewAction
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.action.ViewActions.closeSoftKeyboard
import androidx.test.espresso.action.ViewActions.replaceText
import androidx.test.espresso.action.ViewActions.scrollTo
import androidx.test.espresso.action.ViewActions.typeText
import androidx.test.espresso.assertion.ViewAssertions.matches
import androidx.test.espresso.matcher.ViewMatchers.Visibility
import androidx.test.espresso.matcher.ViewMatchers.isAssignableFrom
import androidx.test.espresso.matcher.ViewMatchers.isChecked
import androidx.test.espresso.matcher.ViewMatchers.isDisplayed
import androidx.test.espresso.matcher.ViewMatchers.isNotChecked
import androidx.test.espresso.matcher.ViewMatchers.withContentDescription
import androidx.test.espresso.matcher.ViewMatchers.withEffectiveVisibility
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.espresso.matcher.ViewMatchers.withText
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.xmsb.app.data.local.KeystoreTokenCipher
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.User
import com.xmsb.app.ui.notification.NotificationsActivity
import com.xmsb.app.ui.login.LoginActivity
import com.xmsb.app.ui.article.ArticleActivity
import com.xmsb.app.ui.main.MainActivity
import kotlinx.serialization.json.Json
import org.hamcrest.Matcher
import org.hamcrest.Matchers.allOf
import org.hamcrest.Matchers.containsString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * WP11 Android acceptance instrumentation tests (Espresso) against the isolated synthetic
 * mock at 127.0.0.1:18080 via `adb reverse` (or 10.0.2.2:18080 on an emulator).
 * Synthetic accounts/data only; never production.
 */
@RunWith(AndroidJUnit4::class)
class Wp11AcceptanceTest {

    private lateinit var context: Context

    private val testJson = Json {
        ignoreUnknownKeys = true
        coerceInputValues = true
    }

    /** 隔离的 SharedPreferences 文件名：真实 KeystoreTokenCipher 测试不触碰应用真实 xmsb_prefs。 */
    private class IsolatedPrefsContext(base: Context) : ContextWrapper(base) {
        override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences =
            super.getSharedPreferences(if (name == "xmsb_prefs") TEST_PREFS_NAME else name, mode)

        companion object {
            const val TEST_PREFS_NAME = "xmsb_prefs_keystore_instrumented_test"
        }
    }

    private val editorToken = "wp11-editor-token"
    private val adminToken = "wp11-admin-token"
    private val editorUserJson = """{"id":7,"username":"editor","display_name":"验收用户","department":"综合处","role":"user","status":"active","must_change_password":false,"last_login_at":"2026-12-30T02:00:00Z","created_at":"2026-02-01T00:00:00Z","updated_at":"2026-12-30T02:00:00Z","is_admin":false}"""
    private val adminUserJson = """{"id":1,"username":"admin","display_name":"验收管理员","department":"信息中心","role":"admin","status":"active","must_change_password":false,"last_login_at":"2026-12-30T01:00:00Z","created_at":"2026-01-01T00:00:00Z","updated_at":"2026-12-30T01:00:00Z","is_admin":true}"""

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        // Suppress the Android 13+ notification permission dialog so MainActivity
        // stays RESUMED for Espresso; the dialog itself is exercised in the adb drive.
        prefs().edit().clear().putBoolean("notify.perm_asked", true).commit()
    }

    private fun prefs() = context.getSharedPreferences("xmsb_prefs", Context.MODE_PRIVATE)

    private fun seedSession(token: String, userJson: String, history: String? = null) {
        prefs().edit()
            .putString("auth.token", token)
            .putString("auth.user", userJson)
            .apply { if (history != null) putString("search.history", history) }
            .commit()
    }

    private fun waitForId(id: Int, timeoutMs: Long = 15_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                onView(withId(id)).check(matches(isDisplayed()))
                return
            } catch (t: Throwable) {
                last = t.message
                SystemClock.sleep(250)
            }
        }
        throw AssertionError("waitForId $id timeout; last=$last")
    }

    private fun waitForTextContains(id: Int, expected: String, timeoutMs: Long = 25_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                onView(withId(id)).check(matches(withText(containsString(expected))))
                return
            } catch (t: Throwable) {
                last = t.message
                SystemClock.sleep(250)
            }
        }
        throw AssertionError("waitForTextContains id=$id expected=$expected timeout; last=$last")
    }

    private fun waitForText(text: String, timeoutMs: Long = 25_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                onView(withText(text)).check(matches(isDisplayed()))
                return
            } catch (t: Throwable) {
                last = t.message
                SystemClock.sleep(250)
            }
        }
        throw AssertionError("waitForText \"$text\" timeout; last=$last")
    }

    private fun waitForContentDescription(id: Int, expected: String, timeoutMs: Long = 15_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                onView(withId(id)).check(matches(withContentDescription(expected)))
                return
            } catch (t: Throwable) {
                last = t.message
                SystemClock.sleep(250)
            }
        }
        throw AssertionError("waitForContentDescription id=$id expected=$expected timeout; last=$last")
    }

    private fun waitForGone(id: Int, timeoutMs: Long = 20_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                onView(withId(id)).check(matches(withEffectiveVisibility(Visibility.GONE)))
                return
            } catch (t: Throwable) {
                last = t.message
                SystemClock.sleep(250)
            }
        }
        throw AssertionError("waitForGone id=$id timeout; last=$last")
    }

    private fun waitForChecked(id: Int, checked: Boolean, timeoutMs: Long = 20_000) {
        val matcher = if (checked) isChecked() else isNotChecked()
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                onView(withId(id)).check(matches(matcher))
                return
            } catch (t: Throwable) {
                last = t.message
                SystemClock.sleep(250)
            }
        }
        throw AssertionError("waitForChecked id=$id expected=$checked timeout; last=$last")
    }

    /** Reads mock control state from the host; refuses any non-loopback base URL. */
    private fun mockState(): JSONObject {
        val base = BuildConfig.API_BASE_URL.removeSuffix("/insight/api/").trimEnd('/')
        check(base.startsWith("http://127.0.0.1:") || base.startsWith("http://10.0.2.2:")) {
            "Synthetic mock required; refusing to call $base/__state"
        }
        val connection = URL("$base/__state").openConnection() as HttpURLConnection
        return try {
            connection.connectTimeout = 2_000
            connection.readTimeout = 2_000
            connection.requestMethod = "GET"
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            JSONObject(body)
        } finally {
            connection.disconnect()
        }
    }

    private fun waitForMockPrefPush(expected: Boolean, timeoutMs: Long = 20_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last: String? = null
        while (System.currentTimeMillis() < deadline) {
            try {
                val actual = mockState().getJSONObject("prefs").getJSONObject("editor")
                    .getBoolean("push_enabled")
                if (actual == expected) return
                last = "push_enabled=$actual"
            } catch (t: Throwable) {
                last = t.message
            }
            SystemClock.sleep(250)
        }
        throw AssertionError("mock prefs push_enabled != $expected; last=$last")
    }

    private fun clickFirstRecyclerItem(): ViewAction = object : ViewAction {
        override fun getConstraints(): Matcher<View> = isAssignableFrom(RecyclerView::class.java)
        override fun getDescription(): String = "click first RecyclerView item"
        override fun perform(uiController: UiController, view: View) {
            val rv = view as RecyclerView
            val holder = rv.findViewHolderForAdapterPosition(0)
                ?: throw AssertionError("RecyclerView has no item at position 0")
            holder.itemView.performClick()
            uiController.loopMainThreadUntilIdle()
        }
    }

    private fun assertRecyclerHasItems(id: Int, timeoutMs: Long = 15_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var count = -1
            try {
                onView(withId(id)).check { view, noView ->
                    if (noView != null) throw noView
                    val rv = view as RecyclerView
                    count = rv.adapter?.itemCount ?: 0
                    assertTrue("RecyclerView $id should have items", count > 0)
                }
                return
            } catch (t: Throwable) {
                SystemClock.sleep(250)
            }
        }
        throw AssertionError("assertRecyclerHasItems $id timeout")
    }

    private fun webText(scenario: ActivityScenario<ArticleActivity>): String {
        val ref = AtomicReference("")
        val latch = CountDownLatch(1)
        scenario.onActivity { activity ->
            val webView = activity.findViewById<WebView>(R.id.webView)
            webView.evaluateJavascript(
                "(function(){try{return btoa(unescape(encodeURIComponent(document.body?document.body.innerText:'')))}catch(e){return ''}})()",
            ) { value ->
                val raw = value?.trim()?.trim('"') ?: ""
                ref.set(
                    if (raw.isEmpty() || raw == "null") ""
                    else String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8),
                )
                latch.countDown()
            }
        }
        latch.await(3, TimeUnit.SECONDS)
        return ref.get()
    }

    private fun waitForWebText(scenario: ActivityScenario<ArticleActivity>, expected: String, timeoutMs: Long = 20_000) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = ""
        while (System.currentTimeMillis() < deadline) {
            last = webText(scenario)
            if (last.contains(expected)) return
            SystemClock.sleep(250)
        }
        throw AssertionError("web text missing '$expected'; tail=${last.takeLast(300)}")
    }

    @Test
    fun adminArticle_ChecklistGenerate() {
        seedSession(adminToken, adminUserJson)
        val intent = Intent(context, ArticleActivity::class.java)
            .putExtra(ArticleActivity.EXTRA_ARTICLE_ID, "art-001")
        ActivityScenario.launch<ArticleActivity>(intent).use { scenario ->
            waitForId(R.id.webView, 20_000)
            waitForWebText(scenario, "申报条件", 20_000)
            scenario.onActivity { activity ->
                activity.findViewById<WebView>(R.id.webView)
                    .evaluateJavascript("XmsbBridge.toggleChecklist(true)", null)
            }
            waitForWebText(scenario, "准备营业执照复印件并加盖公章", 20_000)
            val text = webText(scenario)
            assertTrue("checklist items should render", text.contains("核对截止时间并提前提交"))
        }
    }

    @Test
    fun adminLogin_AdminConsole() {
        // 1) Login screen: normal entry rejects admin account, admin mode succeeds -> AdminActivity.
        ActivityScenario.launch(LoginActivity::class.java).use {
            waitForId(R.id.tvModeSwitch)
            onView(withId(R.id.etUsername)).perform(replaceText("admin"))
            onView(withId(R.id.etPassword)).perform(replaceText("admin12345"), closeSoftKeyboard())
            onView(withId(R.id.btnLogin)).perform(click())
            waitForTextContains(R.id.tvError, "该账号为管理员")
            onView(withId(R.id.tvModeSwitch)).perform(click())
            onView(withId(R.id.etUsername)).perform(replaceText("admin"))
            onView(withId(R.id.etPassword)).perform(replaceText("admin12345"), closeSoftKeyboard())
            onView(withId(R.id.btnLogin)).perform(click())
            waitForTextContains(R.id.tvTitle, "管理控制台")
            waitForTextContains(R.id.tvTotalArticles, "12")
            // Close AdminActivity so MainActivity is the RESUMED top activity next.
            onView(withId(R.id.ivBack)).perform(click())
            SystemClock.sleep(800)
        }
    }

    @Test
    fun adminJobsPage_LifecycleAndStates() {
        seedSession(adminToken, adminUserJson)
        ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java),
        ).use {
        waitForId(R.id.homeTabBar)
        // 2) Profile -> Software settings -> Jobs (admin entry).
        onView(withId(R.id.navProfile)).perform(click())
        waitForId(R.id.llRowSoftware)
        onView(withId(R.id.llRowSoftware)).perform(click())
        waitForId(R.id.llSoftwareJobs)
        onView(withId(R.id.llSoftwareJobs)).perform(click())
        try {
            waitForTextContains(R.id.tvListStatus, "共 5 个作业", 15_000)
        } catch (t: Throwable) {
            // Under emulator load the first list request can hit a transient network error;
            // the page exposes a manual refresh button for exactly this recovery path.
            onView(withId(R.id.tvRefresh)).perform(click())
            waitForTextContains(R.id.tvListStatus, "共 5 个作业", 20_000)
        }
        // 3) queued -> running -> partial lifecycle.
        onView(withText("job-lifecycle")).perform(click())
        waitForTextContains(R.id.tvStatus, "部分完成（成功 4 / 失败 1）", 25_000)
        waitForTextContains(R.id.tvPartialWarning, "部分完成")
        waitForTextContains(R.id.tvAttemptsText, "模型尝试 4 次")
        waitForTextContains(R.id.tvHintText, "作业已结束，停止轮询")
        // 4) failed job with error category.
        onView(withText("job-failed")).perform(click())
        waitForTextContains(R.id.tvStatus, "失败")
        waitForTextContains(R.id.tvErrorText, "上游分析超时")
        // WP9 S1: raw error_category is no longer exposed; user-safe label is shown instead.
        waitForTextContains(R.id.tvErrorText, "原因：作业执行异常")
        onView(withId(R.id.btnStop)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        // 5) running: stop polling, keep job id, manual refresh resumes, stop again.
        onView(withText("job-running")).perform(click())
        waitForTextContains(R.id.tvStatus, "运行中")
        waitForId(R.id.btnStop)
        onView(withId(R.id.btnStop)).perform(click())
        waitForTextContains(R.id.tvRetryText, "已停止自动刷新")
        onView(withId(R.id.btnStop)).check(matches(withEffectiveVisibility(Visibility.GONE)))
        onView(withId(R.id.btnRefresh)).perform(click())
        waitForId(R.id.btnStop)
        onView(withId(R.id.btnStop)).perform(click())
        waitForTextContains(R.id.tvRetryText, "已停止自动刷新")
        // 6) queued with retry_after shows retry hint, not failure.
        onView(withText("job-queued")).perform(click())
        waitForTextContains(R.id.tvStatus, "排队等待重试")
        waitForTextContains(R.id.tvRetryText, "排队等待重试")
        onView(withId(R.id.btnStop)).perform(click())
        // 7) degraded success is explicitly labelled as limited.
        onView(withText("job-degraded")).perform(click())
        waitForTextContains(R.id.tvStatus, "已降级完成（功能受限）")
        waitForTextContains(R.id.tvDegradedWarning, "已降级完成（功能受限）")
        // 8) unknown job id stops polling with not-found message.
        onView(withId(R.id.etJobId)).perform(replaceText("job-404"), closeSoftKeyboard())
        onView(withId(R.id.btnOpenJob)).perform(click())
        waitForTextContains(R.id.tvStatus, "作业不存在或已过期", 30_000)
        waitForTextContains(R.id.tvHintText, "已停止轮询")
        }
    }

    @Test
    fun editorHome_Category_Search_Detail_Favorite() {
        seedSession(editorToken, editorUserJson)
        ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java),
        ).use {
            waitForId(R.id.homeTabBar)
            // WP8 home loads blocks independently; poll until the latest block renders the title.
            waitForText("2026 年度重点研发计划项目申报通知", 25_000)
            // Category list loads from the mock.
            onView(withId(R.id.navCategory)).perform(click())
            waitForId(R.id.rvList)
            assertRecyclerHasItems(R.id.rvList)
            // Two-stage search: entry page -> results -> detail. Entry lives in the top bar only.
            onView(withId(R.id.llSearchPill)).perform(click())
            waitForId(R.id.etKeyword)
            onView(withId(R.id.etKeyword)).perform(typeText("project"), closeSoftKeyboard())
            onView(withId(R.id.ivSearch)).perform(click())
            waitForId(R.id.rvResults)
            assertRecyclerHasItems(R.id.rvResults)
            onView(withId(R.id.rvResults)).perform(clickFirstRecyclerItem())
            waitForId(R.id.webView, 20_000)
            waitForContentDescription(R.id.ivFavorite, "收藏")
            onView(withId(R.id.ivFavorite)).perform(click())
            waitForContentDescription(R.id.ivFavorite, "取消收藏")
            // The UI assertion above verified the favorite round-trip (收藏 → 取消收藏);
            // also confirm the synthetic editor session is still the active session.
            // 生产落盘为 enc:v1 密文，应通过 Prefs 解密读取校验会话仍在
            val tokenAfterFavorite = Prefs(context).token
            assertEquals(editorToken, tokenAfterFavorite)
        }
    }

    @Test
    fun logout_clearsSessionAndSearchHistory() {
        seedSession("wp11-logout-token", editorUserJson, history = "[\"项目申报\"]")
        ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java),
        ).use {
            waitForId(R.id.homeTabBar)
            onView(withId(R.id.navProfile)).perform(click())
            waitForId(R.id.llRowSoftware)
            onView(withId(R.id.llRowSoftware)).perform(click())
            waitForId(R.id.llSoftwareAccount)
            onView(withId(R.id.llSoftwareAccount)).perform(scrollTo(), click())
            waitForId(R.id.llLogout)
            onView(withId(R.id.llLogout)).perform(scrollTo(), click())
            waitForId(android.R.id.button1)
            onView(withText("退出")).perform(click())
            waitForId(R.id.etUsername)
            assertNull(prefs().getString("auth.token", null))
            assertNull(prefs().getString("auth.user", null))
            assertNull(prefs().getString("search.history", null))
        }
    }

    @Test
    fun unauthorized401_clearsSessionAndHistory() {
        seedSession("wp11-invalid-token", editorUserJson, history = "[\"项目申报\"]")
        ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java),
        ).use {
            // /v1/auth/me returns 401 -> SessionBus.expired -> LoginActivity.
            waitForId(R.id.etUsername, 20_000)
            assertNull(prefs().getString("auth.token", null))
            assertNull(prefs().getString("auth.user", null))
            assertNull(prefs().getString("search.history", null))
        }
    }

    @Test
    fun notifications_ListAndMarkAllRead() {
        seedSession(editorToken, editorUserJson)
        ActivityScenario.launch(NotificationsActivity::class.java).use {
            waitForText("新项目申报公告", 25_000)
            waitForText("申报截止提醒", 25_000)
            waitForContentDescription(R.id.tvReadAll, "全部标为已读，当前 1 条未读", 20_000)
            onView(withId(R.id.tvReadAll)).perform(click())
            waitForGone(R.id.tvReadAll, 20_000)
            waitForText("新项目申报公告", 10_000)
            // 生产落盘为 enc:v1 密文，应通过 Prefs 解密读取校验会话仍在
            assertEquals(editorToken, Prefs(context).token)
        }
    }

    @Test
    fun profilePreferences_LoadToggleSavePersists() {
        seedSession(editorToken, editorUserJson)
        ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java),
        ).use {
            waitForId(R.id.homeTabBar)
            onView(withId(R.id.navProfile)).perform(click())
            waitForId(R.id.llRowSoftware)
            onView(withId(R.id.llRowSoftware)).perform(click())
            waitForId(R.id.llSoftwarePref)
            onView(withId(R.id.llSoftwarePref)).perform(click())
            // Layout default is unchecked; the mock default is push_enabled=true.
            waitForChecked(R.id.swPush, true, 25_000)
            waitForText("新一代信息技术", 20_000)
            onView(withId(R.id.swPush)).perform(scrollTo(), click())
            onView(withId(R.id.swPush)).check(matches(isNotChecked()))
            onView(withId(R.id.btnSavePref)).perform(scrollTo(), click())
            waitForMockPrefPush(false, 25_000)
        }
        // 新建 Activity/ViewModel 重新读取服务端偏好：仅在同一 ViewModel 内重开面板会因 prefLoaded=true
        // 跳过 GET（CodeRabbit 指出），无法验证保存后的服务端持久化；这里强制一次全新加载。
        ActivityScenario.launch<MainActivity>(
            Intent(context, MainActivity::class.java),
        ).use {
            // ActivityScenario 可能恢复上次停留在 Home、Profile 主列表或已展开的设置面板，逐一兼容。
            var alreadyOnPrefs = false
            try {
                waitForId(R.id.swPush, 4_000)
                alreadyOnPrefs = true
            } catch (_: Throwable) {
                // 需要先导航到设置面板
            }
            if (!alreadyOnPrefs) {
                var onHome = false
                try {
                    waitForId(R.id.homeTabBar, 4_000)
                    onHome = true
                } catch (_: Throwable) {
                    // 已恢复 Profile 主界面
                }
                if (onHome) {
                    onView(withId(R.id.navProfile)).perform(click())
                }
                waitForId(R.id.llRowSoftware, 15_000)
                onView(withId(R.id.llRowSoftware)).perform(click())
                waitForId(R.id.llSoftwarePref, 15_000)
                onView(withId(R.id.llSoftwarePref)).perform(click())
            }
            waitForId(R.id.swPush, 20_000)
            waitForChecked(R.id.swPush, false, 25_000)
        }
    }

    @Test
    fun keystoreCipher_roundTrip_randomIv_andCorruptCiphertextReturnsNull() {
        val cipher = KeystoreTokenCipher(context)
        val token = "instrumented-token-${System.nanoTime()}"
        val first = cipher.encrypt(token)
        val second = cipher.encrypt(token)
        assertTrue("密文必须带版本前缀", first.startsWith("enc:v1:"))
        assertFalse("密文不得包含明文", first.contains(token))
        assertNotEquals("两次加密应使用不同随机 IV", first, second)
        assertEquals(token, cipher.decrypt(first))
        assertEquals(token, cipher.decrypt(second))

        assertNull("非密文格式应返回 null", cipher.decrypt("plain-token"))
        assertNull("截断格式应返回 null", cipher.decrypt("enc:v1:AAAA"))

        val bytes = Base64.decode(first.removePrefix("enc:v1:"), Base64.NO_WRAP)
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
        val tampered = "enc:v1:" + Base64.encodeToString(bytes, Base64.NO_WRAP)
        assertNull("篡改 GCM tag 的密文应返回 null", cipher.decrypt(tampered))

        val truncatedBytes = bytes.copyOf(bytes.size - 1)
        val truncated = "enc:v1:" + Base64.encodeToString(truncatedBytes, Base64.NO_WRAP)
        assertNull("截断的 GCM 密文应返回 null", cipher.decrypt(truncated))
    }

    @Test
    fun productionPrefs_encryptsToken_migratesLegacyPlaintext_andClearsTamperedSession() {
        val isolated = IsolatedPrefsContext(context)
        val testPrefs = context.getSharedPreferences(IsolatedPrefsContext.TEST_PREFS_NAME, Context.MODE_PRIVATE)
        testPrefs.edit().clear().commit()
        try {
            val user = User(
                id = 7,
                username = "instrumented",
                displayName = "Instrumented",
                department = "测试部门",
                role = "user",
                status = "active",
            )
            // 模拟旧版本明文落盘（含用户快照与用户域设置）
            testPrefs.edit()
                .putString("auth.token", "legacy-token")
                .putString("auth.user", testJson.encodeToString(User.serializer(), user))
                .putString("search.history", "[\"历史\"]")
                .putLong("notify.last_id", 99L)
                .commit()

            val prefs = Prefs(isolated)
            assertEquals("旧版明文读取应返回原文", "legacy-token", prefs.token)
            val migrated = testPrefs.getString("auth.token", null)
            assertNotNull(migrated)
            assertTrue("迁移后必须落盘 enc:v1 密文", migrated!!.startsWith("enc:v1:"))
            assertFalse("迁移后不得残留明文", migrated.contains("legacy-token"))
            assertEquals("迁移后重读仍正确", "legacy-token", prefs.token)
            assertEquals("instrumented", prefs.readUser(testJson)?.username)

            // 新会话写入同样是密文 + 用户快照
            val newUser = user.copy(displayName = "新会话")
            assertTrue("新会话保存必须落盘成功", prefs.saveSession("new-token-value", newUser, testJson))
            val stored = testPrefs.getString("auth.token", null)
            assertNotNull(stored)
            assertTrue(stored!!.startsWith("enc:v1:"))
            assertFalse(stored.contains("new-token-value"))
            assertEquals("new-token-value", prefs.token)
            assertEquals("新会话", prefs.readUser(testJson)?.displayName)

            // 篡改真实密文：永久失败应返回 null 并完整清理会话
            val bytes = Base64.decode(stored.removePrefix("enc:v1:"), Base64.NO_WRAP)
            bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0x01).toByte()
            val tampered = "enc:v1:" + Base64.encodeToString(bytes, Base64.NO_WRAP)
            testPrefs.edit().putString("auth.token", tampered).commit()
            assertNull("篡改密文解不出明文", prefs.token)
            assertNull("失效 token 必须清理", testPrefs.getString("auth.token", null))
            assertNull("会话 user 必须清理", testPrefs.getString("auth.user", null))
            assertNull("搜索历史必须清理", testPrefs.getString("search.history", null))
            assertFalse("通知基线必须清理", testPrefs.contains("notify.last_id"))

            // 清理后可重新登录并正常清理
            assertTrue("清理后重新保存必须落盘成功", prefs.saveSession("token-after-clear", newUser, testJson))
            assertEquals("token-after-clear", prefs.token)
            prefs.clearSession()
            assertNull(testPrefs.getString("auth.token", null))
            assertNull(prefs.token)
        } finally {
            testPrefs.edit().clear().commit()
        }
    }

}
