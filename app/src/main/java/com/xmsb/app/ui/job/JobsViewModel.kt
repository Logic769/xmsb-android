package com.xmsb.app.ui.job

import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.xmsb.app.AppContainer
import com.xmsb.app.data.job.JobPhase
import com.xmsb.app.data.job.JobPollingPolicy
import com.xmsb.app.data.job.JobPollingRunner
import com.xmsb.app.data.job.JobPollingSession
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.model.JobViewStates
import com.xmsb.app.data.model.deriveJobViewState
import com.xmsb.app.data.model.safeUserText
import com.xmsb.app.data.repo.JobRepository
import com.xmsb.app.ui.common.UiCopy
import com.xmsb.app.ui.common.UiPhase
import kotlinx.serialization.json.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 作业状态页 VM（对齐 Web /jobs 最小只读视图语义）：
 * - 列表来自 GET /v1/jobs（不自动重试，失败可手动刷新）；支持输入任意作业 ID 查看；
 * - 当前作业由 JobPollingSession + JobPollingRunner 驱动：1s→15s、服务端 retry_after、5 次失败/30 分钟转手动；
 * - 展示 queued/running/succeeded/partial/failed/cancelled、progress/attempts/retry-after/error/partial/degraded；
 * - 手动刷新/停止刷新；停止只保留 jobId 与最后状态，不伪造 cancelled 或成功；
 * - 生命周期由 Activity 的 repeatOnLifecycle(STARTED) 调用 onForeground/onBackground；后台暂停/取消在途，回前台立即补拉。
 */
class JobsViewModel(
    private val repo: JobRepository,
    private val session: JobPollingSession = JobPollingSession(),
    private val runner: JobPollingRunner = JobPollingRunner(session, { id -> repo.get(id) }),
    private val scopeProvider: (() -> CoroutineScope)? = null,
    private val savedState: SavedStateHandle? = null,
    private val idempotencyKeyFactory: () -> String = { UUID.randomUUID().toString() },
) : ViewModel() {

    private fun scope(): CoroutineScope = scopeProvider?.invoke() ?: viewModelScope

    data class UiState(
        val jobs: List<JobInfo> = emptyList(),
        val listLoading: Boolean = false,
        val listError: String? = null,
        val selectedJobId: String? = null,
        val job: JobInfo? = null,
        val phase: JobPhase = JobPhase.IDLE,
        val stopReason: String = "",
        val inFlight: Boolean = false,
        val consecutiveFailures: Int = 0,
        val statusLabel: String = "请选择或输入作业 ID",
        val progressPercent: Int = 0,
        val progressText: String = "",
        val attemptsText: String = "",
        val retryText: String = "",
        /** 已过滤的 user-safe 错误文案；不透出 provider/SQL/堆栈/内部 URL。 */
        val jobError: String? = null,
        val pollError: String? = null,
        /** 内部错误分类（保留用于逻辑/测试；页面展示请用 errorCategoryLabel）。 */
        val errorCategory: String? = null,
        /** errorCategory 的用户安全标签（未知分类显示通用“作业执行异常”）。 */
        val errorCategoryLabel: String? = null,
        val viewState: String = "",
        val pausedWarning: String = "",
        val partialWarning: String = "",
        val degradedWarning: String = "",
        val hintText: String = "",
        val canStop: Boolean = false,
        val canRefresh: Boolean = false,
        val terminal: Boolean = false,
        /** 暂停且 next_action=manual_resume 或 resume_available=true：显示手动恢复入口。 */
        val showResume: Boolean = false,
        /** 可点击恢复（resume_available!=false 且当前无在途恢复请求）。 */
        val canResume: Boolean = false,
        val resuming: Boolean = false,
        val resumeError: String? = null,
        val resumeNotice: String = "",
        // 提交作业（POST /v1/jobs：202 仅代表已接收，随后接入现有轮询，绝不当作完成）
        val submitting: Boolean = false,
        val submitError: String? = null,
        val submitErrorPhase: UiPhase? = null,
        /** 上次提交的输入（失败/重试保留，不因失败清空）。 */
        val submitPayload: JsonObject? = null,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var listJob: Job? = null
    private var listSeq = 0
    private var submitJob: Job? = null
    private var submitSeq = 0
    private var pendingSubmitPayload: JsonObject? = null
    private var pendingSubmitKey: String? = null
    /** 生命周期前后台状态：后台收到提交成功只保存新作业，不启动轮询，回到前台再继续。 */
    private var inBackground: Boolean = false

    init {
        runner.onUpdate = { publish() }
        restoreSelectedJob()
    }

    /** 进程死亡/重建后恢复 selectedJobId 与轮询意图；停止轮询恢复后不再自动发请求。 */
    private fun restoreSelectedJob() {
        val id = savedState?.get<String>(KEY_SELECTED_JOB_ID)?.trim().orEmpty()
        if (id.isEmpty()) return
        val wantPolling = savedState?.get<Boolean>(KEY_POLLING_INTENT) ?: true
        _state.update {
            it.copy(selectedJobId = id, resuming = false, resumeError = null, resumeNotice = "")
        }
        if (wantPolling) {
            runner.selectJob(scope(), id)
        } else {
            runner.restoreManual(id)
            publish()
        }
    }

    private fun persistSelection() {
        val s = savedState ?: return
        s[KEY_SELECTED_JOB_ID] = _state.value.selectedJobId.orEmpty()
    }

    private fun persistPollingIntent(intent: Boolean) {
        savedState?.set(KEY_POLLING_INTENT, intent)
    }

    /** 拉取作业列表（管理员/operator 视角）；失败显示列表错误，可点刷新重试 */
    fun loadJobs(force: Boolean = false) {
        // 单飞：在途时重复点击不叠加请求；force 才取消旧请求并换代（用于显式刷新/测试迟到响应）
        if (!force && listJob?.isActive == true) return
        if (force) listJob?.cancel()
        val seq = ++listSeq
        _state.update { it.copy(listLoading = true, listError = null) }
        listJob = scope().launch {
            val result = repo.list(limit = 20)
            if (seq != listSeq || !isActive) return@launch
            result.fold(
                onSuccess = { jobs ->
                    _state.update { it.copy(jobs = jobs, listLoading = false, listError = null) }
                },
                onFailure = { e ->
                    _state.update {
                        it.copy(
                            listLoading = false,
                            listError = UiCopy.errorText(e, "作业列表加载失败"),
                        )
                    }
                },
            )
        }
    }

    /**
     * 提交异步作业（POST /v1/jobs）：
     * - 单飞：提交在途时重复点击/重复调用忽略（按钮由 submitting 锁）；
     * - 幂等：同一 payload 重试复用同一个 Idempotency-Key（503/429/超时/网络失败保留 key），
     *   明确 4xx（除 408/429）后换新 key，避免重复创建或一直撞冲突；
     * - 202 返回的 queued 只作为服务端已接收：先写入 selectedJobId/列表，再交现有轮询追踪到终态；
     * - 失败保留 submitPayload 与用户输入，可重试；不伪造成功/取消。
     */
    fun submitJob(payload: JsonObject) {
        if (_state.value.submitting || submitJob?.isActive == true) return
        val key = if (payload == pendingSubmitPayload && !pendingSubmitKey.isNullOrBlank()) {
            pendingSubmitKey!!
        } else {
            idempotencyKeyFactory().also {
                pendingSubmitPayload = payload
                pendingSubmitKey = it
            }
        }
        val seq = ++submitSeq
        _state.update {
            it.copy(
                submitting = true,
                submitError = null,
                submitErrorPhase = null,
                submitPayload = payload,
            )
        }
        submitJob = scope().launch {
            val result = repo.submit(payload, key)
            if (seq != submitSeq) return@launch
            result.fold(
                onSuccess = { job ->
                    val id = job.id.trim()
                    if (id.isEmpty()) {
                        _state.update {
                            it.copy(
                                submitting = false,
                                submitError = "服务端未返回作业 ID，请重试",
                                submitErrorPhase = UiPhase.ERROR,
                            )
                        }
                        return@fold
                    }
                    pendingSubmitKey = null
                    pendingSubmitPayload = null
                    _state.update { old ->
                        old.copy(
                            submitting = false,
                            submitError = null,
                            submitErrorPhase = null,
                            selectedJobId = id,
                            jobs = listOf(job) + old.jobs.filterNot { it.id == id },
                            // 切换到新作业：丢弃旧作业的恢复状态，避免错误/提示串到新作业
                            resuming = false,
                            resumeError = null,
                            resumeNotice = "",
                        )
                    }
                    persistSelection()
                    persistPollingIntent(true)
                    if (inBackground) {
                        // 后台：只保存新作业与暂停态轮询意图，不启动轮询（startWithJob 固定 hidden=false）
                        session.start(job, hidden = true)
                    } else {
                        runner.startWithJob(scope(), job)
                    }
                    publish()
                },
                onFailure = { e ->
                    val api = e as? ApiException
                    val status = api?.httpStatus
                    // 客户端/权限/参数错误后更换幂等键；超时/429/5xx/网络错误保留同 key 以便安全重试
                    val clientRejected = status != null && status in 400..499 && status != 408 && status != 429
                    if (clientRejected) {
                        pendingSubmitKey = null
                        pendingSubmitPayload = null
                    }
                    _state.update {
                        it.copy(
                            submitting = false,
                            submitError = UiCopy.errorText(e, "提交作业失败，请稍后重试"),
                            submitErrorPhase = UiCopy.phaseOf(e) ?: UiPhase.ERROR,
                            submitPayload = payload,
                        )
                    }
                },
            )
        }
    }

    /** 重试上次失败的提交：沿用保留的 payload 与（可复用时的）幂等键。 */
    fun retrySubmit() {
        val st = _state.value
        // 只有上次提交失败才允许重试；成功后的输入仅保留展示，不再触发二次创建请求
        if (st.submitting || st.submitError == null) return
        val payload = st.submitPayload ?: return
        submitJob(payload)
    }

    /** 选择某个作业开始轮询（若同一个作业已在轮询中则忽略重复点击） */
    fun selectJob(jobId: String) {
        val id = jobId.trim()
        if (id.isEmpty()) return
        if (_state.value.selectedJobId == id && session.jobId == id &&
            session.phase != JobPhase.STOPPED && session.phase != JobPhase.MANUAL
        ) {
            return
        }
        _state.update {
            it.copy(
                selectedJobId = id,
                resuming = false,
                resumeError = null,
                resumeNotice = "",
            )
        }
        persistSelection()
        persistPollingIntent(true)
        runner.selectJob(scope(), id)
        publish()
    }

    /** 暂停/冷却中的作业是否显示手动恢复入口（next_action=manual_resume 或 resume_available=true）。 */
    private fun resumeEligible(job: JobInfo?): Boolean {
        if (job == null || deriveJobViewState(job) != JobViewStates.PAUSED) return false
        val recovery = job.recovery ?: return false
        return recovery.nextAction?.trim()?.lowercase() == "manual_resume" || recovery.resumeAvailable == true
    }

    private fun resumeAllowed(job: JobInfo?): Boolean =
        resumeEligible(job) && job?.recovery?.resumeAvailable != false

    /**
     * 手动恢复暂停作业（POST /v1/jobs/{id}/resume）：
     * - 仅 paused 且 next_action=manual_resume 或 resume_available=true 可触发；在途防重复（resuming）；
     * - 成功：持久化轮询意图、以服务端返回 JobInfo 继续轮询（不伪造 cancelled/成功）；
     * - 403 无权限提示联系管理员；409 不可恢复/冲突时刷新对账；401/404/其他错误 user-safe 提示；
     * - 失败不自动重试，不修改本地 job.status 伪造服务端状态。
     */
    fun resumeJob() {
        val st = _state.value
        if (st.resuming || !st.canResume) return
        val job = st.job ?: return
        val id = job.id.ifBlank { st.selectedJobId.orEmpty() }.trim()
        if (id.isEmpty()) return
        _state.update {
            it.copy(resuming = true, canResume = false, resumeError = null, resumeNotice = "")
        }
        scope().launch {
            val result = repo.resume(id)
            val stillSelected = _state.value.selectedJobId == id || _state.value.job?.id == id
            if (!stillSelected) {
                _state.update { it.copy(resuming = false) }
                return@launch
            }
            result.fold(
                onSuccess = { resumed ->
                    if (_state.value.selectedJobId != id && _state.value.job?.id != id) {
                        _state.update { it.copy(resuming = false) }
                        return@fold
                    }
                    persistPollingIntent(true)
                    // 先用服务端返回 JobInfo 更新会话/列表，再清除 resuming，避免旧暂停态窗口
                    runner.startWithJob(scope(), resumed)
                    _state.update {
                        it.copy(
                            resuming = false,
                            resumeError = null,
                            resumeNotice = "已提交恢复请求，正在刷新作业状态…",
                        )
                    }
                    publish()
                },
                onFailure = { e ->
                    val api = e as? ApiException
                    val status = api?.httpStatus
                    val message = when {
                        status == 409 || api?.code == BizCode.JOB_NOT_RESUMABLE ->
                            "作业当前状态不可恢复，已刷新最新状态"
                        status == 403 || api?.code == BizCode.FORBIDDEN ->
                            "当前账号无权限恢复该作业，请联系管理员"
                        status == 401 || api?.code == BizCode.UNAUTHORIZED ->
                            "登录状态已失效，请重新登录"
                        status == 404 || api?.code == BizCode.JOB_NOT_FOUND || api?.code == BizCode.NOT_FOUND ->
                            "作业不存在或已过期"
                        else -> UiCopy.errorText(e, "恢复作业失败，请稍后重试")
                    }
                    _state.update { it.copy(resuming = false, resumeError = message) }
                    if (status == 409 || api?.code == BizCode.JOB_NOT_RESUMABLE) {
                        runner.refreshNow(scope())
                    }
                    publish()
                },
            )
        }
    }

    /** STARTED：恢复因后台暂停的轮询并立即补拉 */
    fun onForeground() {
        inBackground = false
        runner.onForeground(scope())
        publish()
    }

    /** STOPPED：取消协程/在途请求，暂停轮询并保留 jobId 与最后状态 */
    fun onBackground() {
        inBackground = true
        runner.onBackground()
        publish()
    }

    /** 手动立即刷新：重新计时并请求一次；在途时不叠加 */
    fun refreshNow() {
        if (_state.value.selectedJobId != null) persistPollingIntent(true)
        runner.refreshNow(scope())
        publish()
    }

    /** 停止自动刷新：只改本地轮询阶段，不伪造 cancelled，不清空当前作业 */
    fun stopPolling() {
        persistPollingIntent(false)
        runner.stopPolling()
        publish()
    }

    /** 释放（Activity finish 时可选调用；ViewModel onCleared 也会调用） */
    fun disposePolling() {
        persistPollingIntent(false)
        runner.dispose()
        publish()
    }

    override fun onCleared() {
        submitJob?.cancel()
        submitJob = null
        runner.cancel()
        super.onCleared()
    }

    private fun publish() {
        val job = session.job
        val phase = session.phase
        val stopReason = session.stopReason
        val progress = job?.progress
        val attempts = job?.attempts
        val partial = JobPollingPolicy.isPartial(job)
        val degraded = JobPollingPolicy.isDegraded(job)
        val terminal = JobPollingPolicy.isTerminal(job)
        val viewState = deriveJobViewState(job)
        val paused = viewState == JobViewStates.PAUSED
        val showResume = resumeEligible(job)
        val jobErrorSafe = job?.error?.takeIf { it.isNotBlank() }?.let {
            safeUserText(it, "作业执行失败，请稍后重试")
        }
        val pollErrorSafe = session.error?.takeIf { it.isNotBlank() }?.let {
            safeUserText(it, "作业状态刷新失败")
        }
        _state.update { old ->
            // 详情/轮询结果合并回列表同一作业，避免列表停留在旧状态
            val mergedJobs = if (job != null && job.id.isNotBlank()) {
                old.jobs.map { item -> if (item.id == job.id) job else item }
            } else {
                old.jobs
            }
            old.copy(
                jobs = mergedJobs,
                job = job,
                phase = phase,
                stopReason = stopReason,
                inFlight = session.inFlight,
                consecutiveFailures = session.consecutiveFailures,
                statusLabel = buildStatusLabel(old.selectedJobId, job, phase, stopReason),
                progressPercent = progress?.percent ?: 0,
                progressText = progress?.let {
                    "成功 ${it.succeeded} / 运行 ${it.running} / 排队 ${it.queued} / 重试 ${it.retryable} / 失败 ${it.failed} / 跳过 ${it.skipped}（共 ${it.total}）"
                } ?: "",
                attemptsText = buildAttemptsText(attempts),
                retryText = buildRetryText(job, phase, stopReason),
                jobError = jobErrorSafe,
                pollError = pollErrorSafe,
                errorCategory = job?.errorCategory,
                errorCategoryLabel = JobPollingPolicy.errorCategoryLabel(job?.errorCategory),
                viewState = viewState,
                pausedWarning = if (paused) {
                    buildString {
                        append("作业已暂停")
                        job?.let { append("（${JobPollingPolicy.pauseReason(it)}）") }
                        val reason = JobPollingPolicy.recoveryNotice(job)
                        if (reason.isNotBlank()) append("：$reason")
                    }
                } else {
                    ""
                },
                partialWarning = if (partial) {
                    if (progress != null) {
                        "部分完成（成功 ${progress.succeeded} / 失败 ${progress.failed}）：部分目标失败，请查看错误与进度。"
                    } else {
                        "部分完成：部分目标失败，请查看错误与进度。"
                    }
                } else {
                    ""
                },
                degradedWarning = if (degraded) "已降级完成（功能受限）：部分阶段使用规则/本地降级产出或待补算。" else "",
                hintText = buildHint(phase, stopReason),
                canStop = phase == JobPhase.POLLING,
                canRefresh = old.selectedJobId != null &&
                    !(phase == JobPhase.STOPPED && stopReason in setOf("terminal", "not-found", "disposed")),
                terminal = terminal,
                showResume = showResume,
                canResume = resumeAllowed(job) && !old.resuming,
                resuming = old.resuming,
            )
        }
    }

    private fun buildStatusLabel(
        selectedId: String?,
        job: JobInfo?,
        phase: JobPhase,
        stopReason: String,
    ): String {
        if (job != null) return JobPollingPolicy.statusLabel(job)
        return when {
            phase == JobPhase.STOPPED && stopReason == "not-found" -> "作业不存在或已过期"
            phase == JobPhase.STOPPED && stopReason == "forbidden" -> "当前账号无权查看该作业"
            phase == JobPhase.STOPPED && stopReason == "unauthorized" -> "登录状态已失效"
            phase == JobPhase.MANUAL && stopReason == "user" -> "已停止自动刷新（服务端任务状态未变）"
            phase == JobPhase.MANUAL -> "轮询已暂停，可点击「立即刷新」继续查询"
            selectedId == null -> "请选择或输入作业 ID"
            else -> "加载中…"
        }
    }

    private fun buildAttemptsText(attempts: com.xmsb.app.data.model.JobAttempts?): String {
        if (attempts == null) return ""
        val parts = mutableListOf<String>()
        attempts.providerAttempts?.let { parts.add("模型尝试 $it 次") }
        attempts.totalRetries?.let { parts.add("重试 $it 次") }
        attempts.budgetDeferrals?.let { parts.add("预算延迟 $it 次") }
        attempts.maxAttempts?.let { parts.add("最大尝试 $it") }
        return parts.joinToString("，")
    }

    private fun buildRetryText(job: JobInfo?, phase: JobPhase, stopReason: String): String {
        if (phase == JobPhase.MANUAL) {
            return when (stopReason) {
                "network" -> "连接中断，已保留任务 ID，可点击「立即刷新」手动重试。"
                "timeout" -> "任务仍在后台运行，稍后回来看；可点击「立即刷新」继续查询。"
                "user" -> "已停止自动刷新，保留任务 ID；可点击「立即刷新」继续查询。"
                else -> ""
            }
        }
        if (job != null) {
            val viewState = deriveJobViewState(job)
            if (viewState == JobViewStates.PAUSED) {
                val label = JobPollingPolicy.pausedLabel(job)
                val waitSeconds = job.recovery?.retryAfterSeconds ?: job.retryAfterSeconds
                val waitPart = if (waitSeconds != null && waitSeconds > 0) "（约 $waitSeconds 秒）" else ""
                val notice = JobPollingPolicy.recoveryNotice(job)
                return if (notice.isNotBlank()) "$label；$notice$waitPart" else "$label$waitPart"
            }
            if (job.status == "queued") {
                val until = JobPollingPolicy.retryUntilMs(job)
                if (until != null) {
                    val waitSeconds = JobPollingPolicy.retryWaitMsOf(job)?.let { (it + 999) / 1000 }
                    val suffix = if (waitSeconds != null) "（约 ${waitSeconds} 秒）" else ""
                    return "排队等待重试，预计 ${JobPollingPolicy.formatClock(until)} 后可继续$suffix"
                }
            }
        }
        return ""
    }

    private fun buildHint(phase: JobPhase, stopReason: String): String = when (phase) {
        JobPhase.PAUSED -> "应用在后台，轮询已暂停；回到前台会立即补拉。"
        JobPhase.STOPPED -> when (stopReason) {
            "terminal" -> "作业已结束，停止轮询。"
            "not-found" -> "作业不存在或已过期（已停止轮询）。"
            "forbidden" -> "当前账号无权限查看该作业（已停止轮询）。"
            "unauthorized" -> "登录状态已失效（已停止轮询）。"
            "disposed" -> "页面已释放，停止轮询。"
            else -> ""
        }
        else -> ""
    }

    companion object {
        private const val KEY_SELECTED_JOB_ID = "jobs_selected_job_id"
        private const val KEY_POLLING_INTENT = "jobs_polling_intent"

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { JobsViewModel(container.jobRepository, savedState = createSavedStateHandle()) }
        }
    }
}
