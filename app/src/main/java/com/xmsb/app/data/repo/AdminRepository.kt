package com.xmsb.app.data.repo

import com.xmsb.app.data.model.AdminCreatedUser
import com.xmsb.app.data.model.AdminDeletedSite
import com.xmsb.app.data.model.AdminResetPasswordResponse
import com.xmsb.app.data.model.AdminSite
import com.xmsb.app.data.model.AdminStats
import com.xmsb.app.data.model.ApiEnvelope
import com.xmsb.app.data.model.OperationLog
import com.xmsb.app.data.model.User
import com.xmsb.app.data.remote.ApiService
import com.xmsb.app.data.remote.apiCallFull
import com.xmsb.app.data.remote.apiCallWithRetry
import com.xmsb.app.ui.admin.AdminFailure
import com.xmsb.app.ui.admin.toAdminFailure
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/** 管理端分页结果：total 用于页码，count/limit/offset 保留服务端 meta 便于核对。 */
data class AdminPage<T>(
    val items: List<T>,
    val total: Int,
    val count: Int,
    val limit: Int,
    val offset: Int,
)

/**
 * 管理端写入结果（M6 第二批）：失败已在仓库层经 AdminSupport.toAdminFailure 统一分类。
 * - Forbidden / Unauthorized：toAdminFailure 已向 AdminUiBus / SessionBus 发出总线路由事件，调用方不再弹错；
 * - Message：可直接展示的文案（留在表单内或错误弹窗内）。
 */
sealed class AdminWriteResult<out T> {
    data class Success<T>(val value: T) : AdminWriteResult<T>()
    data class Failure(val failure: AdminFailure) : AdminWriteResult<Nothing>()
}

/** 管理控制台仓库（M6）：只读查询 + 第二批写入（站点/账号）。 */
class AdminRepository(
    private val api: ApiService,
    private val json: Json,
) {

    suspend fun stats(days: Int): Result<AdminStats> =
        apiCallWithRetry(json) { api.adminStats(days) }.map { env ->
            env.data ?: AdminStats(days = days)
        }

    suspend fun sites(): Result<AdminPage<AdminSite>> =
        apiCallWithRetry(json) { api.adminSites() }.map { env ->
            page(env, requestedLimit = 0, requestedOffset = 0)
        }

    suspend fun users(
        q: String?,
        role: String?,
        status: String?,
        limit: Int,
        offset: Int,
    ): Result<AdminPage<User>> =
        apiCallWithRetry(json) { api.adminUsers(q, role, status, limit, offset) }.map { env ->
            page(env, requestedLimit = limit, requestedOffset = offset)
        }

    suspend fun operationLogs(
        action: String?,
        username: String?,
        dateFrom: String?,
        dateTo: String?,
        limit: Int,
        offset: Int,
    ): Result<AdminPage<OperationLog>> =
        apiCallWithRetry(json) {
            api.adminOperationLogs(action, username, dateFrom, dateTo, limit, offset)
        }.map { env ->
            page(env, requestedLimit = limit, requestedOffset = offset)
        }

    // ---- M6 第二批：站点写入 ----

    /** 新增站点：POST 全部字段（name/list_url/category/region/timezone/render/enabled + 4 个 XPath）。 */
    suspend fun createSite(
        name: String,
        listUrl: String,
        category: String,
        region: String,
        timezone: String,
        render: Boolean,
        enabled: Boolean,
        itemXpath: String,
        titleXpath: String,
        urlXpath: String,
        dateXpath: String,
    ): AdminWriteResult<AdminSite> {
        val body = buildJsonObject {
            put("name", name)
            put("list_url", listUrl)
            put("category", category)
            put("region", region)
            put("timezone", timezone)
            put("render", render)
            put("enabled", enabled)
            put("item_xpath", itemXpath)
            put("title_xpath", titleXpath)
            put("url_xpath", urlXpath)
            put("date_xpath", dateXpath)
        }
        return write("新增站点失败") { api.adminCreateSite(body) }
    }

    /**
     * 编辑站点（PATCH）：普通站点发送全部适用字段（空串与 false 都照发，便于清空 category/region/date_xpath、关闭 render/enabled）；
     * 接口型（hasApi=true）只发 category/region/timezone/render/enabled，name/list_url 与 4 个 XPath 由接口配置维护。
     */
    suspend fun updateSite(
        name: String,
        hasApi: Boolean,
        listUrl: String,
        category: String,
        region: String,
        timezone: String,
        render: Boolean,
        enabled: Boolean,
        itemXpath: String,
        titleXpath: String,
        urlXpath: String,
        dateXpath: String,
    ): AdminWriteResult<AdminSite> {
        val body = buildJsonObject {
            put("category", category)
            put("region", region)
            put("timezone", timezone)
            put("render", render)
            put("enabled", enabled)
            if (!hasApi) {
                put("list_url", listUrl)
                put("item_xpath", itemXpath)
                put("title_xpath", titleXpath)
                put("url_xpath", urlXpath)
                put("date_xpath", dateXpath)
            }
        }
        return write("保存站点失败") { api.adminUpdateSite(name, body) }
    }

    /** 启停：直接 PATCH `{enabled}`，不带其他字段。 */
    suspend fun setSiteEnabled(name: String, enabled: Boolean): AdminWriteResult<AdminSite> {
        val body = buildJsonObject { put("enabled", enabled) }
        return write("切换站点状态失败") { api.adminUpdateSite(name, body) }
    }

    suspend fun deleteSite(name: String): AdminWriteResult<AdminDeletedSite> =
        write("删除站点失败") { api.adminDeleteSite(name) }

    // ---- M6 第二批：账号写入 ----

    /** 新增账号：只传 username/display_name/department/role 以及非空 password（为空则交给服务端生成临时密码）。 */
    suspend fun createUser(
        username: String,
        displayName: String,
        department: String,
        role: String,
        password: String?,
    ): AdminWriteResult<AdminCreatedUser> {
        val body = buildJsonObject {
            put("username", username)
            put("display_name", displayName)
            put("department", department)
            put("role", role)
            if (!password.isNullOrEmpty()) put("password", password)
        }
        return write("新增账号失败") { api.adminCreateUser(body) }
    }

    /** 角色切换：PATCH 只带 `{role}`。 */
    suspend fun updateUserRole(userId: Int, role: String): AdminWriteResult<User> {
        val body = buildJsonObject { put("role", role) }
        return write("更新账号角色失败") { api.adminUpdateUser(userId, body) }
    }

    /** 启用/禁用：PATCH 只带 `{status}`。 */
    suspend fun updateUserStatus(userId: Int, status: String): AdminWriteResult<User> {
        val body = buildJsonObject { put("status", status) }
        return write("更新账号状态失败") { api.adminUpdateUser(userId, body) }
    }

    /** 重置密码：无请求体，响应 data 含一次性临时密码。 */
    suspend fun resetPassword(userId: Int): AdminWriteResult<AdminResetPasswordResponse> =
        write("重置密码失败") { api.adminResetPassword(userId) }

    /** 写入统一出口：失败一律走 AdminSupport.toAdminFailure（403/401 发总线路由，其余出可展示文案）。 */
    private suspend fun <T> write(
        fallback: String,
        block: suspend () -> ApiEnvelope<T>,
    ): AdminWriteResult<T> {
        val result = apiCallFull(json) { block() }
        return result.fold(
            onSuccess = { env ->
                val data = env.data
                if (data != null) {
                    AdminWriteResult.Success(data)
                } else {
                    AdminWriteResult.Failure(AdminFailure.Message(fallback))
                }
            },
            onFailure = { error -> AdminWriteResult.Failure(error.toAdminFailure(fallback)) },
        )
    }

    private fun <T> page(
        env: ApiEnvelope<List<T>>,
        requestedLimit: Int,
        requestedOffset: Int,
    ): AdminPage<T> {
        val items = env.data ?: emptyList()
        val meta = env.meta
        return AdminPage(
            items = items,
            total = meta.intOr("total", items.size),
            count = meta.intOr("count", items.size),
            limit = meta.intOr("limit", requestedLimit),
            offset = meta.intOr("offset", requestedOffset),
        )
    }
}

/** 本仓库自己的 meta 整数字段解析；不依赖 MeRepository 的私有扩展。 */
private fun JsonObject?.intOr(key: String, fallback: Int): Int {
    val primitive = this?.get(key) as? JsonPrimitive ?: return fallback
    return primitive.contentOrNull?.toIntOrNull() ?: fallback
}
