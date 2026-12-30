package com.xmsb.app.ui.admin

import com.xmsb.app.data.model.AdminSite

/** 站点表单原始输入（来自 SiteEditSheet 的输入框，校验前不归一化）。 */
internal data class AdminSiteForm(
    val name: String = "",
    val listUrl: String = "",
    val category: String = "",
    val region: String = "",
    val timezone: String = AdminWriteRules.SITE_DEFAULT_TIMEZONE,
    val itemXpath: String = AdminWriteRules.SITE_DEFAULT_ITEM_XPATH,
    val titleXpath: String = AdminWriteRules.SITE_DEFAULT_TITLE_XPATH,
    val urlXpath: String = AdminWriteRules.SITE_DEFAULT_URL_XPATH,
    val dateXpath: String = "",
    val render: Boolean = false,
    val enabled: Boolean = true,
)

/** 校验并 trim 后的站点表单（name 只在新增时有意义；编辑沿用路径里的原 name）。 */
internal data class PreparedSiteForm(
    val name: String,
    val listUrl: String,
    val category: String,
    val region: String,
    val timezone: String,
    val itemXpath: String,
    val titleXpath: String,
    val urlXpath: String,
    val dateXpath: String,
    val render: Boolean,
    val enabled: Boolean,
)

/** 新增账号表单原始输入（password 不 trim）。 */
internal data class AdminUserForm(
    val username: String = "",
    val displayName: String = "",
    val department: String = "",
    val role: String = AdminWriteRules.ROLE_USER,
    val password: String = "",
)

/** 校验并 trim 后的账号表单（password 保持原样，空串表示交给服务端生成临时密码）。 */
internal data class PreparedUserForm(
    val username: String,
    val displayName: String,
    val department: String,
    val role: String,
    val password: String,
)

internal sealed class SiteFormCheck {
    data class Valid(val value: PreparedSiteForm) : SiteFormCheck()
    data class Invalid(val message: String) : SiteFormCheck()
}

internal sealed class UserFormCheck {
    data class Valid(val value: PreparedUserForm) : UserFormCheck()
    data class Invalid(val message: String) : UserFormCheck()
}

/**
 * M6 第二批写入的前端校验/归一化（与后端 news-insight/main.py 及 crawler SiteConfig* 的上限对齐）：
 * - 站点：name<=100（新增）、普通站点 list_url<=2048 且 http(s):// 开头、category<=50、region/timezone<=100、XPath<=1000；
 * - 账号：username trim 后非空<=64、display_name/department<=64、role 仅 user/admin；
 * - 初始密码可选，非空时 <=200 且 >=8、含大写/小写/数字/特殊字符（Char.isUpperCase/isLowerCase/isDigit，非字母数字视为特殊），不 trim。
 */
internal object AdminWriteRules {
    const val NAME_MAX = 100
    const val URL_MAX = 2048
    const val CATEGORY_MAX = 50
    const val REGION_MAX = 100
    const val TIMEZONE_MAX = 100
    const val XPATH_MAX = 1000
    const val USERNAME_MAX = 64
    const val DISPLAY_NAME_MAX = 64
    const val DEPARTMENT_MAX = 64
    const val PASSWORD_MAX = 200
    const val PASSWORD_MIN = 8

    const val ROLE_ADMIN = "admin"
    const val ROLE_USER = "user"
    const val STATUS_ACTIVE = "active"
    const val STATUS_DISABLED = "disabled"

    const val SITE_DEFAULT_TIMEZONE = "Asia/Shanghai"
    const val SITE_DEFAULT_ITEM_XPATH = "//li"
    const val SITE_DEFAULT_TITLE_XPATH = ".//a"
    const val SITE_DEFAULT_URL_XPATH = ".//a/@href"

    /** 新增站点表单默认值（与后端 SiteConfigCreate 默认值一致）。 */
    fun newSiteForm(): AdminSiteForm = AdminSiteForm()

    /** 编辑站点：用列表返回的当前值回填表单（空值原样回填，不擅自改写已有配置）。 */
    fun siteFormOf(site: AdminSite): AdminSiteForm = AdminSiteForm(
        name = site.name,
        listUrl = site.listUrl,
        category = site.category,
        region = site.region,
        timezone = site.timezone,
        itemXpath = site.itemXpath,
        titleXpath = site.titleXpath,
        urlXpath = site.urlXpath,
        dateXpath = site.dateXpath,
        render = site.render,
        enabled = site.enabled,
    )

    /** 站点表单校验：editing=null 表示新增；接口型站点（editing.hasApi）只校验仍可编辑的字段。 */
    fun checkSite(form: AdminSiteForm, editing: AdminSite?): SiteFormCheck {
        val creating = editing == null
        val hasApi = editing?.hasApi == true
        val name = form.name.trim()
        val listUrl = form.listUrl.trim()
        val category = form.category.trim()
        val region = form.region.trim()
        val timezone = form.timezone.trim()
        val itemXpath = form.itemXpath.trim()
        val titleXpath = form.titleXpath.trim()
        val urlXpath = form.urlXpath.trim()
        val dateXpath = form.dateXpath.trim()

        if (creating) {
            nameProblem(name)?.let { return SiteFormCheck.Invalid(it) }
        }
        if (!hasApi) {
            listUrlProblem(listUrl)?.let { return SiteFormCheck.Invalid(it) }
            if (itemXpath.length > XPATH_MAX) return SiteFormCheck.Invalid("条目 XPath（item_xpath）不能超过 $XPATH_MAX 个字符")
            if (titleXpath.length > XPATH_MAX) return SiteFormCheck.Invalid("标题 XPath（title_xpath）不能超过 $XPATH_MAX 个字符")
            if (urlXpath.length > XPATH_MAX) return SiteFormCheck.Invalid("链接 XPath（url_xpath）不能超过 $XPATH_MAX 个字符")
            if (dateXpath.length > XPATH_MAX) return SiteFormCheck.Invalid("日期 XPath（date_xpath）不能超过 $XPATH_MAX 个字符")
        }
        if (category.length > CATEGORY_MAX) return SiteFormCheck.Invalid("分类（category）不能超过 $CATEGORY_MAX 个字符")
        if (region.length > REGION_MAX) return SiteFormCheck.Invalid("地区（region）不能超过 $REGION_MAX 个字符")
        if (timezone.length > TIMEZONE_MAX) return SiteFormCheck.Invalid("时区（timezone）不能超过 $TIMEZONE_MAX 个字符")

        return SiteFormCheck.Valid(
            PreparedSiteForm(
                name = name,
                listUrl = listUrl,
                category = category,
                region = region,
                timezone = timezone,
                itemXpath = itemXpath,
                titleXpath = titleXpath,
                urlXpath = urlXpath,
                dateXpath = dateXpath,
                render = form.render,
                enabled = form.enabled,
            ),
        )
    }

    /** 新增站点 name：非空、<=100、禁止 / 与 \，且不能是 . 或 ..。 */
    fun nameProblem(name: String): String? {
        if (name.isEmpty()) return "站点标识（name）不能为空"
        if (name.length > NAME_MAX) return "站点标识（name）不能超过 $NAME_MAX 个字符"
        if (name.contains('/') || name.contains('\\')) return "站点标识（name）不能包含 / 或 \\"
        if (name == "." || name == "..") return "站点标识（name）不能为 . 或 .."
        return null
    }

    /** 普通站点 list_url：trim 后非空、<=2048、以 http:// 或 https:// 开头。 */
    fun listUrlProblem(listUrl: String): String? {
        if (listUrl.isEmpty()) return "列表地址（list_url）不能为空"
        if (listUrl.length > URL_MAX) return "列表地址（list_url）不能超过 $URL_MAX 个字符"
        if (!listUrl.startsWith("http://", ignoreCase = true) &&
            !listUrl.startsWith("https://", ignoreCase = true)
        ) {
            return "列表地址（list_url）必须以 http:// 或 https:// 开头"
        }
        return null
    }

    /** 新增账号表单校验：角色仅 user/admin；password 为空表示交给服务端生成临时密码。 */
    fun checkUser(form: AdminUserForm): UserFormCheck {
        val username = form.username.trim()
        if (username.isEmpty()) return UserFormCheck.Invalid("用户名（username）不能为空")
        if (username.length > USERNAME_MAX) return UserFormCheck.Invalid("用户名（username）不能超过 $USERNAME_MAX 个字符")
        val displayName = form.displayName.trim()
        if (displayName.length > DISPLAY_NAME_MAX) return UserFormCheck.Invalid("显示名称（display_name）不能超过 $DISPLAY_NAME_MAX 个字符")
        val department = form.department.trim()
        if (department.length > DEPARTMENT_MAX) return UserFormCheck.Invalid("部门（department）不能超过 $DEPARTMENT_MAX 个字符")
        val role = form.role.trim()
        if (role != ROLE_ADMIN && role != ROLE_USER) return UserFormCheck.Invalid("角色只能是普通用户或管理员")
        val password = form.password
        passwordProblem(password)?.let { return UserFormCheck.Invalid(it) }
        return UserFormCheck.Valid(
            PreparedUserForm(
                username = username,
                displayName = displayName,
                department = department,
                role = role,
                password = password,
            ),
        )
    }

    /** 初始密码规则（空串合法，表示不设置）；不 trim 密码本身。 */
    fun passwordProblem(password: String): String? {
        if (password.isEmpty()) return null
        if (password.length > PASSWORD_MAX) return "初始密码不能超过 $PASSWORD_MAX 个字符"
        if (password.length < PASSWORD_MIN) return "初始密码至少 8 位"
        if (password.none { it.isUpperCase() }) return "初始密码需包含至少一个大写字母"
        if (password.none { it.isLowerCase() }) return "初始密码需包含至少一个小写字母"
        if (password.none { it.isDigit() }) return "初始密码需包含至少一个数字"
        if (password.none { !it.isLetterOrDigit() }) return "初始密码需包含至少一个特殊字符"
        return null
    }
}
