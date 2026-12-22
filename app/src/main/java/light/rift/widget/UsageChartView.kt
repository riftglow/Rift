package light.rift.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import light.rift.R
import light.rift.ktx.getColorAttr

/**
 * 流量柱状图（2026-11-12，0.2.21）：用量页近 7 天与最近 30 天共用。
 * 一天一根竖条，高度按当天总量占区间最大值的比例；当天琥珀色，
 * 其他天淡暖灰（284 提浅、顶部微圆角）。横轴下方补极淡日期：
 * 7 天逐日标，30 天只标起止（284）。没有数据时只画一条基线。
 * 主题安全：颜色全部取主题/资源，不写死浅色。
 */
class UsageChartView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var days: List<Pair<String, Long>> = emptyList()

    // 284：true = 逐日标日期（近 7 天）；false = 只标首尾（30 天）。
    private var labelEveryDay = false

    private val todayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.color_rift_accent)
        style = Paint.Style.FILL
    }

    private val dayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColorAttr(android.R.attr.textColorSecondary)
        // 284：90 -> 58，灰柱提浅成淡暖灰，当日琥珀更跳。
        alpha = 58
        style = Paint.Style.FILL
    }

    private val baselinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColorAttr(android.R.attr.textColorSecondary)
        alpha = 60
        style = Paint.Style.FILL
    }

    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColorAttr(android.R.attr.textColorSecondary)
        alpha = 170
        textAlign = Paint.Align.CENTER
        textSize = 9f * resources.displayMetrics.scaledDensity
    }

    private val barPath = Path()

    /** 数据：(yyyy-MM-dd, 当天上行+下行字节数），按日期升序，最后一条是今天。 */
    fun setData(days: List<Pair<String, Long>>, labelEveryDay: Boolean = false) {
        this.days = days
        this.labelEveryDay = labelEveryDay
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val density = resources.displayMetrics.density
        // 284：底部留日期行，柱子只占上方。
        val labelHeight = 14f * resources.displayMetrics.scaledDensity
        val bottom = height - labelHeight
        canvas.drawRect(0f, bottom - 1f, width.toFloat(), bottom, baselinePaint)
        if (days.isEmpty()) return
        val max = days.maxOf { it.second }.coerceAtLeast(1L)
        val gap = 2f * density
        val barWidth = (width - gap * (days.size - 1)) / days.size
        // 284：顶部微圆角 3dp（不超柱宽一半），底部保持直角贴基线。
        val radius = minOf(3f * density, barWidth / 2f)
        days.forEachIndexed { index, (_, total) ->
            val left = index * (barWidth + gap)
            val right = left + barWidth
            // 全 0 也给 2dp 高，看得出“有这一天”；最高不超过柱区 90%。
            val barHeight = if (total <= 0L) 2f * density
            else (total.toFloat() / max) * (bottom * 0.9f)
            val top = bottom - barHeight
            val r = minOf(radius, barHeight)
            barPath.reset()
            barPath.moveTo(left, bottom)
            barPath.lineTo(left, top + r)
            barPath.quadTo(left, top, left + r, top)
            barPath.lineTo(right - r, top)
            barPath.quadTo(right, top, right, top + r)
            barPath.lineTo(right, bottom)
            barPath.close()
            // 最后一条是今天。
            canvas.drawPath(barPath, if (index == days.lastIndex) todayPaint else dayPaint)
        }
        drawLabels(canvas, gap, barWidth, bottom, labelHeight)
    }

    // 284：日期标签。逐日模式每根柱下标 MM-dd、今天标「今日」；
    // 起止模式只标第一天与今天，贴边时收进画布不裁字。
    private fun drawLabels(
        canvas: Canvas, gap: Float, barWidth: Float, bottom: Float, labelHeight: Float,
    ) {
        val baseline = bottom + labelHeight - 3f * resources.displayMetrics.density
        val todayLabel = context.getString(R.string.usage_today_short)
        days.forEachIndexed { index, (date, _) ->
            val isToday = index == days.lastIndex
            if (!labelEveryDay && !isToday && index != 0) return@forEachIndexed
            val label = if (isToday) todayLabel else date.substring(5)
            val half = labelPaint.measureText(label) / 2f
            val center = index * (barWidth + gap) + barWidth / 2f
            val x = if (half * 2 >= width) width / 2f else center.coerceIn(half, width - half)
            canvas.drawText(label, x, baseline, labelPaint)
        }
    }
}
