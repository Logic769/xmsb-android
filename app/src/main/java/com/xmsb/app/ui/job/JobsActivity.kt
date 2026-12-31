package com.xmsb.app.ui.job

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.xmsb.app.App
import com.xmsb.app.R
import com.xmsb.app.data.SessionBus
import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.databinding.ActivityJobsBinding
import com.xmsb.app.databinding.ItemJobBinding
import com.xmsb.app.ui.common.UiAnnouncer
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch

/**
 * 作业状态页面（WP9 M-3，仅管理员/operator 本地可进；后端仍负责最终权限）：
 * - 上半部分：GET /v1/jobs 列表（点击切换）与手动输入作业 ID 查看；
 * - 下半部分：当前作业状态（queued/running/succeeded/partial/failed/cancelled）、progress/attempts/
 *   retry-after/error/partial/degraded 提示；手动「立即刷新」「停止刷新」；
 * - 生命周期：repeatOnLifecycle(STARTED) 中 onForeground 恢复/补拉，STOPPED 时 finally onBackground
 *   取消协程与在途请求并暂停；轮询由 JobPollingSession/JobPollingRunner 驱动，迟到响应带旧 token 被丢弃；
 * - 停止刷新只停止本地轮询并保留 jobId 与最后状态，不伪造 cancelled 或成功。
 */
class JobsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityJobsBinding
    private val container get() = (application as App).container

    private val viewModel: JobsViewModel by lazy {
        ViewModelProvider(this, JobsViewModel.factory(container))[JobsViewModel::class.java]
    }

    private var renderedJobsKey: String = ""
    private val stateAnnouncer = UiAnnouncer()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 本地快照门槛：非管理员/临时密码未改直接提示并关闭（不让普通用户误入 operator 页面）
        val user = container.authRepository.currentUser()
        if (user == null || !user.isAdminRole) {
            Toast.makeText(this, "无权限访问作业状态", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        if (user.mustChangePassword) {
            Toast.makeText(this, "请先修改初始密码", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        binding = ActivityJobsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.ivBack.setOnClickListener { finish() }
        binding.tvRefresh.setOnClickListener { viewModel.loadJobs() }
        binding.btnRefresh.setOnClickListener { viewModel.refreshNow() }
        binding.btnStop.setOnClickListener { viewModel.stopPolling() }
        binding.btnResumeJob.setOnClickListener { viewModel.resumeJob() }
        binding.btnOpenJob.setOnClickListener { openTypedJob() }

        // 生命周期驱动：STARTED 恢复/拉取，STOPPED 取消协程与在途请求并暂停（回到前台立即补拉）
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    viewModel.state.collect { render(it) }
                }
                try {
                    viewModel.onForeground()
                    awaitCancellation()
                } finally {
                    viewModel.onBackground()
                }
            }
        }
        lifecycleScope.launch {
            SessionBus.expired.collect { finish() }
        }
        viewModel.loadJobs()
    }

    private fun openTypedJob() {
        val id = binding.etJobId.text?.toString()?.trim().orEmpty()
        if (id.isEmpty()) {
            Toast.makeText(this, "请输入作业 ID", Toast.LENGTH_SHORT).show()
            return
        }
        viewModel.selectJob(id)
    }

    private fun render(state: JobsViewModel.UiState) {
        val jobsKey = state.jobs.joinToString("|") { job ->
            listOf(
                job.id,
                job.status,
                job.partial,
                job.degraded,
                job.errorCategory,
                job.retryAfterSeconds,
            ).joinToString(":")
        } + "#" + (state.selectedJobId ?: "")
        if (jobsKey != renderedJobsKey) {
            renderedJobsKey = jobsKey
            renderJobList(state)
        }
        binding.tvListStatus.text = when {
            state.listLoading -> "正在加载作业列表…"
            state.listError != null && state.jobs.isNotEmpty() ->
                "作业列表更新失败，当前显示上次结果（共 ${state.jobs.size} 个）：${state.listError}，点右上角「刷新列表」重试"
            state.listError != null -> "作业列表加载失败：${state.listError}，点右上角「刷新列表」重试"
            state.jobs.isEmpty() -> "暂无作业记录，可在下方输入作业 ID 查询"
            else -> "共 ${state.jobs.size} 个作业（点击切换当前作业）"
        }
        val announce = buildString {
            if (state.selectedJobId != null) {
                append("当前作业：${state.selectedJobId}，状态：${state.statusLabel}")
                if (state.hintText.isNotBlank()) append("，${state.hintText}")
                if (state.retryText.isNotBlank()) append("，${state.retryText}")
            } else if (state.listError != null || state.jobs.isNotEmpty()) {
                append(state.listError?.let { "作业列表更新失败：$it" } ?: "作业列表共 ${state.jobs.size} 个")
            }
        }
        if (stateAnnouncer.shouldAnnounce(announce)) {
            binding.tvStatus.announceForAccessibility(announce)
        }

        binding.tvSelectedTitle.text = state.selectedJobId?.let { "当前作业：$it" } ?: "当前作业：—"
        binding.tvStatus.text = state.statusLabel
        val progress = state.job?.progress
        if (progress != null) {
            binding.pbProgress.visibility = View.VISIBLE
            binding.pbProgress.progress = state.progressPercent.coerceIn(0, 100)
            binding.tvProgressText.text = state.progressText
            binding.tvProgressText.visibility = View.VISIBLE
        } else {
            binding.pbProgress.visibility = View.GONE
            binding.tvProgressText.text = ""
            binding.tvProgressText.visibility = View.GONE
        }
        binding.tvAttemptsText.text = state.attemptsText
        binding.tvAttemptsText.visibility = if (state.attemptsText.isBlank()) View.GONE else View.VISIBLE

        binding.tvRetryText.text = state.retryText
        binding.tvRetryText.visibility = if (state.retryText.isBlank()) View.GONE else View.VISIBLE

        binding.tvPartialWarning.text = state.partialWarning
        binding.tvPartialWarning.visibility = if (state.partialWarning.isBlank()) View.GONE else View.VISIBLE
        binding.tvDegradedWarning.text = state.degradedWarning
        binding.tvDegradedWarning.visibility = if (state.degradedWarning.isBlank()) View.GONE else View.VISIBLE

        val jobErrorText = JobsUiPresenter.errorText(state)
        binding.tvErrorText.text = jobErrorText
        binding.tvErrorText.visibility = if (jobErrorText.isBlank()) View.GONE else View.VISIBLE

        val hintText = JobsUiPresenter.hintText(state)
        binding.tvHintText.text = hintText
        binding.tvHintText.visibility = if (hintText.isBlank()) View.GONE else View.VISIBLE

        binding.btnRefresh.isEnabled = state.canRefresh
        binding.btnRefresh.alpha = if (state.canRefresh) 1f else 0.4f
        binding.btnStop.visibility = if (state.canStop) View.VISIBLE else View.GONE
        val resumeUi = JobsUiPresenter.resumeButton(state)
        binding.btnResumeJob.visibility = if (resumeUi.visible) View.VISIBLE else View.GONE
        binding.btnResumeJob.isEnabled = resumeUi.enabled
        binding.btnResumeJob.alpha = if (resumeUi.enabled) 1f else 0.4f
        binding.btnResumeJob.text = resumeUi.text
        binding.btnResumeJob.contentDescription = resumeUi.contentDescription
    }

    private fun renderJobList(state: JobsViewModel.UiState) {
        binding.llJobList.removeAllViews()
        val inflater = LayoutInflater.from(this)
        for (job in state.jobs) {
            val item = ItemJobBinding.inflate(inflater, binding.llJobList, false)
            bindJobItem(item, job, job.id == state.selectedJobId)
            binding.llJobList.addView(item.root)
        }
    }

    private fun bindJobItem(item: ItemJobBinding, job: JobInfo, selected: Boolean) {
        item.tvJobId.text = job.id
        item.tvJobStatus.text = JobsUiPresenter.itemStatus(job)
        val meta = JobsUiPresenter.itemMeta(job)
        item.tvJobMeta.text = meta
        item.tvJobMeta.visibility = if (meta.isEmpty()) View.GONE else View.VISIBLE
        item.root.setBackgroundResource(if (selected) R.drawable.bg_card_soft else 0)
        item.root.setOnClickListener {
            binding.etJobId.setText(job.id)
            viewModel.selectJob(job.id)
        }
    }
}
