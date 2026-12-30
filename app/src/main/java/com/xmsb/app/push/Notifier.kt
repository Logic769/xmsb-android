package com.xmsb.app.push

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.xmsb.app.R
import com.xmsb.app.data.model.NotificationItem
import com.xmsb.app.ui.article.ArticleActivity

/**
 * 本地通知（一期推送）：WorkManager 后台轮询发现新未读时调用。
 * - 渠道：xmsb_messages（IMPORTANCE_HIGH）
 * - 点击直达对应公告详情（无 article_id 时退化为原文链接）
 * - Android 13+ 未授予 POST_NOTIFICATIONS 时静默跳过（不抛异常）
 */
object Notifier {

    const val CHANNEL_ID = "xmsb_messages"
    const val EXTRA_NOTIFICATION_ID = "xmsb_notification_id"
    private const val CHANNEL_NAME = "消息通知"

    fun ensureChannel(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_HIGH,
        ).apply {
            description = "新分析出的项目申报类公告提醒"
        }
        nm.createNotificationChannel(channel)
    }

    /** 当前是否允许发通知（系统开关 + Android 13+ 运行时权限）。 */
    fun canPost(context: Context): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }
        return NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    fun notifyItem(context: Context, item: NotificationItem) {
        if (!canPost(context)) return
        ensureChannel(context)

        val articleId = item.articleId.orEmpty()
        val url = item.url.orEmpty()
        val intent: Intent = if (articleId.isNotBlank()) {
            ArticleActivity.intent(context, articleId)
        } else if (url.startsWith("http://") || url.startsWith("https://")) {
            Intent(Intent.ACTION_VIEW, Uri.parse(url))
        } else {
            return
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        // 通知在详情页打开时一并把该条通知标为已读（ArticleActivity 读取后调 /read）
        intent.putExtra(EXTRA_NOTIFICATION_ID, item.id)
        val immutable = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0
        val pi = PendingIntent.getActivity(
            context,
            item.id.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or immutable,
        )

        val body = listOf(item.title.trim(), item.message.trim())
            .filter { it.isNotEmpty() }
            .joinToString("\n")
        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_bell)
            .setContentTitle("申报助手 · 新公告提醒")
            .setContentText(item.title.ifBlank { item.message })
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pi)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .build()
        try {
            NotificationManagerCompat.from(context).notify(item.id.toInt(), notification)
        } catch (e: SecurityException) {
            // 通知权限在检查之后被撤销：忽略
        }
    }
}
