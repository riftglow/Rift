package light.rift.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import light.rift.R
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 节点卡选中态左侧指示（313 弧线，314 贴边，315 两端收尖，
 * 316 包角加大）：橙色带顺卡片左缘圆角走，外缘与卡片边缘齐平；
 * 中间粗 4dp，往两端沿弧渐细到尖，像边框被点亮一段后自然
 * 收掉（驿站样式，包角 75° 对照驿站弧度）。
 * 颜色复用开关波纹橙（夜间自动降饱和）。RTL 时镜像贴右缘。
 */
class SelectedArcView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.color_rift_power_halo)
    }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        // 卡片圆角 18dp（layout_profile cardCornerRadius）。中心线是
        // 半径 16dp 的同心弧（圆心 (18,18)），满粗 4dp 时外缘贴卡片
        // 边、内缘在 4dp 处；两端包住上下圆角各 75°（316 由 60°
        // 加大，弧更长更弯），端点 x≈13.9dp，收在 15dp 宽内。
        // 卡片异常矮时半径按半高收，不画出卡外。
        val corner = min(18f * density, h / 2f)
        val r = corner - 2f * density
        if (r <= 0f) return
        // 沿中心线采样：下圆角 105°→180°、左缘直线、上圆角
        // 180°→255°。粗细按距最近一端的弧长渐变：端点 0（尖），
        // 走满 TAPER 后到满粗 4dp，中间段保持满粗。
        val taper = 16f * density
        val maxHalf = 2f * density
        val pts = ArrayList<FloatArray>()
        val arcLen = r * (Math.PI * 5 / 12).toFloat() // 75° 弧长
        val straight = h - 2f * corner
        val total = arcLen * 2f + straight
        fun add(cx: Float, cy: Float, nx: Float, ny: Float, dist: Float) {
            val t = min(dist, total - dist) / taper
            val half = maxHalf * min(1f, t)
            pts.add(floatArrayOf(cx, cy, nx, ny, half))
        }
        val steps = 30
        for (i in 0..steps) { // 下圆角
            val a = Math.toRadians((105f + 75f * i / steps).toDouble())
            add(
                corner + r * cos(a).toFloat(), h - corner + r * sin(a).toFloat(),
                cos(a).toFloat(), sin(a).toFloat(), arcLen * i / steps
            )
        }
        val lineSteps = maxOf(1, (straight / (4f * density)).toInt())
        for (i in 1 until lineSteps) { // 左缘直线
            val y = h - corner - straight * i / lineSteps
            add(corner - r, y, -1f, 0f, arcLen + straight * i / lineSteps)
        }
        for (i in 0..steps) { // 上圆角
            val a = Math.toRadians((180f + 75f * i / steps).toDouble())
            add(
                corner + r * cos(a).toFloat(), corner + r * sin(a).toFloat(),
                cos(a).toFloat(), sin(a).toFloat(),
                arcLen + straight + arcLen * i / steps
            )
        }
        // 外缘自下而上、内缘自上而下围成一条渐细的带。
        path.reset()
        pts.forEachIndexed { i, p ->
            val x = p[0] + p[2] * p[4]
            val y = p[1] + p[3] * p[4]
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        for (i in pts.indices.reversed()) {
            val p = pts[i]
            path.lineTo(p[0] - p[2] * p[4], p[1] - p[3] * p[4])
        }
        path.close()
        if (layoutDirection == LAYOUT_DIRECTION_RTL) {
            canvas.save()
            canvas.scale(-1f, 1f, w / 2f, 0f)
            canvas.drawPath(path, paint)
            canvas.restore()
        } else {
            canvas.drawPath(path, paint)
        }
    }
}
