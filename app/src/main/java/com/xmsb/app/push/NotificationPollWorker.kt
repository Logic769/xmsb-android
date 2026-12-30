package com.xmsb.app.push

import android.content.Context
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.xmsb.app.App
import java.util.concurrent.TimeUnit

/**
 * 后台通知轮询（一期推送，零服务端改动）：
 * - WorkManager 周期任务（≥15 分钟，系统受 Doze/厂商省电影响不承诺即时）
 * - 未登录 / 被账号偏好关闭消息推送 / 未授予通知权限 → 直接跳过（不更新基线，授权或开启后下次能补发）
 * - 拉 GET /v1/notifications?unread_only=true，用通知 id（自增）判断新增：比上次基线 id 大的才是新通知；
 *   首次运行（基线 0）取全部通知的最新 id 作基线、不发通知，避免一登录就把历史未读全部弹出来
 * - 拉取失败静默结束（不重试，避免后端不可用时叠加请求）
 */
class NotificationPollWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val app = applicationContext as? App ?: return Result.success()
        val c = app.container
        if (!c.authRepository.isLoggedIn) return Result.success()
        // 临时密码未改：后端只放行改密接口，不拉偏好/通知（否则 403）
        if (c.authRepository.currentUser()?.mustChangePassword == true) return Result.success()
        if (!Notifier.canPost(applicationContext)) return Result.success()

        // 以后端账号偏好为准（网页端可能改过）；读取失败时沿用本地镜像
        c.meRepository.preferences().onSuccess { p ->
            c.prefs.pushEnabled = p.pushEnabled
        }
        if (!c.prefs.pushEnabled) return Result.success()

        val lastId = c.prefs.notifyLastId
        if (lastId == 0L) {
            // 首次建立基线：取「全部通知」里最新一条的 id（只看未读会在全已读时得到 0，
            // 下一条真正的新通知就会被当成基线吞掉）；一条通知都没有则记 -1，后续首条新通知可正常提醒。
            val latest = c.meRepository.notifications(limit = 1, unreadOnly = false).getOrNull()
                ?: return Result.success()
            val newest = latest.items.maxOfOrNull { it.id } ?: 0L
            c.prefs.notifyLastId = if (newest > 0L) newest else -1L
            c.prefs.notifyLastUnread = latest.unread
            return Result.success()
        }
        val page = c.meRepository.notifications(limit = 20, unreadOnly = true).getOrNull()
            ?: return Result.success()
        val items = page.items
        val maxId = items.maxOfOrNull { it.id } ?: 0L
        val baseline = lastId.coerceAtLeast(0L)
        val fresh = items
            .filter { !it.read && it.id > baseline }
            .sortedByDescending { it.id }
            .take(MAX_NOTIFY_PER_RUN)
        fresh.forEach { Notifier.notifyItem(applicationContext, it) }
        if (maxId > 0L && maxId > baseline) c.prefs.notifyLastId = maxId
        c.prefs.notifyLastUnread = page.unread
        return Result.success()
    }

    companion object {
        const val UNIQUE_NAME = "xmsb_notification_poll"
        private const val MAX_NOTIFY_PER_RUN = 5

        fun schedule(context: Context) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.CONNECTED)
                .build()
            val request = PeriodicWorkRequestBuilder<NotificationPollWorker>(15, TimeUnit.MINUTES)
                .setConstraints(constraints)
                .build()
            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    UNIQUE_NAME,
                    ExistingPeriodicWorkPolicy.KEEP,
                    request,
                )
            }
        }
    }
}
