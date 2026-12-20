package light.rift.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import light.rift.R

/**
 * 网速表盘（239 自有设计）：暖白盘面、270° 焦糖橙弧、中心数字由
 * 外层 TextView 叠放。fraction 0..1 控制进度弧；颜色取主题资源，
 * 夜间橙随 color_rift_accent 夜版降饱和。
 */
class SpeedDialView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var fraction: Float = 0f

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.color_rift_icon_tile)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.color_rift_accent)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.color_rift_card)
        style = Paint.Style.FILL
    }
    private val arcRect = RectF()

    fun setFraction(value: Float) {
        fraction = value.coerceIn(0f, 1f)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val size = minOf(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        canvas.drawCircle(cx, cy, size / 2f - 1f, facePaint)
        val stroke = size * 0.045f
        trackPaint.strokeWidth = stroke
        progressPaint.strokeWidth = stroke
        val radius = size / 2f - stroke * 1.6f
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        // 270° 弧，缺口在下方：135° 起顺时针扫 270°。
        canvas.drawArc(arcRect, 135f, 270f, false, trackPaint)
        if (fraction > 0f) {
            canvas.drawArc(arcRect, 135f, 270f * fraction, false, progressPaint)
        }
    }
}
