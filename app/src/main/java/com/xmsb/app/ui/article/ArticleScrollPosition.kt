package com.xmsb.app.ui.article

import kotlin.math.roundToInt

/**
 * 详情页滚动位置单位换算：
 * - WebView `View.getScrollY()` 是物理像素；
 * - 模板 viewport width=device-width, initial-scale=1，JS `window.scrollTo` 使用 CSS 像素（dp）；
 * - 保存/恢复统一用 CSS 像素，避免 density>1 设备旋转后偏移 density 倍。
 */
object ArticleScrollPosition {
    fun cssYFromPhysical(physicalY: Int, density: Float): Int {
        if (physicalY <= 0 || density <= 0f || !density.isFinite()) return 0
        return (physicalY / density).roundToInt().coerceAtLeast(0)
    }

    /** 在 render() 之后等 DOM/布局稳定（双 requestAnimationFrame）再恢复滚动。 */
    fun restoreScrollJs(cssY: Int): String {
        val safe = cssY.coerceAtLeast(0)
        return "requestAnimationFrame(function(){requestAnimationFrame(function(){" +
            "try{window.scrollTo(0, $safe);}catch(e){}});});"
    }
}
