package com.xmsb.app.ui.common

import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP8：统一 Loading/Empty/Error/Partial/Offline 状态、retry-after、旧数据更新时间与无障碍播报去重。 */
class UiStateKitTest {

    @Test
    fun loadingEmptyContentPhases() {
        assertEquals(UiPhase.LOADING, UiCopy.present(true, false, null).phase)
        assertEquals(UiPhase.EMPTY, UiCopy.present(false, false, null, emptyTitle = "暂无内容").phase)
        val content = UiCopy.present(false, true, null)
        assertEquals(UiPhase.CONTENT, content.phase)
        assertEquals(UiPhase.PARTIAL, UiCopy.present(false, true, null, partial = true).phase)
    }

    @Test
    fun offlineError_isDistinctWithRetryCta_andStaleUpdatedAt() {
        val offline = ApiException(BizCode.NETWORK_ERROR, "网络连接失败，请检查网络后重试")
        assertTrue(UiCopy.isOffline(offline))
        val p = UiCopy.present(false, false, offline)
        assertEquals(UiPhase.OFFLINE, p.phase)
        assertEquals("网络不可用", p.title)
        assertTrue(p.description.contains("检查网络"))
        assertEquals("重试", p.retryLabel)
        assertTrue(p.announcement.contains("网络不可用"))

        // 保留旧内容时明确标旧数据并保留上次成功更新时间
        val stale = UiCopy.present(false, true, offline, updatedAt = "12:30")
        assertEquals(UiPhase.PARTIAL, stale.phase)
        assertNotNull(stale.staleNote)
        assertTrue(stale.staleNote!!.contains("旧数据"))
        assertTrue(stale.staleNote!!.contains("更新于 12:30"))
        assertTrue(UiCopy.staleText(null).contains("旧数据"))
    }

    @Test
    fun retryAfter_isUserFacingAndNeverLeaksTechnicalWall() {
        val limited = ApiException(
            code = BizCode.TOO_MANY_REQUESTS,
            message = "请求过于频繁",
            httpStatus = 429,
            retryAfterSeconds = 12,
        )
        val msg = UiCopy.errorText(limited, "失败")
        assertTrue(msg, msg.contains("约 12 秒后可重试"))
        assertEquals("约 12 秒后可重试", UiCopy.retryAfterText(12))
        assertNull(UiCopy.retryAfterText(0))
        val p = UiCopy.present(false, false, limited)
        assertEquals(UiPhase.ERROR, p.phase)
        assertEquals("重试", p.retryLabel)
        assertTrue(p.description, p.description.contains("约 12 秒后可重试"))
        assertTrue(p.description, p.description.contains("请求过于频繁"))
    }

    @Test
    fun forbiddenAndSessionExpired_mapToRecoveryCtas_notBlindRetry() {
        val forbidden = ApiException(BizCode.FORBIDDEN, "无权限", httpStatus = 403)
        val p403 = UiCopy.present(false, false, forbidden)
        assertEquals(UiPhase.FORBIDDEN, p403.phase)
        assertEquals("当前账号无权限", p403.title)
        assertEquals("返回", p403.retryLabel)

        val unauthorized = ApiException(BizCode.UNAUTHORIZED, "登录失效", httpStatus = 401)
        val p401 = UiCopy.present(false, true, unauthorized)
        assertEquals(UiPhase.SESSION_EXPIRED, p401.phase)
        assertEquals("登录状态已失效", p401.title)
        assertEquals("重新登录", p401.retryLabel)
        assertTrue(p401.description.contains("重新登录"))
    }

    @Test
    fun announcer_deduplicatesSameMessage_andResets() {
        val announcer = UiAnnouncer()
        assertTrue(announcer.shouldAnnounce("加载失败"))
        assertFalse(announcer.shouldAnnounce("加载失败"))
        assertFalse(announcer.shouldAnnounce("  "))
        assertTrue(announcer.shouldAnnounce("重试中"))
        announcer.reset()
        assertTrue(announcer.shouldAnnounce("加载失败"))
    }

    @Test
    fun stringErrorMessage_pathStillClassifies401_403_offline() {
        val expired = UiCopy.present(
            loading = false,
            hasContent = false,
            error = null,
            errorMessage = "登录状态已失效，请重新登录",
        )
        assertEquals(UiPhase.SESSION_EXPIRED, expired.phase)
        assertEquals("登录状态已失效", expired.title)
        assertEquals("重新登录", expired.retryLabel)

        val forbidden = UiCopy.present(
            loading = false,
            hasContent = false,
            error = null,
            errorMessage = "无权限执行该操作",
        )
        assertEquals(UiPhase.FORBIDDEN, forbidden.phase)
        assertEquals("返回", forbidden.retryLabel)

        val offline = UiCopy.present(
            loading = false,
            hasContent = false,
            error = null,
            errorMessage = "网络连接失败，请检查网络后重试",
        )
        assertEquals(UiPhase.OFFLINE, offline.phase)
        assertEquals("网络不可用", offline.title)
        assertEquals("重试", offline.retryLabel)

        // 页面传入 ViewModel 保存的结构化 phase 时优先于文案回退，避免任意错误文案误判
        val typed = UiCopy.present(
            loading = false,
            hasContent = false,
            error = null,
            errorMessage = "服务繁忙",
            errorPhase = UiPhase.SESSION_EXPIRED,
        )
        assertEquals(UiPhase.SESSION_EXPIRED, typed.phase)
        assertEquals("重新登录", typed.retryLabel)
        assertEquals(UiPhase.SESSION_EXPIRED, UiCopy.phaseOfMessage("未登录"))
        assertEquals(UiPhase.FORBIDDEN, UiCopy.phaseOfMessage("权限不足"))
        assertEquals(UiPhase.OFFLINE, UiCopy.phaseOfMessage("网络不可用"))
        assertEquals(UiPhase.ERROR, UiCopy.phaseOfMessage("服务繁忙"))
        assertEquals(null, UiCopy.phaseOfMessage("  "))
    }
}
