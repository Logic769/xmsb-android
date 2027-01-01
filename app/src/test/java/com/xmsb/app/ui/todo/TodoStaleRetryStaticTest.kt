package com.xmsb.app.ui.todo

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 待办刷新失败但保留旧列表时，错误摘要本身必须保持可用重试入口。 */
class TodoStaleRetryStaticTest {

    private val appDir: File by lazy {
        val candidates = listOf(File("."), File("app"), File("androidapp/app"))
        candidates.map { it.absoluteFile }.firstOrNull {
            File(it, "src/main/res/layout/fragment_category.xml").isFile
        } ?: error("cannot locate androidapp/app module from ${File(".").absolutePath}")
    }

    @Test
    fun staleSummaryRemainsClickableRetryWhenOldListIsKept() {
        val source = File(appDir, "src/main/java/com/xmsb/app/ui/todo/TodoFragment.kt").readText()
        assertTrue(source.contains("val retryFromSummary = hasItems && state.error != null"))
        assertTrue(source.contains("b.tvTodoSummary.isClickable = retryFromSummary"))
        assertTrue(source.contains("b.tvTodoSummary.isFocusable = retryFromSummary"))
        assertTrue(source.contains("b.tvTodoSummary.setOnClickListener { viewModel.load(showLoading = false) }"))
        assertTrue("旧列表保留时错误摘要应提供可感知的点击重试提示", source.contains("点击重试"))
    }
}
