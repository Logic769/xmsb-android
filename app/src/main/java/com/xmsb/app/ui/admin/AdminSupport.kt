package com.xmsb.app.ui.admin

import com.xmsb.app.data.SessionBus
import com.xmsb.app.data.model.ApiException
import com.xmsb.app.data.model.BizCode
import com.xmsb.app.ui.common.UiCopy
import kotlinx.coroutines.flow.MutableSharedFlow
import java.util.Locale

/** 管理台 403 事件总线：任何 Tab 请求遇到无权限时统一提示并关闭管理台。 */
internal object AdminUiBus {
    val forbidden = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
}

/** 管理台统一权限状态：写操作遇到 401/403 后保持该状态，按钮不恢复成可重试假象。 */
enum class AdminAccess {
    NONE,
    SESSION_INVALID,
    PERMISSION_DENIED,
    ;

    val blocked: Boolean get() = this != NONE

    fun title(): String = when (this) {
        NONE -> ""
        SESSION_INVALID -> "登录状态已失效"
        PERMISSION_DENIED -> "当前账号无管理权限"
    }

    fun message(): String = when (this) {
        NONE -> ""
        SESSION_INVALID -> "请重新登录后再试"
        PERMISSION_DENIED -> "此操作需要管理员权限，请联系管理员或返回上一页"
    }
}

/** 管理端失败分类（public：仓库层写入结果 AdminWriteResult 需要携带它）。 */
sealed class AdminFailure {
    data object Forbidden : AdminFailure()
    data object Unauthorized : AdminFailure()
    data class Message(val text: String) : AdminFailure()
}

internal fun Throwable.isAdminForbidden(): Boolean =
    this is ApiException && (httpStatus == 403 || code == BizCode.FORBIDDEN)

internal fun Throwable.isAdminUnauthorized(): Boolean =
    this is ApiException && (httpStatus == 401 || code == BizCode.UNAUTHORIZED)

/**
 * 统一转换管理端失败：
 * - 403：发 AdminUiBus 事件（不登出），由 Activity 提示无权限并 finish；
 * - 401：发 SessionBus 事件（拦截器通常已清会话），由 Activity 跳登录；
 * - 其它：返回可展示的错误文案，留在页面内重试。
 */
internal fun Throwable.toAdminFailure(fallback: String): AdminFailure = when {
    isAdminForbidden() -> {
        AdminUiBus.forbidden.tryEmit(Unit)
        AdminFailure.Forbidden
    }
    isAdminUnauthorized() -> {
        SessionBus.expired.tryEmit(Unit)
        AdminFailure.Unauthorized
    }
    else -> AdminFailure.Message(UiCopy.errorText(this, fallback))
}

/** 管理台门禁（/auth/me 复核）失败的统一 user-safe 文案，不直出原始 message。 */
internal fun adminGateErrorText(error: Throwable): String =
    UiCopy.errorText(error, "身份验证失败，请稍后重试")

internal fun AdminFailure.toAdminAccess(): AdminAccess = when (this) {
    AdminFailure.Forbidden -> AdminAccess.PERMISSION_DENIED
    AdminFailure.Unauthorized -> AdminAccess.SESSION_INVALID
    is AdminFailure.Message -> AdminAccess.NONE
}

internal interface AdminRefreshable {
    /** 首次显示 / 切换 Tab 时刷新当前页（由 AdminActivity 统一触发一次）。 */
    fun refresh()
}

/** 管理端展示文案：字段值到中文标签的统一映射（原 key 兜底）。 */
internal object AdminText {
    /** 需求约定的 15 个操作动作；顺序与筛选下拉一致。 */
    val ACTIONS: List<Pair<String, String>> = listOf(
        "auth.login" to "登录",
        "auth.login_failed" to "登录失败",
        "auth.logout" to "退出",
        "auth.password_change" to "修改密码",
        "favorite.add" to "收藏",
        "favorite.remove" to "取消收藏",
        "history.clear" to "清空历史",
        "preferences.update" to "保存偏好",
        "profile.update" to "更新资料",
        "admin.user_create" to "新增账号",
        "admin.user_update" to "更新账号",
        "admin.user_reset_password" to "重置密码",
        "admin.site_create" to "新增站点",
        "admin.site_update" to "更新站点",
        "admin.site_delete" to "删除站点",
    )

    private val actionLabels: Map<String, String> = ACTIONS.toMap()

    val ROLE_OPTIONS: List<Pair<String?, String>> = listOf(
        null to "全部",
        "admin" to "管理员",
        "user" to "普通用户",
    )

    val STATUS_OPTIONS: List<Pair<String?, String>> = listOf(
        null to "全部",
        "active" to "启用",
        "disabled" to "禁用",
    )

    fun actionLabel(action: String): String =
        actionLabels[action] ?: action.ifBlank { "未知操作" }

    fun actionFilterLabel(action: String?): String =
        if (action.isNullOrBlank()) "全部" else actionLabel(action)

    /** 筛选下拉：全部 + 15 个动作。 */
    fun actionFilterOptions(): List<Pair<String?, String>> {
        val options = ArrayList<Pair<String?, String>>(ACTIONS.size + 1)
        options.add(Pair(null, "全部"))
        for ((key, label) in ACTIONS) options.add(Pair(key, label))
        return options
    }

    fun roleLabel(role: String): String = when (role.trim().lowercase(Locale.ROOT)) {
        "admin" -> "管理员"
        "user" -> "普通用户"
        else -> role.trim().ifBlank { "未知角色" }
    }

    fun statusLabel(status: String): String = when (status.trim().lowercase(Locale.ROOT)) {
        "active" -> "启用"
        "disabled" -> "禁用"
        else -> status.trim().ifBlank { "未知状态" }
    }
}
