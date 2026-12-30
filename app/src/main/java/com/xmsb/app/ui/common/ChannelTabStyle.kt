package com.xmsb.app.ui.common

import android.widget.TextView
import com.flyco.tablayout.SlidingTabLayout

/**
 * IT之家频道条选中态：选中页签文字放大 1.2 倍，未选中恢复 1.0；
 * 只改变绘制缩放（pivot 居中），不影响 Flyco 的宽度测量与指示器计算。
 */
fun scaleSelectedTab(bar: SlidingTabLayout, selected: Int) {
    for (i in 0 until bar.tabCount) {
        val title: TextView = bar.getTitleView(i) ?: continue
        val scale = if (i == selected) 1.2f else 1f
        title.scaleX = scale
        title.scaleY = scale
    }
}
