package com.xmsb.app.ui.article

/**
 * 公告详情 WebView 与 JS Bridge 的 URL/入参边界（纯 Kotlin，无 Android 依赖，JVM 可直接单测）。
 *
 * [ArticleActivity] 的 WebView 导航拦截、外部链接打开、图片预览、详情跳转、复制/分享
 * 均委托到这里，确保 WebView 与 JS Bridge 使用同一套规则。
 */
internal object ArticleWebPolicy {
    /** 模板唯一允许由 WebView 自身加载的地址（精确匹配，带查询串/片段一律视为外部输入）。 */
    const val ASSET_URL = "file:///android_asset/templates/article.html"
    const val MAX_URL_LENGTH = 2048
    const val MAX_ARTICLE_ID_LENGTH = 128
    const val MAX_SHARED_TEXT_LENGTH = 20_000

    private val SCHEME_BODY = Regex("^[A-Za-z][A-Za-z0-9+.-]*$")
    private val HTTP_URL = Regex("^[A-Za-z][A-Za-z0-9+.-]*://[^/?#]+.*$")
    private val ARTICLE_ID = Regex("^[A-Za-z0-9._-]+$")
    private val EXTERNAL_SCHEMES = setOf("http", "https", "mailto")

    /**
     * WebView shouldOverrideUrlLoading：仅模板精确地址交还 WebView 加载（返回 false）；
     * 其余地址一律拦截（返回 true），由原生决定是否外部打开。
     */
    fun shouldInterceptInWebView(url: String?): Boolean = url != ASSET_URL

    /**
     * 外部打开链接（http/https/mailto）：拒绝控制字符/任意空白、超长、无主机 URL 以及
     * file/content/javascript/data 等 scheme（大小写不敏感）。
     * @return 合法时返回原串（不吞掉首尾空白，含空白直接拒绝），非法返回 null。
     */
    fun sanitizeExternalUrl(raw: String?): String? {
        val url = raw?.takeIf(::isSafeUrlString) ?: return null
        val scheme = schemeOf(url) ?: return null
        if (scheme !in EXTERNAL_SCHEMES) return null
        return when (scheme) {
            "http", "https" -> url.takeIf(HTTP_URL::matches)
            "mailto" -> url.takeIf { it.length > "mailto:".length }
            else -> null
        }
    }

    /** 图片预览仅允许 http/https 绝对地址，同样限制长度并拒绝控制字符/空白。 */
    fun sanitizeImageUrl(raw: String?): String? {
        val url = raw?.takeIf(::isSafeUrlString) ?: return null
        val scheme = schemeOf(url) ?: return null
        if (scheme != "http" && scheme != "https") return null
        return url.takeIf(HTTP_URL::matches)
    }

    /**
     * articleId：非空、≤128、仅 [A-Za-z0-9._-]，拒绝控制字符/空白/路径分隔符等；
     * 纯点号（"."/".."）也拒绝。与后端 sha256 前缀/普通字母数字 ID 兼容。
     */
    fun sanitizeArticleId(raw: String?): String? {
        if (raw == null || raw.isEmpty() || raw.length > MAX_ARTICLE_ID_LENGTH) return null
        if (!ARTICLE_ID.matches(raw)) return null
        if (raw.all { it == '.' }) return null
        return raw
    }

    /** copy/share 文本：超过 20000 字符截断（不拆分代理对）；空值返回空串，空文本行为由调用方保持。 */
    fun sanitizeSharedText(raw: String?): String {
        val text = raw.orEmpty()
        if (text.length <= MAX_SHARED_TEXT_LENGTH) return text
        var end = MAX_SHARED_TEXT_LENGTH
        if (Character.isHighSurrogate(text[end - 1]) && Character.isLowSurrogate(text[end])) {
            end -= 1
        }
        return text.substring(0, end)
    }

    private fun schemeOf(url: String): String? {
        val colon = url.indexOf(':')
        if (colon <= 0) return null
        val scheme = url.substring(0, colon)
        if (!SCHEME_BODY.matches(scheme)) return null
        return scheme.lowercase()
    }

    private fun isSafeUrlString(url: String): Boolean {
        if (url.isEmpty() || url.length > MAX_URL_LENGTH) return false
        return url.none { it.isISOControl() || it.isWhitespace() }
    }
}
