package com.xmsb.app.ui.admin.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import androidx.core.content.ContextCompat
import com.xmsb.app.R
import kotlin.math.max
import kotlin.math.min

/**
 * 轻量文章趋势折线图（自绘，不引入图表库）。
 * 处理空数据、单点、全 0 与除零；点很多（如 90 天）时只画折线，避免圆点密集。
 */
class AdminTrendChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var labels: List<String> = emptyList()
    private var values: List<Int> = emptyList()
    private val linePath = Path()
    private val labelIndices = IntArray(5)

    private val density = resources.displayMetrics.density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(0.5f)
        color = ContextCompat.getColor(context, R.color.line)
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(1.8f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = ContextCompat.getColor(context, R.color.ithome_red)
    }
    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.ithome_red)
    }
    private val axisPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(11f)
        color = ContextCompat.getColor(context, R.color.chart_axis_text)
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(11f)
        color = ContextCompat.getColor(context, R.color.chart_axis_text)
    }

    fun setData(labels: List<String>, values: List<Int>) {
        val size = min(labels.size, values.size)
        this.labels = if (size > 0) labels.subList(0, size).toList() else emptyList()
        this.values = if (size > 0) values.subList(0, size).map { it.coerceAtLeast(0) } else emptyList()
        contentDescription = if (this.values.isEmpty()) {
            "文章趋势图，暂无数据"
        } else {
            "文章趋势图，共 ${this.values.size} 天，峰值 ${this.values.maxOrNull() ?: 0} 篇"
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val plotLeft = dp(12f)
        val plotRight = max(plotLeft + 1f, w - dp(12f))
        val plotTop = dp(24f)
        val plotBottom = max(plotTop + 1f, h - dp(26f))
        val plotWidth = max(1f, plotRight - plotLeft)
        val plotHeight = max(1f, plotBottom - plotTop)
        val n = values.size

        if (n == 0) {
            hintPaint.textAlign = Paint.Align.CENTER
            canvas.drawText("暂无趋势数据", w / 2f, plotTop + plotHeight / 2f, hintPaint)
            return
        }

        val maxValue = values.maxOrNull() ?: 0
        val allZero = maxValue <= 0
        // 全 0 时用 1 作分母，折线贴底但不除零。
        val yMax = if (allZero) 1f else maxValue.toFloat()

        hintPaint.textAlign = Paint.Align.LEFT
        val hintText = if (allZero) "近 $n 天暂无文章发布" else "峰值 $maxValue 篇"
        canvas.drawText(hintText, plotLeft, dp(13f), hintPaint)

        for (i in 0..2) {
            val y = plotBottom - plotHeight * i / 2f
            canvas.drawLine(plotLeft, y, plotRight, y, gridPaint)
        }

        fun xAt(index: Int): Float {
            if (n == 1) return plotLeft + plotWidth / 2f
            return plotLeft + plotWidth * index.toFloat() / (n - 1).toFloat()
        }
        fun yAt(value: Int): Float {
            return plotBottom - plotHeight * (value.coerceAtLeast(0).toFloat() / yMax)
        }

        if (n >= 2) {
            linePath.reset()
            for (i in 0 until n) {
                val x = xAt(i)
                val y = yAt(values[i])
                if (i == 0) linePath.moveTo(x, y) else linePath.lineTo(x, y)
            }
            canvas.drawPath(linePath, linePaint)
        }
        if (n <= 31) {
            val radius = if (n == 1) dp(4f) else dp(2.6f)
            for (i in 0 until n) {
                canvas.drawCircle(xAt(i), yAt(values[i]), radius, pointPaint)
            }
        }

        val labelCount = min(5, n)
        val indexCount: Int
        if (labelCount == 1) {
            labelIndices[0] = 0
            indexCount = 1
        } else {
            var count = 0
            var last = -1
            for (k in 0 until labelCount) {
                val index = k * (n - 1) / (labelCount - 1)
                if (index != last) {
                    labelIndices[count++] = index
                    last = index
                }
            }
            indexCount = count
        }
        axisPaint.textAlign = Paint.Align.CENTER
        val labelBaseline = min(h - dp(6f), plotBottom + dp(17f))
        for (pos in 0 until indexCount) {
            val index = labelIndices[pos]
            val label = labels.getOrElse(index) { "" }
            val half = axisPaint.measureText(label) / 2f
            val lo = half + dp(2f)
            val hi = max(lo, w - half - dp(2f))
            val x = xAt(index).coerceIn(lo, hi)
            canvas.drawText(label, x, labelBaseline, axisPaint)
        }
    }

    private fun dp(value: Float): Float = value * density
    private fun sp(value: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, value, resources.displayMetrics)
}
