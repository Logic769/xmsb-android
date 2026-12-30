package com.xmsb.app.ui.admin.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import com.xmsb.app.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min

/** 成功率高环：输入已是 0-100，不再乘 100；非法值夹取为 0。 */
class AdminSuccessRingView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var rate: Float = 0f
    private var percentText: String = "0%"
    private val density = resources.displayMetrics.density
    private val ringStroke = 10f * density
    private val ringRect = RectF()

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ringStroke
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.chip_stroke)
    }
    private val arcPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = ringStroke
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.ithome_red)
    }
    private val percentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = sp(22f)
        typeface = Typeface.DEFAULT_BOLD
        color = ContextCompat.getColor(context, R.color.core_text)
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = sp(11f)
        color = ContextCompat.getColor(context, R.color.chart_axis_text)
    }

    fun setRate(value: Double) {
        val safe = if (value.isNaN() || value.isInfinite()) 0.0 else value.coerceIn(0.0, 100.0)
        rate = safe.toFloat()
        percentText = formatPercent(safe)
        contentDescription = "任务成功率 $percentText"
        invalidate()
    }

    private fun formatPercent(value: Double): String {
        val rounded = Math.round(value * 10.0) / 10.0
        val roundedInt = Math.round(rounded)
        return if (abs(rounded - roundedInt.toDouble()) < 0.05) {
            "$roundedInt%"
        } else {
            String.format(Locale.US, "%.1f%%", rounded)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w / 2f
        val cy = h / 2f
        val radius = maxOf(1f, min(w, h) / 2f - ringStroke / 2f - 1f)
        ringRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(ringRect, 0f, 360f, false, trackPaint)
        if (rate > 0f) {
            canvas.drawArc(ringRect, -90f, 360f * (rate / 100f), false, arcPaint)
        }

        val percentHalf = (percentPaint.descent() - percentPaint.ascent()) / 2f
        val labelHalf = (labelPaint.descent() - labelPaint.ascent()) / 2f
        val gap = 3f * density
        val totalHeight = percentHalf * 2f + gap + labelHalf * 2f
        var top = cy - totalHeight / 2f
        canvas.drawText(percentText, cx, top - percentPaint.ascent(), percentPaint)
        top += percentHalf * 2f + gap
        canvas.drawText("成功率", cx, top - labelPaint.ascent(), labelPaint)
    }

    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
}
