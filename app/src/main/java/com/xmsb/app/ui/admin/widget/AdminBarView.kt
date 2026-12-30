package com.xmsb.app.ui.admin.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import com.xmsb.app.R
import kotlin.math.min

/** 分类分布横条：fraction 为相对当前最多分类的比例（0-1）。 */
class AdminBarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var fraction: Float = 0f
    private val rect = RectF()
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.content_foreground)
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.ithome_red)
    }

    fun setFraction(value: Float) {
        fraction = if (value.isNaN()) 0f else value.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val radius = h / 2f
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, radius, radius, trackPaint)
        val fillWidth = w * fraction
        if (fillWidth > 0f) {
            rect.set(0f, 0f, fillWidth, h)
            val fillRadius = min(radius, fillWidth / 2f)
            canvas.drawRoundRect(rect, fillRadius, fillRadius, fillPaint)
        }
    }
}
