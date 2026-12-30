package com.xmsb.app

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import coil.ImageLoader
import coil.ImageLoaderFactory
import com.xmsb.app.push.NotificationPollWorker

/**
 * 应用入口：
 * - AppContainer（Retrofit / Room / Prefs / 仓库）
 * - 后台通知轮询 Worker（每 15 分钟，KEEP 幂等；未登录时 Worker 自己跳过）
 * - Coil 全局 ImageLoaderFactory：图片统一 200ms 淡入（IT之家列表/详情图片切换的淡入观感）
 */
class App : Application(), ImageLoaderFactory {
    lateinit var container: AppContainer
        private set

    override fun onCreate() {
        super.onCreate()
        container = AppContainer(this)
        val darkMode = container.prefs.darkMode
        if (darkMode != -1) {
            AppCompatDelegate.setDefaultNightMode(
                if (darkMode == 1) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO,
            )
        }
        // 后台通知轮询（每 15 分钟，KEEP 幂等；未登录时 Worker 自己跳过）
        NotificationPollWorker.schedule(this)
    }

    /** Coil 全局淡入（crossfade(true) = 默认 200ms），列表/预览图片加载不再硬切。 */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .crossfade(true)
        .okHttpClient(container.imageHttpClient)
        .build()
}
