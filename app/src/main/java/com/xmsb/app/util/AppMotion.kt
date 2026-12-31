package com.xmsb.app.util

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.provider.Settings

/** 系统动画关闭（开发者选项动画时长 0）时跳过装饰性动画，避免闪烁/无效等待。 */
object AppMotion {
    fun animationsEnabled(context: Context): Boolean {
        val scale = runCatching {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f,
            )
        }.getOrDefault(1f)
        if (scale <= 0f) return false
        return Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled()
    }
}
