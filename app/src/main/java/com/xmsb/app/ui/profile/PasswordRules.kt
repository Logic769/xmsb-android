package com.xmsb.app.ui.profile

data class PasswordRule(val label: String, val ok: Boolean)

/**
 * 密码复杂度规则：与网页端 utils/password.ts 及后端 auth.password_policy_error 同口径。
 * 注意中文字符按字母处理（不算特殊字符）；空格不算字母/数字，因此算特殊字符。
 */
object PasswordRules {
    fun check(value: String): List<PasswordRule> = listOf(
        PasswordRule("至少 8 位", value.length >= 8),
        PasswordRule("包含大写字母", value.any { it.isUpperCase() }),
        PasswordRule("包含小写字母", value.any { it.isLowerCase() }),
        PasswordRule("包含数字", value.any { it.isDigit() }),
        PasswordRule("包含特殊字符", value.any { !it.isLetterOrDigit() }),
    )

    fun allOk(value: String): Boolean = check(value).all { it.ok }
}
