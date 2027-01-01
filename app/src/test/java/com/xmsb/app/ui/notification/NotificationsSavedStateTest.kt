package com.xmsb.app.ui.notification

import androidx.lifecycle.SavedStateHandle
import com.xmsb.app.TestSupport
import com.xmsb.app.TestSupport.awaitUntil
import com.xmsb.app.data.local.FakeSharedPreferences
import com.xmsb.app.data.local.Prefs
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.data.repo.MeRepository
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** WP6：Notifications SavedStateHandle 恢复/保存列表滚动位置。 */
class NotificationsSavedStateTest {

    private val json = TestSupport.json

    private fun item(id: Long) = NotificationItem(
        id = id,
        articleId = "a$id",
        title = "消息 $id",
        message = "内容 $id",
        createdAt = "2026-12-31 10:00:00",
        read = false,
    )

    @Test
    fun scrollPositionRestoresAndPersists_acrossViewModelRecreation() = runBlocking {
        val scope = TestSupport.newScope()
        try {
            val api = TestSupport.apiProxy { name, _ ->
                assertEquals("notifications", name)
                TestSupport.okWithMeta(listOf(item(1), item(2)), 2, 2)
            }
            val prefs = Prefs(FakeSharedPreferences().prefs)
            val repo = MeRepository(api, json)
            val handle = SavedStateHandle(mapOf("notifications_scroll_position" to 7))
            val vm = NotificationsViewModel(repo, prefs, { scope }, handle)
            assertEquals(7, vm.state.value.scrollPosition)
            awaitUntil { vm.state.value.items.size == 2 && !vm.state.value.loading }
            assertEquals(7, vm.state.value.scrollPosition)

            vm.setScrollPosition(3)
            assertEquals(3, vm.state.value.scrollPosition)
            assertEquals(3, handle.get<Int>("notifications_scroll_position"))

            vm.setScrollPosition(-5)
            assertEquals(0, vm.state.value.scrollPosition)
            assertEquals(0, handle.get<Int>("notifications_scroll_position"))

            vm.setScrollPosition(4)
            val recreated = NotificationsViewModel(repo, prefs, { scope }, handle)
            awaitUntil { recreated.state.value.items.size == 2 && !recreated.state.value.loading }
            assertEquals(4, recreated.state.value.scrollPosition)
        } finally {
            scope.cancel()
        }
    }
}
