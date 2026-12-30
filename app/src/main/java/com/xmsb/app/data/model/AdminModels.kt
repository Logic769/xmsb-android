package com.xmsb.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 管理台统计页返回的总量指标。 */
@Serializable
data class AdminTotals(
    val articles: Int = 0,
    val sources: Int = 0,
    val users: Int = 0,
    @SerialName("active_users") val activeUsers: Int = 0,
)

/** 按自然日统计的文章发布量。 */
@Serializable
data class AdminDaily(
    val day: String = "",
    val count: Int = 0,
)

/** 分类分布（category 为空串表示未分类）。 */
@Serializable
data class AdminCategory(
    val category: String = "",
    val count: Int = 0,
)

/** GET v1/admin/stats 的 data；successRate 已是 0-100，不再乘 100。 */
@Serializable
data class AdminStats(
    val days: Int = 7,
    @SerialName("range_start") val rangeStart: String = "",
    val totals: AdminTotals = AdminTotals(),
    val daily: List<AdminDaily> = emptyList(),
    val categories: List<AdminCategory> = emptyList(),
    val jobs: Map<String, Int> = emptyMap(),
    @SerialName("success_rate") val successRate: Double = 0.0,
)

/** GET v1/admin/sites 列表项（只读展示；has_api 为 true 时由接口配置维护）。 */
@Serializable
data class AdminSite(
    val name: String = "",
    @SerialName("list_url") val listUrl: String = "",
    val category: String = "",
    val region: String = "",
    val timezone: String = "",
    val render: Boolean = false,
    val enabled: Boolean = true,
    @SerialName("item_xpath") val itemXpath: String = "",
    @SerialName("title_xpath") val titleXpath: String = "",
    @SerialName("url_xpath") val urlXpath: String = "",
    @SerialName("date_xpath") val dateXpath: String = "",
    @SerialName("has_api") val hasApi: Boolean = false,
)

/** GET v1/admin/operation-logs 列表项。 */
@Serializable
data class OperationLog(
    val id: Long = 0L,
    @SerialName("user_id") val userId: Int? = null,
    val username: String = "",
    val action: String = "",
    val target: String = "",
    val detail: String = "",
    val ip: String = "",
    @SerialName("created_at") val createdAt: String = "",
)

/** DELETE v1/admin/sites/{name} 的 data：被删除的站点标识与删除结果。 */
@Serializable
data class AdminDeletedSite(
    val name: String = "",
    val deleted: Boolean = false,
)

/** POST v1/admin/users/{userId}/reset-password 的 data；临时密码只在这一次响应里返回。 */
@Serializable
data class AdminResetPasswordResponse(
    @SerialName("user_id") val userId: Int = 0,
    @SerialName("temporary_password") val temporaryPassword: String = "",
)

/** POST v1/admin/users 的 data：账号字段与 public_user 同层（扁平），可带一次性临时密码。 */
@Serializable
data class AdminCreatedUser(
    val id: Int = 0,
    val username: String = "",
    @SerialName("display_name") val displayName: String = "",
    val department: String? = null,
    val role: String = "",
    val status: String = "",
    @SerialName("must_change_password") val mustChangePassword: Boolean = false,
    @SerialName("last_login_at") val lastLoginAt: String? = null,
    @SerialName("created_at") val createdAt: String? = null,
    @SerialName("updated_at") val updatedAt: String? = null,
    @SerialName("is_admin") val isAdmin: Boolean = false,
    @SerialName("temporary_password") val temporaryPassword: String? = null,
)
