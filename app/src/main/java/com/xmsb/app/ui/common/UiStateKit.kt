package com.xmsb.app.ui.common

import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.model.JobViewStates
import com.xmsb.app.data.model.RecoveryClass
import com.xmsb.app.data.model.deriveJobViewState
import com.xmsb.app.data.model.recoveryClassOf
import com.xmsb.app.data.model.safeUserText

/** 统一的界面状态分类：加载 / 空 / 内容 / 部分可用 / 旧数据 / 失败 / 离线 / 无权限 / 会话失效 + 作业全态。 */
enum class UiPhase {
    LOADING, EMPTY, CONTENT, PARTIAL, ERROR, OFFLINE, FORBIDDEN, SESSION_EXPIRED,
    STALE, QUEUED, RUNNING, PAUSED, SUCCEEDED, FAILED,
}

/** 跨页面一致的状态文案（纯 Kotlin，可 JVM 单测）。 */
data class UiPresentation(
    val phase: UiPhase,
    val title: String,
    val description: String = "",
    val retryLabel: String? = null,
    val retryAfterText: String? = null,
    val staleNote: String? = null,
    val announcement: String = "",
)

/** 统一错误/离线/过期/重试文案；不暴露后端堆栈或内部错误分类。 */
object UiCopy {
    /** 只取 user-safe 文案：疑似内部/provider/SQL/堆栈内容一律回退到分类对应文案。 */
    fun userSafeMessage(error: Throwable?, fallback: String): String {
        val safeRaw = safeUserText(error?.message, "")
        if (safeRaw.isNotEmpty()) return safeRaw
        val api = error as? ApiException
        if (api == null) return fallback
        return when (recoveryClassOf(api)) {
            RecoveryClass.REAUTH -> "登录状态已失效，请重新登录"
            RecoveryClass.PERMISSION -> "当前账号无权限执行该操作"
            RecoveryClass.NOT_FOUND -> "内容不存在或已下线"
            RecoveryClass.CONFLICT -> "状态已变化，请刷新后重试"
            RecoveryClass.VALIDATION -> "请求参数有误，请检查后重试"
            RecoveryClass.RETRY_WAIT -> "服务暂时繁忙，请稍后重试"
            RecoveryClass.RETRY_LATER -> if (isOffline(error)) fallback else "服务暂时不可用，请稍后重试"
            RecoveryClass.NONE -> fallback
        }
    }

    /** recovery_class 对应的用户下一步（与 Web/Android 一致，不暴露内部错误分类）。 */
    fun recoveryAction(error: Throwable?): String {
        val api = error as? ApiException ?: return ""
        return when (recoveryClassOf(api)) {
            RecoveryClass.REAUTH -> "请重新登录"
            RecoveryClass.PERMISSION -> "请联系管理员或返回上一页"
            RecoveryClass.NOT_FOUND -> "内容不存在或已下线，请返回列表"
            RecoveryClass.CONFLICT -> "状态已变化，请刷新后重试"
            RecoveryClass.VALIDATION -> "请检查输入或批量上限后重新提交"
            RecoveryClass.RETRY_WAIT -> "服务暂时繁忙，请稍后重试"
            RecoveryClass.RETRY_LATER -> "已保留当前内容，可稍后手动重试"
            RecoveryClass.NONE -> ""
        }
    }

    fun errorText(error: Throwable?, fallback: String): String {
        val raw = userSafeMessage(error, fallback)
        val retryAfter = (error as? ApiException)?.retryAfterSeconds
        return if (retryAfter != null && retryAfter > 0 && !raw.contains("秒")) {
            "$raw（约 ${retryAfter} 秒后可重试）"
        } else {
            raw
        }
    }

    fun isOffline(error: Throwable?): Boolean =
        error is ApiException && error.code == BizCode.NETWORK_ERROR

    fun isForbidden(error: Throwable?): Boolean =
        error is ApiException && (error.httpStatus == 403 || error.code == BizCode.FORBIDDEN)

    fun isSessionExpired(error: Throwable?): Boolean =
        error is ApiException && (error.httpStatus == 401 || error.code == BizCode.UNAUTHORIZED)

    /** 把 Throwable 结构化分类，供 ViewModel 保存后页面仍能渲染权限/会话/离线态。 */
    fun phaseOf(error: Throwable?): UiPhase? = when {
        error == null -> null
        isSessionExpired(error) -> UiPhase.SESSION_EXPIRED
        isForbidden(error) -> UiPhase.FORBIDDEN
        isOffline(error) -> UiPhase.OFFLINE
        else -> UiPhase.ERROR
    }

    /** 兼容既有只保存字符串错误的调用方：按用户可见文案回退识别 401/403/离线。 */
    fun phaseOfMessage(message: String?): UiPhase? {
        val m = message?.trim().orEmpty()
        if (m.isEmpty()) return null
        return when {
            m.contains("登录状态已失效") || m.contains("重新登录") ||
                m.contains("未登录") || m.contains("登录失效") -> UiPhase.SESSION_EXPIRED
            m.contains("无权限") || m.contains("无管理权限") ||
                m.contains("权限不足") || m.contains("需要管理员") -> UiPhase.FORBIDDEN
            m.contains("网络连接失败") || m.contains("请检查网络") ||
                m.contains("网络不可用") || m.contains("连接中断") -> UiPhase.OFFLINE
            else -> UiPhase.ERROR
        }
    }

    /** 保留旧内容时明确标出旧数据与上次成功更新时间。 */
    fun staleText(updatedAt: String?, prefix: String = "更新失败，当前显示上次结果"): String =
        if (updatedAt.isNullOrBlank()) "$prefix（旧数据）" else "$prefix（旧数据，更新于 $updatedAt）"

    fun retryAfterText(seconds: Long?): String? =
        if (seconds != null && seconds > 0) "约 ${seconds} 秒后可重试" else null

    fun retryLabel(error: Throwable?): String = when {
        isOffline(error) -> "重试"
        isForbidden(error) -> "返回"
        isSessionExpired(error) -> "重新登录"
        else -> "重试"
    }

    fun retryLabel(phase: UiPhase?): String = when (phase) {
        UiPhase.FORBIDDEN -> "返回"
        UiPhase.SESSION_EXPIRED -> "重新登录"
        else -> "重试"
    }

    /** 把加载/空/错误/离线/旧数据统一成一份界面表现。 */
    fun present(
        loading: Boolean,
        hasContent: Boolean,
        error: Throwable?,
        errorMessage: String? = null,
        emptyTitle: String = "暂无内容",
        emptyDescription: String = "",
        updatedAt: String? = null,
        partial: Boolean = false,
        errorPhase: UiPhase? = null,
        /** 显式标记「当前显示旧数据」；默认 false 保持既有 PARTIAL 兼容行为。 */
        stale: Boolean = false,
    ): UiPresentation {
        val message = errorMessage?.takeIf { it.isNotBlank() }
            ?: error?.let { errorText(it, "加载失败，请稍后重试") }
        if (loading && !hasContent) {
            return UiPresentation(UiPhase.LOADING, "加载中…", "", announcement = "正在加载")
        }
        if (error != null || message != null) {
            val classified = errorPhase ?: phaseOf(error) ?: phaseOfMessage(message)
            val phase = when {
                classified == UiPhase.SESSION_EXPIRED -> UiPhase.SESSION_EXPIRED
                classified == UiPhase.FORBIDDEN -> UiPhase.FORBIDDEN
                hasContent -> if (stale) UiPhase.STALE else UiPhase.PARTIAL
                partial -> UiPhase.PARTIAL
                classified == UiPhase.OFFLINE -> UiPhase.OFFLINE
                else -> UiPhase.ERROR
            }
            val title = when (phase) {
                UiPhase.SESSION_EXPIRED -> "登录状态已失效"
                UiPhase.FORBIDDEN -> "当前账号无权限"
                UiPhase.OFFLINE -> "网络不可用"
                UiPhase.PARTIAL -> "部分内容加载失败"
                UiPhase.STALE -> "当前显示上次结果"
                else -> "加载失败"
            }
            val desc = when (phase) {
                UiPhase.SESSION_EXPIRED -> "请重新登录后再试"
                UiPhase.FORBIDDEN -> "请联系管理员或返回上一页"
                UiPhase.OFFLINE -> "请检查网络连接后重试"
                UiPhase.STALE -> staleText(updatedAt)
                else -> message ?: "请稍后重试"
            }
            val after = retryAfterText((error as? ApiException)?.retryAfterSeconds)
            return UiPresentation(
                phase = phase,
                title = title,
                description = if (after != null && !desc.contains("秒")) "$desc（$after）" else desc,
                retryLabel = retryLabel(if (phase == UiPhase.PARTIAL) classified else phase),
                retryAfterText = after,
                staleNote = if (hasContent) staleText(updatedAt) else null,
                announcement = "$title，${if (hasContent) staleText(updatedAt) else desc}",
            )
        }
        if (!hasContent) {
            return UiPresentation(
                phase = UiPhase.EMPTY,
                title = emptyTitle,
                description = emptyDescription,
                announcement = if (emptyDescription.isNotBlank()) "$emptyTitle，$emptyDescription" else emptyTitle,
            )
        }
        return UiPresentation(
            phase = if (partial) UiPhase.PARTIAL else UiPhase.CONTENT,
            title = "",
            staleNote = if (updatedAt != null) null else null,
        )
    }

    /** 作业 view_state（Web/Android 共用派生语义）到统一 UiPhase；未识别状态归 ERROR。 */
    fun jobPhase(viewState: String?): UiPhase = when (viewState?.trim()?.lowercase()) {
        JobViewStates.QUEUED -> UiPhase.QUEUED
        JobViewStates.RUNNING -> UiPhase.RUNNING
        JobViewStates.PAUSED -> UiPhase.PAUSED
        JobViewStates.SUCCEEDED -> UiPhase.SUCCEEDED
        JobViewStates.PARTIAL, JobViewStates.DEGRADED -> UiPhase.PARTIAL
        JobViewStates.FAILED, JobViewStates.CANCELLED -> UiPhase.FAILED
        else -> UiPhase.ERROR
    }

    fun jobPhase(job: JobInfo?): UiPhase = jobPhase(deriveJobViewState(job))

    /** 作业状态的统一用户文案；停止本地轮询不产生 cancelled。 */
    fun jobPresentation(job: JobInfo?): UiPresentation {
        val viewState = deriveJobViewState(job)
        val phase = jobPhase(viewState)
        val title = when (viewState) {
            JobViewStates.QUEUED -> "排队中"
            JobViewStates.RUNNING -> "执行中"
            JobViewStates.PAUSED -> "已暂停"
            JobViewStates.SUCCEEDED -> "已完成"
            JobViewStates.PARTIAL -> "部分完成"
            JobViewStates.DEGRADED -> "已降级完成"
            JobViewStates.FAILED -> "执行失败"
            JobViewStates.CANCELLED -> "已取消"
            else -> "状态未知"
        }
        val desc = when (viewState) {
            JobViewStates.QUEUED -> "作业已提交，等待执行"
            JobViewStates.RUNNING -> "作业正在执行，可稍后刷新查看"
            JobViewStates.PAUSED -> "作业已暂停，可等待自动重试或手动恢复"
            JobViewStates.SUCCEEDED -> "作业已完成"
            JobViewStates.PARTIAL -> "部分目标失败，请查看错误与进度"
            JobViewStates.DEGRADED -> "已降级完成：部分阶段使用降级产出或待补算"
            JobViewStates.FAILED -> "作业执行失败，可查看错误后重试"
            JobViewStates.CANCELLED -> "作业已取消"
            else -> "暂无法确认作业状态，请刷新重试"
        }
        return UiPresentation(phase = phase, title = title, description = desc, announcement = "$title，$desc")
    }
}

/** 轻量无障碍播报去重器：相同文案不重复打断 TalkBack。 */
class UiAnnouncer {
    private var last: String = ""

    /** 返回本次是否需要播报（测试可断言状态变更只播报一次）。 */
    fun shouldAnnounce(message: String?): Boolean {
        val text = message?.trim().orEmpty()
        if (text.isEmpty() || text == last) return false
        last = text
        return true
    }

    fun reset() { last = "" }
}
