package com.xmsb.app.data.repo

import com.xmsb.app.data.model.JobInfo
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.remote.apiCall
import com.xmsb.app.data.remote.apiCallFull
import com.xmsb.app.data.remote.requireData
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import java.util.UUID

/**
 * 异步作业仓库。
 * - submit：POST /v1/jobs 返回 202 仅代表已接收，返回的 JobInfo 仍是 queued/running，绝不当作完成；
 *   带 Idempotency-Key，相同 payload 由后端复用同一未完成作业。
 * - get：轮询读取，单次请求不自动重试（退避/Retry-After/单飞由 JobPolling 状态机统一控制）。
 * - list/resume：管理员接口；列表与详情/提交/恢复统一不自动重试（与 Web 一致，
 *   避免与调用方/轮询状态机的退避叠加放大；失败由页面手动刷新或状态机退避）。
 */
class JobRepository(
    private val api: ApiService,
    private val json: Json,
) {
    suspend fun submit(
        payload: JsonObject = JsonObject(emptyMap()),
        idempotencyKey: String = UUID.randomUUID().toString(),
    ): Result<JobInfo> = apiCall(json) { api.submitJob(payload, idempotencyKey) }
        .requireData("服务端未返回作业信息")

    suspend fun get(jobId: String): Result<JobInfo> =
        apiCall(json) { api.getJob(jobId) }.requireData("服务端未返回作业信息")

    suspend fun list(
        limit: Int = 20,
        offset: Int = 0,
        status: String? = null,
    ): Result<List<JobInfo>> = apiCallFull(json) { api.listJobs(limit, offset, status) }
        .map { envelope -> envelope.data ?: emptyList() }

    suspend fun resume(jobId: String): Result<JobInfo> =
        apiCall(json) { api.resumeJob(jobId) }.requireData("服务端未返回作业信息")

}
