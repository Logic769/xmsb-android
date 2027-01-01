package com.xmsb.app.ui.notification

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** 消息列表滚动恢复时序：只有适配器确认非空列表已应用后才消费恢复机会。 */
class NotificationsScrollRestoreTest {

    private val appDir: File by lazy {
        val candidates = listOf(File("."), File("app"), File("androidapp/app"))
        candidates.map { it.absoluteFile }.firstOrNull {
            File(it, "src/main/res/layout/fragment_category.xml").isFile
        } ?: error("cannot locate androidapp/app module from ${File(".").absolutePath}")
    }

    @Test
    fun emptyOrPrematureCommitDoesNotConsumeRestore_andNonEmptyCommitRestoresOnce() {
        val gate = NotificationScrollRestore()
        var restoredTo: Int? = null
        // 进程重建后先提交空列表；即便回调到达，适配器为空也不能消费恢复机会
        gate.onListCommitted(appliedCount = 0, scrollPosition = 7) { restoredTo = it }
        assertFalse(gate.isRestored)
        assertNull(restoredTo)
        // 非空数据尚未应用（adapter.itemCount==0）同样不得消费
        gate.onListCommitted(appliedCount = 0, scrollPosition = 7) { restoredTo = it }
        assertFalse(gate.isRestored)
        assertNull(restoredTo)
        // 适配器应用非空列表后才恢复，且只恢复一次
        gate.onListCommitted(appliedCount = 20, scrollPosition = 7) { restoredTo = it }
        assertTrue(gate.isRestored)
        assertEquals(7, restoredTo)
        gate.onListCommitted(appliedCount = 20, scrollPosition = 3) { restoredTo = it }
        assertEquals(7, restoredTo)
    }

    @Test
    fun zeroScrollPositionMarksRestoredWithoutScrolling() {
        val gate = NotificationScrollRestore()
        var scrollCalls = 0
        gate.onListCommitted(appliedCount = 5, scrollPosition = 0) { scrollCalls++ }
        assertTrue(gate.isRestored)
        assertEquals(0, scrollCalls)
    }

    @Test
    fun activityDefersRestoreToAdapterCommitCallback() {
        val activity = File(appDir, "src/main/java/com/xmsb/app/ui/notification/NotificationsActivity.kt").readText()
        val adapter = File(appDir, "src/main/java/com/xmsb/app/ui/notification/NotificationAdapter.kt").readText()
        assertTrue(
            "render 必须通过 submit 完成回调等待列表落地后再恢复滚动",
            activity.contains("adapter.submit(state.items, state.pendingReadIds, state.readFailures) {"),
        )
        assertTrue(
            "恢复完成标记/滚动只能在 commit 回调中基于 adapter.itemCount 触发",
            activity.contains("scrollRestore.onListCommitted(adapter.itemCount"),
        )
        assertFalse(
            "不得在 submit 同一次 render 调用内提前设置恢复完成标记",
            activity.contains("scrollRestored"),
        )
        assertTrue(
            "NotificationAdapter 必须把 onCommitted 转交给 ListAdapter.submitList 完成回调",
            adapter.contains("submitList(rows, Runnable { onCommitted() })"),
        )
    }
}
