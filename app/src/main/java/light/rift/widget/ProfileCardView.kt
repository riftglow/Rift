package light.rift.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import androidx.core.content.ContextCompat
import com.google.android.material.card.MaterialCardView
import light.rift.R
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * 节点卡（313 选中弧线，314 贴边，315 两端收尖，316 包角加大，
 * 317 修转角缝）：选中态左侧橙色带顺卡片左缘圆角走，像边框被
 * 点亮一段，中间粗 4dp、两端渐细收尖（驿站样式，包角 75°）。
 * 颜色复用开关波纹橙（夜间自动降饱和）。RTL 时镜像贴右缘。
 *
 * 317 两处根源修复：
 * ① 收尖只收内缘——旧版以中心线对称收尖，外缘随之往内退，
 *    转角处与卡片边缘之间留出月牙缝（越靠近尖越宽）；现在
 *    外缘钉死在卡片边界上，厚度靠内缘外移收掉，尖落在边界上。
 * ② 弧画在卡片前景层（onDrawForeground，描边之后）——旧版是
 *    子 View，MaterialCardView 的 1dp 描边在前景层后画，会盖住
 *    弧的外侧 1dp，看着像没贴边；现在弧盖住该段描边。
 * 代价：弧在 ripple 之上，点按波纹在左缘一小段会被弧盖住，
 * 选中卡本就橙色，几乎看不出。
 */
class ProfileCardView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : MaterialCardView(context, attrs, defStyleAttr) {

    var selectedArc: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = ContextCompat.getColor(context, R.color.color_rift_power_halo)
    }
    private val path = Path()

    override fun onDrawForeground(canvas: Canvas) {
        super.onDrawForeground(canvas)
        if (!selectedArc) return
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        // 卡片圆角 18dp（layout_profile cardCornerRadius）。外缘是
        // 半径 18dp 的卡片边界本身；内缘半径 = 18dp - 厚度，厚度
        // 中间 4dp、往两端沿弧渐细到 0（尖落在边界上）。两端包住
        // 上下圆角各 75°，端点 x≈13.3dp。卡片异常矮时半径按半高
        // 收，不画出卡外。
        val corner = min(18f * density, h / 2f)
        if (corner <= 0f) return
        val taper = 16f * density
        val maxThick = 4f * density
        val arcLen = corner * (Math.PI * 5 / 12).toFloat() // 75° 弧长
        val straight = h - 2f * corner
        val total = arcLen * 2f + straight
        // 采样点：外缘点 + 法线 + 厚度。内缘点 = 外缘点 - 法线*厚度。
        val pts = ArrayList<FloatArray>()
        fun add(ox: Float, oy: Float, nx: Float, ny: Float, dist: Float) {
            val t = min(dist, total - dist) / taper
            val thick = maxThick * min(1f, t)
            pts.add(floatArrayOf(ox, oy, nx, ny, thick))
        }
        val steps = 48
        for (i in 0..steps) { // 下圆角 105°→180°
            val a = Math.toRadians((105f + 75f * i / steps).toDouble())
            val nx = cos(a).toFloat()
            val ny = sin(a).toFloat()
            add(corner + corner * nx, h - corner + corner * ny, nx, ny, arcLen * i / steps)
        }
        val lineSteps = maxOf(1, (straight / (4f * density)).toInt())
        for (i in 1 until lineSteps) { // 左缘直线
            val y = h - corner - straight * i / lineSteps
            add(0f, y, -1f, 0f, arcLen + straight * i / lineSteps)
        }
        for (i in 0..steps) { // 上圆角 180°→255°
            val a = Math.toRadians((180f + 75f * i / steps).toDouble())
            val nx = cos(a).toFloat()
            val ny = sin(a).toFloat()
            add(
                corner + corner * nx, corner + corner * ny, nx, ny,
                arcLen + straight + arcLen * i / steps
            )
        }
        // 外缘自下而上、内缘自上而下围成一条渐细的带。
        path.reset()
        pts.forEachIndexed { i, p ->
            if (i == 0) path.moveTo(p[0], p[1]) else path.lineTo(p[0], p[1])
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
