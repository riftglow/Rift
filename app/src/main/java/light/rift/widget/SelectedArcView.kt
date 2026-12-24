package light.rift.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import light.rift.R
import kotlin.math.min

/**
 * 节点卡选中态左侧指示（313 弧线，314 改贴边）：橙色弧顺卡片
 * 左缘圆角走——中心线是卡片边框内缩半个线宽的同心弧，外缘与
 * 卡片边缘齐平，两端包住上下圆角各 60°，像边框被点亮一段；
 * 与极淡暖底一起表示选中。颜色复用开关波纹橙（夜间自动降饱和）。
 * RTL 时镜像贴右缘。
 */
class SelectedArcView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * density
        strokeCap = Paint.Cap.ROUND
        color = ContextCompat.getColor(context, R.color.color_rift_power_halo)
    }
    private val path = Path()
    private val oval = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        // 卡片圆角 18dp（layout_profile cardCornerRadius）；中心线半径
        // = 18 − 半线宽 2 = 16dp，圆心仍在 (18, 18)，外缘贴卡片边。
        // 卡片异常矮时半径按半高收，不画出卡外。
        val corner = min(18f * density, h / 2f)
        val halfStroke = paint.strokeWidth / 2f
        val r = corner - halfStroke
        if (r <= 0f) return
        // 自下而上画，两段圆角弧 sweep 均为正：下圆角 120°→180°、
        // 左缘直线、上圆角 180°→240°。端点 x = 18 − 16×0.5 = 10dp，
        // 圆头半径 2dp 正好收在 12dp 宽内。
        path.reset()
        oval.set(corner - r, h - corner - r, corner + r, h - corner + r)
        path.arcTo(oval, 120f, 60f, true)
        path.lineTo(corner - r, corner)
        oval.set(corner - r, corner - r, corner + r, corner + r)
        path.arcTo(oval, 180f, 60f, false)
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
