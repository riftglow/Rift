package light.rift.widget

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.SweepGradient
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import light.rift.R
import kotlin.math.cos
import kotlin.math.sin

/**
 * 网速表盘（242 重做）：粗弧渐变（深焦糖→焦糖橙→亮橙）+ 刻度环 +
 * 指针随实时速度摆动，暖白盘面，中心数字由外层 TextView 叠在
 * 轴心下方。fraction 0..1（调用方按 mbps/(mbps+50) 对数感缩放），
 * setFraction 带 500ms 减速动画，指针摆动不跳格。
 */
class SpeedDialView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr) {

    private var fraction: Float = 0f
    private var animator: ValueAnimator? = null

    private val accent = context.getColor(R.color.color_rift_accent)
    private val accentDark = context.getColor(R.color.color_rift_accent_dark)
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.color_rift_icon_tile)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.color_rift_icon_tile)
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val tickActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accent
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val needlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentDark
        style = Paint.Style.FILL
    }
    private val hubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = accentDark
        style = Paint.Style.FILL
    }
    private val hubDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.color_rift_card)
        style = Paint.Style.FILL
    }
    private val facePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.color_rift_card)
        style = Paint.Style.FILL
    }
    private val arcRect = RectF()
    private val needlePath = Path()

    fun setFraction(value: Float) {
        val target = value.coerceIn(0f, 1f)
        animator?.cancel()
        if (target == fraction) return
        animator = ValueAnimator.ofFloat(fraction, target).apply {
            duration = 500
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                fraction = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val size = minOf(width, height).toFloat()
        val cx = width / 2f
        val cy = height / 2f
        canvas.drawCircle(cx, cy, size / 2f - 1f, facePaint)

        val stroke = size * 0.07f
        val radius = size / 2f - stroke * 1.15f
        arcRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        trackPaint.strokeWidth = stroke
        progressPaint.strokeWidth = stroke
        // 270° 弧，缺口在下方：135° 起顺时针扫 270°。
        canvas.drawArc(arcRect, 135f, 270f, false, trackPaint)
        if (fraction > 0f) {
            // 渐变沿弧向亮：SweepGradient 自 3 点钟起，旋转到弧起点；
            // 270° 占整圈 0.75，之后保持亮端色不回卷。
            val bright = blend(accent, Color.WHITE, 0.35f)
            val gradient = SweepGradient(
                cx, cy,
                intArrayOf(accentDark, accent, bright, bright),
                floatArrayOf(0f, 0.38f, 0.75f, 1f),
            )
            gradient.setLocalMatrix(Matrix().apply { setRotate(135f, cx, cy) })
            progressPaint.shader = gradient
            canvas.drawArc(arcRect, 135f, 270f * fraction, false, progressPaint)
            progressPaint.shader = null
        }

        // 刻度环：弧内侧 41 格，主刻度每 5 格加长加粗；
        // 已扫过的刻度染焦糖橙，未扫的保持灰。
        val tickOuter = radius - stroke * 0.85f
        for (i in 0..40) {
            val f = i / 40f
            val angle = Math.toRadians((135f + 270f * f).toDouble())
            val major = i % 5 == 0
            val len = size * if (major) 0.045f else 0.026f
            val paint = if (f < fraction || fraction >= 1f) tickActivePaint else tickPaint
            paint.strokeWidth = size * if (major) 0.011f else 0.007f
            canvas.drawLine(
                cx + (tickOuter - len) * cos(angle).toFloat(),
                cy + (tickOuter - len) * sin(angle).toFloat(),
                cx + tickOuter * cos(angle).toFloat(),
                cy + tickOuter * sin(angle).toFloat(),
                paint,
            )
        }

        // 指针：锥形针身指向当前刻度，轴心双圆压住针根。
        val needleAngle = Math.toRadians((135f + 270f * fraction).toDouble())
        val dirX = cos(needleAngle).toFloat()
        val dirY = sin(needleAngle).toFloat()
        val tipR = tickOuter - size * 0.055f
        val baseHalf = size * 0.02f
        needlePath.reset()
        needlePath.moveTo(cx + tipR * dirX, cy + tipR * dirY)
        needlePath.lineTo(cx - baseHalf * dirY, cy + baseHalf * dirX)
        needlePath.lineTo(cx - size * 0.045f * dirX, cy - size * 0.045f * dirY)
        needlePath.lineTo(cx + baseHalf * dirY, cy - baseHalf * dirX)
        needlePath.close()
        canvas.drawPath(needlePath, needlePaint)
        canvas.drawCircle(cx, cy, size * 0.038f, hubPaint)
        canvas.drawCircle(cx, cy, size * 0.016f, hubDotPaint)
    }

    private fun blend(from: Int, to: Int, ratio: Float): Int {
        fun channel(a: Int, b: Int) = (a + (b - a) * ratio).toInt().coerceIn(0, 255)
        return Color.rgb(
            channel(Color.red(from), Color.red(to)),
            channel(Color.green(from), Color.green(to)),
            channel(Color.blue(from), Color.blue(to)),
        )
    }
}
