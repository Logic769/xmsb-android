package com.xmsb.app.ui.article

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ArticleWebPolicyTest {
    private val asset = ArticleWebPolicy.ASSET_URL

    @Test
    fun webViewIntercept_onlyExactAssetUrlIsAllowedThrough() {
        assertFalse(ArticleWebPolicy.shouldInterceptInWebView(asset))
        assertTrue(ArticleWebPolicy.shouldInterceptInWebView(null))
        assertTrue(ArticleWebPolicy.shouldInterceptInWebView(""))
        assertTrue(ArticleWebPolicy.shouldInterceptInWebView(asset + "?v=1"))
        assertTrue(ArticleWebPolicy.shouldInterceptInWebView(asset + "#top"))
        assertTrue(ArticleWebPolicy.shouldInterceptInWebView("file:///android_asset/templates/other.html"))
        assertTrue(ArticleWebPolicy.shouldInterceptInWebView("file:///etc/passwd"))
        assertTrue(ArticleWebPolicy.shouldInterceptInWebView("file:///android_asset/templates/article.html/../x"))
    }

    @Test
    fun externalUrl_allowsOnlyHttpHttpsAndMailto() {
        val allowed = listOf(
            "https://example.com/news/1?a=1#part",
            "http://example.com/",
            "HTTPS://EXAMPLE.COM/path",
            "mailto:someone@example.com",
            "mailto:someone@example.com?subject=hello",
            "HTTP://example.com:8080/a",
        )
        for (url in allowed) {
            assertEquals("应放行: $url", url, ArticleWebPolicy.sanitizeExternalUrl(url))
        }
    }

    @Test
    fun externalUrl_rejectsDangerousSchemesInAnyCase() {
        val rejected = listOf(
            "javascript:alert(1)",
            "JaVaScRiPt:alert(1)",
            "JAVASCRIPT:alert(1)",
            "file:///etc/passwd",
            "FILE:///etc/passwd",
            "content://com.example/secret",
            "CoNtEnT://com.example/secret",
            "data:text/html,<script>alert(1)</script>",
            "DATA:text/plain,hello",
            "vbscript:msgbox(1)",
            "ftp://example.com/a",
            "intent://scan/#Intent;scheme=zxing;end",
            "//example.com/path",
            "example.com/path",
            "http://",
            "https:///path",
            "mailto:",
        )
        for (url in rejected) {
            assertNull("应拒绝: $url", ArticleWebPolicy.sanitizeExternalUrl(url))
        }
        assertNull(ArticleWebPolicy.sanitizeExternalUrl(null))
        assertNull(ArticleWebPolicy.sanitizeExternalUrl(""))
        assertNull(ArticleWebPolicy.sanitizeExternalUrl("   "))
    }

    @Test
    fun externalUrl_rejectsWhitespaceControlCharactersAndOversize() {
        val rejected = listOf(
            " https://example.com/",
            "https://example.com/ ",
            "\thttps://example.com/",
            "https://example.com/a b",
            "https://example.com/\n",
            "https://example.com/\r\nSet-Cookie: x",
            "https://example.com/\u0000",
            "\u0000https://example.com/",
            "https://example.com/\u007f",
            "mailto:a b@example.com",
        )
        for (url in rejected) {
            assertNull("应拒绝: " + url.replace("\n", "\\n"), ArticleWebPolicy.sanitizeExternalUrl(url))
        }
        val base = "https://example.com/"
        val exactlyMax = base + "a".repeat(ArticleWebPolicy.MAX_URL_LENGTH - base.length)
        assertEquals(ArticleWebPolicy.MAX_URL_LENGTH, exactlyMax.length)
        assertEquals(exactlyMax, ArticleWebPolicy.sanitizeExternalUrl(exactlyMax))
        assertNull(ArticleWebPolicy.sanitizeExternalUrl(exactlyMax + "a"))
    }

    @Test
    fun imageUrl_allowsOnlyHttpHttpsWithinBoundary() {
        assertEquals("https://example.com/a.jpg", ArticleWebPolicy.sanitizeImageUrl("https://example.com/a.jpg"))
        assertEquals("http://example.com/a.jpg?x=1", ArticleWebPolicy.sanitizeImageUrl("http://example.com/a.jpg?x=1"))
        assertEquals("HTTPS://example.com/a.jpg", ArticleWebPolicy.sanitizeImageUrl("HTTPS://example.com/a.jpg"))
        val rejected = listOf(
            "mailto:someone@example.com",
            "javascript:alert(1)",
            "JavaScript:alert(1)",
            "file:///etc/passwd",
            "content://com.example/image/1",
            "data:image/png;base64,AAAA",
            "//example.com/a.jpg",
            "http://",
            " https://example.com/a.jpg",
            "https://example.com/a.jpg ",
            "https://example.com/a\njpg",
            "https://example.com/\u0000.jpg",
        )
        for (url in rejected) {
            assertNull("应拒绝: $url", ArticleWebPolicy.sanitizeImageUrl(url))
        }
        assertNull(ArticleWebPolicy.sanitizeImageUrl(null))
        assertNull(ArticleWebPolicy.sanitizeImageUrl(""))
        val base = "https://example.com/"
        val exactlyMax = base + "a".repeat(ArticleWebPolicy.MAX_URL_LENGTH - base.length)
        assertEquals(exactlyMax, ArticleWebPolicy.sanitizeImageUrl(exactlyMax))
        assertNull(ArticleWebPolicy.sanitizeImageUrl(exactlyMax + "a"))
    }

    @Test
    fun articleId_acceptsSafeIdsAndRejectsWhitespaceControlPathOrOversize() {
        val valid = listOf(
            "a1",
            "0123456789abcdef0123456789abcdef",
            "Article_ID-2027.01.v2",
            "a".repeat(ArticleWebPolicy.MAX_ARTICLE_ID_LENGTH),
        )
        for (id in valid) {
            assertEquals(id, ArticleWebPolicy.sanitizeArticleId(id))
        }
        val rejected = listOf(
            "",
            " ",
            " a1",
            "a1 ",
            "a 1",
            "a1\n",
            "a1\u0000",
            "\u0000a1",
            "a1/b2",
            "../a1",
            "a1\\b2",
            "..",
            ".",
            "a:b",
            "a?b",
            "a#b",
            "a%b",
            "a1&x=1",
            "中文id",
            "a".repeat(ArticleWebPolicy.MAX_ARTICLE_ID_LENGTH + 1),
        )
        for (id in rejected) {
            assertNull("应拒绝: $id", ArticleWebPolicy.sanitizeArticleId(id))
        }
        assertNull(ArticleWebPolicy.sanitizeArticleId(null))
    }

    @Test
    fun sharedText_truncatesAtLimitWithoutSplittingSurrogatePairs_andPreservesEmpty() {
        assertEquals("", ArticleWebPolicy.sanitizeSharedText(null))
        assertEquals("", ArticleWebPolicy.sanitizeSharedText(""))
        val normal = "公告正文 copy/share 测试"
        assertEquals(normal, ArticleWebPolicy.sanitizeSharedText(normal))
        val max = ArticleWebPolicy.MAX_SHARED_TEXT_LENGTH
        val exact = "a".repeat(max)
        assertEquals(exact, ArticleWebPolicy.sanitizeSharedText(exact))

        val tooLong = "a".repeat(max) + "tail"
        val truncated = ArticleWebPolicy.sanitizeSharedText(tooLong)
        assertEquals(max, truncated.length)
        assertEquals(exact, truncated)

        // 第 20000 个 UTF-16 单元是 emoji 的高代理项：截断到 19999，不能留下半个代理对
        val emoji = "\uD83D\uDE00"
        val boundary = "a".repeat(max - 1) + emoji + "tail"
        val safe = ArticleWebPolicy.sanitizeSharedText(boundary)
        assertEquals(max - 1, safe.length)
        assertEquals("a".repeat(max - 1), safe)
        assertFalse(safe.last().isHighSurrogate())
    }
}
