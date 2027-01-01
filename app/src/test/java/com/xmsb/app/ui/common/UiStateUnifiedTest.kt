package com.xmsb.app.ui.common

import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.model.JobRecovery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** WP6：统一 UiState/错误 copy——显式 STALE、job 全态适配与 user-safe 文案。 */
class UiStateUnifiedTest {

    @Test
    fun unifiedUiPhaseCoversRequiredSemanticsAndStaleIsExplicit() {
        val names = UiPhase.values().map { it.name }.toSet()
        assertTrue(
            names.containsAll(
                setOf(
                    "LOADING", "PARTIAL", "STALE", "EMPTY", "ERROR", "SESSION_EXPIRED", "OFFLINE",
                    "QUEUED", "RUNNING", "PAUSED", "SUCCEEDED", "FAILED",
                ),
            ),
        )
        val offline = ApiException(BizCode.NETWORK_ERROR, "网络连接失败，请检查网络后重试")
        // 兼容旧行为：默认保留旧内容仍折叠为 PARTIAL
        assertEquals(UiPhase.PARTIAL, UiCopy.present(false, true, offline, updatedAt = "12:30").phase)
        // 显式旧数据语义可区分：STALE 并带旧数据更新时间
        val stale = UiCopy.present(false, true, offline, updatedAt = "12:30", stale = true)
        assertEquals(UiPhase.STALE, stale.phase)
        assertEquals("当前显示上次结果", stale.title)
        assertTrue(stale.staleNote!!.contains("旧数据"))
        assertTrue(stale.staleNote!!.contains("12:30"))
    }

    @Test
    fun jobViewStatesMapToUnifiedPhasesAndPresentation() {
        assertEquals(UiPhase.QUEUED, UiCopy.jobPhase(JobInfo(status = "queued")))
        assertEquals(UiPhase.RUNNING, UiCopy.jobPhase(JobInfo(status = "running")))
        assertEquals(
            UiPhase.PAUSED,
            UiCopy.jobPhase(
                JobInfo(
                    status = "queued",
                    errorCategory = "circuit_open",
                    recovery = JobRecovery(paused = true, nextAction = "manual_resume"),
                ),
            ),
        )
        assertEquals(UiPhase.SUCCEEDED, UiCopy.jobPhase(JobInfo(status = "succeeded")))
        assertEquals(UiPhase.PARTIAL, UiCopy.jobPhase(JobInfo(status = "succeeded", partial = true)))
        assertEquals(UiPhase.PARTIAL, UiCopy.jobPhase(JobInfo(status = "succeeded", degraded = true)))
        assertEquals(UiPhase.FAILED, UiCopy.jobPhase(JobInfo(status = "failed")))
        assertEquals(UiPhase.FAILED, UiCopy.jobPhase(JobInfo(status = "cancelled")))
        assertEquals(UiPhase.ERROR, UiCopy.jobPhase(JobInfo(status = "mystery")))
        assertEquals(UiPhase.ERROR, UiCopy.jobPhase(null as JobInfo?))

        val paused = UiCopy.jobPresentation(
            JobInfo(
                status = "queued",
                errorCategory = "budget",
                recovery = JobRecovery(paused = true),
            ),
        )
        assertEquals(UiPhase.PAUSED, paused.phase)
        assertTrue(paused.title.contains("暂停"))
        val partial = UiCopy.jobPresentation(JobInfo(status = "succeeded", partial = true))
        assertEquals(UiPhase.PARTIAL, partial.phase)
        assertTrue(partial.title.contains("部分完成"))
        assertTrue(partial.description.contains("部分目标失败"))
        val failed = UiCopy.jobPresentation(JobInfo(status = "failed"))
        assertEquals(UiPhase.FAILED, failed.phase)
        assertEquals("执行失败", failed.title)
        // 客户端停止轮询不产生 cancelled
        assertEquals(UiPhase.QUEUED, UiCopy.jobPhase(JobInfo(status = "queued")))
    }

    @Test
    fun userSafeCopyFiltersInternalDetailsForCategoryTodoLoginAdmin() {
        val raw = RuntimeException("Traceback SQLSTATE provider https://internal.secret/x")
        val safe = UiCopy.errorText(raw, "加载失败")
        assertEquals("加载失败", safe)
        for (token in listOf("Traceback", "SQLSTATE", "provider", "internal.secret")) {
            assertFalse(safe.contains(token))
        }
        val forbidden = ApiException(BizCode.FORBIDDEN, "sqlstate raw detail", httpStatus = 403)
        val text403 = UiCopy.errorText(forbidden, "兜底")
        assertEquals("当前账号无权限执行该操作", text403)
        assertEquals(UiPhase.FORBIDDEN, UiCopy.phaseOf(forbidden))
        val unauthorized = ApiException(BizCode.UNAUTHORIZED, "SQLSTATE raw detail", httpStatus = 401)
        assertEquals(UiPhase.SESSION_EXPIRED, UiCopy.phaseOf(unauthorized))
        assertEquals("登录状态已失效，请重新登录", UiCopy.errorText(unauthorized, "兜底"))
        val limited = ApiException(BizCode.TOO_MANY_REQUESTS, "请求过于频繁", httpStatus = 429, retryAfterSeconds = 9)
        assertTrue(UiCopy.errorText(limited, "兜底").contains("约 9 秒后可重试"))
    }
}
