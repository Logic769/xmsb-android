package com.xmsb.app.ui.common

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.xmsb.app.R
import com.xmsb.app.util.ScoreLevel
import com.xmsb.app.util.dp
import com.xmsb.app.util.valueLevel

/**
 * 价值徽标：显示「价值 N」，颜色优先按服务端 value_band，缺失时绿 ≥80 / 橙 ≥60 / 红 <60。
 * 外形照 IT之家 BorderTextView 小标签：圆角 3dp、10sp、加粗；无分数时隐藏。
 */
fun applyValueBadge(tv: TextView, percent: Int?, valueBand: String? = null) {
    if (percent == null) {
        tv.visibility = View.GONE
        return
    }
    tv.visibility = View.VISIBLE
    val ctx = tv.context
    val (fgRes, bgRes) = when (valueLevel(percent, valueBand)) {
        ScoreLevel.HIGH -> R.color.score_high to R.color.score_high_bg
        ScoreLevel.MEDIUM -> R.color.score_medium to R.color.score_medium_bg
        ScoreLevel.LOW, null -> R.color.score_low to R.color.score_low_bg
    }
    tv.text = "价值 $percent"
    tv.setTextColor(ContextCompat.getColor(ctx, fgRes))
    tv.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
    tv.background = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(3f)
        setColor(ContextCompat.getColor(ctx, bgRes))
    }
}
