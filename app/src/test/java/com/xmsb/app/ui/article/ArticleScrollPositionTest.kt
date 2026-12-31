package com.xmsb.app.ui.article

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** M2：WebView 物理像素滚动位置保存为 CSS 像素（dp），恢复在 render 后双 rAF 执行。 */
class ArticleScrollPositionTest {

    @Test
    fun physicalPixels_convertToCssPixelsByDensity() {
        // density=3 设备：物理 3000px == CSS 1000px（此前会误恢复为 3000 CSS ≈ 9000 物理像素）
        assertEquals(1000, ArticleScrollPosition.cssYFromPhysical(3000, 3f))
        assertEquals(1000, ArticleScrollPosition.cssYFromPhysical(2750, 2.75f))
        assertEquals(500, ArticleScrollPosition.cssYFromPhysical(1000, 2f))
        assertEquals(0, ArticleScrollPosition.cssYFromPhysical(0, 3f))
    }

    @Test
    fun negativeOrInvalidDensity_isSafeZero() {
        assertEquals(0, ArticleScrollPosition.cssYFromPhysical(-120, 3f))
        assertEquals(0, ArticleScrollPosition.cssYFromPhysical(300, 0f))
        assertEquals(0, ArticleScrollPosition.cssYFromPhysical(300, -1f))
        assertEquals(0, ArticleScrollPosition.cssYFromPhysical(300, Float.NaN))
    }

    @Test
    fun restoreJs_waitsForTwoAnimationFrames_andClampsNegative() {
        val js = ArticleScrollPosition.restoreScrollJs(1000)
        assertTrue(js.contains("requestAnimationFrame"))
        assertTrue(js.indexOf("requestAnimationFrame") < js.indexOf("window.scrollTo(0, 1000)"))
        assertTrue(js.contains("window.scrollTo(0, 1000)"))
        val clamped = ArticleScrollPosition.restoreScrollJs(-50)
        assertFalse(clamped.contains("-50"))
        assertTrue(clamped.contains("window.scrollTo(0, 0)"))
    }
}
