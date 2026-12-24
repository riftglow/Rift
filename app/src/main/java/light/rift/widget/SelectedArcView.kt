package light.rift.widget

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import androidx.core.content.ContextCompat
import light.rift.R

/**
 * 节点卡选中态左侧指示（313）：橙色弧线贴卡片左缘，中部贴边、
 * 两端向内收，比直竖条活泼；与极淡暖底一起表示选中。
 * 颜色复用开关波纹橙（夜间自动降饱和）。RTL 时镜像贴右缘。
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        // 12dp 宽内：端点中心 x=9.5dp，中部中心 x=2.2dp（左缘约 0.2dp 贴边），
        // 二次贝塞尔控制点 x = 2×2.2 − 9.5 = −5.1dp。
        val rtl = layoutDirection == LAYOUT_DIRECTION_RTL
        fun x(dp: Float): Float {
            val px = dp * density
            return if (rtl) w - px else px
        }
        val halfStroke = paint.strokeWidth / 2f
        path.reset()
        path.moveTo(x(9.5f), halfStroke)
        path.quadTo(x(-5.1f), h / 2f, x(9.5f), h - halfStroke)
        canvas.drawPath(path, paint)
    }
}
