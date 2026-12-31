package com.xmsb.app.data.model

private val INTERNAL_HINTS = listOf(
    "traceback", "stack trace", "sqlstate", "sqlite", "exception", "provider",
    "http://", "https://", "internal server error", "syntax error",
)

/** 只返回 user-safe 文本；疑似内部/provider/SQL/堆栈/内网 URL 的内容回退到 fallback（不透传原始值）。 */
fun safeUserText(raw: String?, fallback: String): String {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty()) return fallback
    val lower = text.lowercase()
    return if (INTERNAL_HINTS.any { lower.contains(it) }) fallback else text
}

/** 把内部 error_category 映射为用户安全标签；未知分类不原样透出。 */
fun errorCategoryUserLabel(category: String?): String? {
    val value = category?.trim()?.lowercase().orEmpty()
    if (value.isEmpty()) return null
    return when (value) {
        "budget" -> "预算限制"
        "circuit_open" -> "模型服务熔断"
        "kill_switch" -> "服务已停用"
        "partial_failure" -> "部分阶段失败"
        "provider_timeout" -> "模型服务响应超时"
        "timeout" -> "处理超时"
        "network" -> "网络异常"
        "rate_limited" -> "请求过于频繁"
        "db_busy" -> "服务繁忙"
        else -> "作业执行异常"
    }
}
