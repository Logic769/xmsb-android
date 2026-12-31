package com.xmsb.app.data.job

import com.xmsb.app.data.model.JobInfo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext

/**
 * 作业轮询协程驱动（纯 JVM，可单测）：
 * - 单协程串行驱动 JobPollingSession：等待 `Schedule(delayMs)` → `preparePoll()` → 发起一次 GET →
 *   把结果与本请求 token 交给 `onSuccess/onFailure`；绝不并发叠加轮询请求；
 * - 每个在途请求都绑定 token；取消/后台暂停后即使底层回调迟到，旧 token 也会被状态机丢弃；
 * - 供页面层在 `repeatOnLifecycle(STARTED)` 中调用 `onForeground/onBackground`：
 *   进入后台取消协程并标记隐藏（STOPPED），回到前台恢复并立即补拉；手动停止/刷新随时取消当前协程；
 * - 不伪造 cancelled/succeeded：停止只改本地轮询阶段，不修改服务端返回的 job.status。
 */
class JobPollingRunner(
    private val session: JobPollingSession,
    private val fetch: suspend (String) -> Result<JobInfo>,
    private val sleeper: suspend (Long) -> Unit = { delay(it) },
) {
    var onUpdate: (() -> Unit)? = null

    private var pollJob: Job? = null

    fun isRunning(): Boolean = pollJob?.isActive == true

    fun cancel() {
        pollJob?.cancel()
        pollJob = null
    }

    /** 选择新作业：取消旧作业协程，按新作业 ID 启动（服务端 202/queued 不会被视为完成） */
    fun selectJob(scope: CoroutineScope, jobId: String) {
        cancel()
        val directive = session.start(jobId, hidden = false)
        notifyUpdate()
        launchWith(scope, directive)
    }

    /** 手动恢复成功后以服务端返回的最新 JobInfo 启动轮询（202/queued 仍需继续查询到终态）。 */
    fun startWithJob(scope: CoroutineScope, job: JobInfo) {
        cancel()
        val directive = session.start(job, hidden = false)
        notifyUpdate()
        launchWith(scope, directive)
    }

    /** 进程重建后恢复「已手动停止轮询」的作业：保留 jobId 与手动阶段，不自动发请求。 */
    fun restoreManual(jobId: String) {
        cancel()
        // 不隐藏启动后立即停轮询：保持 hidden=false，refreshNow 才能从 MANUAL 恢复请求
        session.start(jobId, hidden = false)
        session.stopPolling()
        notifyUpdate()
    }

    /** 生命周期进入前台（STARTED）：若上次因后台暂停，则立即补拉；终态/手动停止不自动恢复 */
    fun onForeground(scope: CoroutineScope) {
        if (session.jobId.isEmpty()) return
        if (session.phase == JobPhase.PAUSED) {
            val directive = session.onHidden(false)
            notifyUpdate()
            launchWith(scope, directive)
        }
    }

    /** 生命周期离开前台（STOPPED）：取消轮询协程与在途请求，进入暂停态并保留当前 jobId */
    fun onBackground() {
        cancel()
        if (session.phase == JobPhase.POLLING) {
            session.onHidden(true)
        }
        notifyUpdate()
    }

    /** 手动刷新：立即发起一次（在途时忽略，避免叠加）；终态/不存在/已释放不重启 */
    fun refreshNow(scope: CoroutineScope) {
        if (session.jobId.isEmpty()) return
        val directive = session.refreshNow()
        if (directive is JobPollDirective.Schedule) {
            cancel()
            launchWith(scope, directive)
        } else {
            notifyUpdate()
        }
    }

    /** 只停止本地自动刷新并保留 jobId；不修改 job.status，不伪造 cancelled */
    fun stopPolling() {
        cancel()
        session.stopPolling()
        notifyUpdate()
    }

    /** 释放/离开页面：停止轮询并标记 disposed，之后 refreshNow 不再重启 */
    fun dispose() {
        cancel()
        session.stop("disposed")
        notifyUpdate()
    }

    private fun notifyUpdate() {
        onUpdate?.invoke()
    }

    private fun launchWith(scope: CoroutineScope, initial: JobPollDirective) {
        if (initial !is JobPollDirective.Schedule) {
            notifyUpdate()
            return
        }
        cancel()
        val job = scope.launch {
            var directive: JobPollDirective = initial
            while (isActive) {
                if (directive !is JobPollDirective.Schedule) break
                if (directive.delayMs > 0) sleeper(directive.delayMs)
                ensureActive()
                val gate = session.preparePoll()
                if (gate != null) {
                    notifyUpdate()
                    if (gate is JobPollDirective.Schedule) {
                        directive = gate
                        continue
                    }
                    break
                }
                val token = session.currentRequestToken
                if (token == null) {
                    directive = JobPollDirective.None
                    break
                }
                notifyUpdate()
                val result = fetch(session.jobId)
                // 协程已被取消（后台/停止/切换作业）：丢弃迟到结果，不写状态机
                coroutineContext.ensureActive()
                directive = result.fold(
                    onSuccess = { next -> session.onSuccess(next, token) },
                    onFailure = { error ->
                        if (error is CancellationException) throw error
                        session.onFailure(token, error)
                    },
                )
                notifyUpdate()
            }
        }
        pollJob = job
        job.invokeOnCompletion {
            if (pollJob === job) pollJob = null
        }
    }
}
