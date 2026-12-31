package com.xmsb.app.ui.common

import android.view.View
import android.widget.TextView

/** 把统一的 UiPresentation 绑定到各页面已有的状态标题/描述/重试按钮上。 */
object UiStateBinder {
    fun bind(
        titleView: TextView,
        descView: TextView,
        retryView: View?,
        presentation: UiPresentation,
        showRetry: Boolean = true,
        announcer: UiAnnouncer? = null,
    ) {
        titleView.text = presentation.title
        val desc = presentation.description
        descView.text = desc
        descView.visibility = if (desc.isBlank()) View.GONE else View.VISIBLE
        if (retryView != null) {
            retryView.visibility = if (showRetry && presentation.retryLabel != null) View.VISIBLE else View.GONE
            (retryView as? TextView)?.text = presentation.retryLabel ?: "重试"
            retryView.contentDescription = presentation.retryLabel ?: "重试"
        }
        if (announcer != null) announce(titleView, presentation, announcer)
    }

    fun announce(anchor: View, presentation: UiPresentation, announcer: UiAnnouncer) {
        val text = presentation.announcement.ifBlank { presentation.title }
        if (text.isNotBlank() && announcer.shouldAnnounce(text)) {
            anchor.contentDescription = text
            anchor.announceForAccessibility(text)
        }
    }
}
