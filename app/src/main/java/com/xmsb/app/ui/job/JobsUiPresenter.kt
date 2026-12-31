package com.xmsb.app.ui.job

import com.xmsb.app.data.job.JobPollingPolicy
import com.xmsb.app.data.model.JobInfo

/** 手动恢复按钮的纯 UI 呈现（Activity 绑定 + JVM 可测）。 */
data class ResumeButtonUi(
    val visible: Boolean,
    val enabled: Boolean,
    val text: String,
    val contentDescription: String,
)

/** 作业页面的纯呈现映射：错误/原因/提示/列表项文案不直接透出内部字段。 */
object JobsUiPresenter {
    fun resumeButton(state: JobsViewModel.UiState): ResumeButtonUi {
        val visible = state.showResume
        val enabled = visible && state.canResume && !state.resuming
        val text = if (state.resuming) "恢复中…" else "恢复作业"
        val description = when {
            state.resuming -> "正在提交恢复请求"
            !state.canResume -> "恢复作业当前不可用，请联系管理员"
            else -> "手动恢复该作业并继续查询状态"
        }
        return ResumeButtonUi(visible = visible, enabled = enabled, text = text, contentDescription = description)
    }

    fun errorText(state: JobsViewModel.UiState): String {
        val parts = mutableListOf<String>()
        state.jobError?.takeIf { it.isNotBlank() }?.let { parts += it }
        state.errorCategoryLabel?.takeIf { it.isNotBlank() }?.let { parts += "原因：${it}" }
        state.pollError?.takeIf { it.isNotBlank() }?.let { parts += it }
        state.resumeError?.takeIf { it.isNotBlank() }?.let { parts += it }
        return parts.distinct().joinToString(" · ")
    }

    fun hintText(state: JobsViewModel.UiState): String =
        listOf(state.hintText, state.resumeNotice)
            .filter { it.isNotBlank() }
            .joinToString("；")

    fun itemStatus(job: JobInfo): String = JobPollingPolicy.statusLabel(job)

    fun itemMeta(job: JobInfo): String {
        val parts = mutableListOf<String>()
        if (job.partial) parts += "部分完成"
        if (job.degraded) parts += "已降级"
        JobPollingPolicy.errorCategoryLabel(job.errorCategory)?.let { parts += "原因：${it}" }
        val wait = job.retryAfterSeconds
        if (wait != null && wait > 0) parts += "等待重试 $wait 秒"
        return parts.joinToString(" · ")
    }
}
