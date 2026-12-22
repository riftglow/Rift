package light.rift.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import android.widget.EditText
import kotlin.math.max

/**
 * 源码编辑器行号栏（288 自绘）：EditorKit 2.6.0 的 lineNumbers
 * 插件在真机上把行号字号放大数倍（1/2/3/4 挤叠、左缘被卡片
 * 裁掉半截），且插件会改写编辑器 padding 与卡片内缩打架。
 * 改为独立行号栏贴在编辑器左侧：宽度按最大行号位数自适应，
 * 数字右对齐、右侧极淡分割线，当前行焦糖色。滚动/改字/光标
 * 移动靠编辑器 OnDraw 同步重绘，不抢编辑器任何 padding。
 * 编辑器横向滚动不折行，视觉行即逻辑行，行号一一对应。
 */
class EditorGutterView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var editor: EditText? = null

    private val numberPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.MONOSPACE
    }
    private val currentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.MONOSPACE
    }
    private val dividerPaint = Paint()

    // 上次同步状态：滚动/当前行/总行数没变就不重绘，
    // 否则 OnDraw 无条件 invalidate 会 vsync 空转耗电。
    private var lastScrollY = Int.MIN_VALUE
    private var lastCurrentLine = -1
    private var lastLineCount = -1
    private var lastDigits = 2

    /** 绑定编辑器并同步重绘；字号/颜色由调用方按昼夜配。 */
    fun bind(editor: EditText) {
        this.editor = editor
        editor.viewTreeObserver.addOnDrawListener {
            if (!isShown) return@addOnDrawListener
            val layout = editor.layout ?: return@addOnDrawListener
            val currentLine = layout.getLineForOffset(
                editor.selectionStart.coerceIn(0, editor.text.length)
            )
            if (editor.scrollY == lastScrollY &&
                currentLine == lastCurrentLine &&
                layout.lineCount == lastLineCount
            ) return@addOnDrawListener
            lastScrollY = editor.scrollY
            lastCurrentLine = currentLine
            lastLineCount = layout.lineCount
            // 位数跨档（99→100 行）宽度要跟着长，draw 中
            // 不能直接 requestLayout，post 到下一帧。
            val digits = max(2, layout.lineCount.toString().length)
            if (digits != lastDigits) {
                lastDigits = digits
                post { requestLayout() }
            }
            invalidate()
        }
        invalidate()
    }

    fun setColors(numberColor: Int, currentColor: Int, dividerColor: Int) {
        numberPaint.color = numberColor
        currentPaint.color = currentColor
        dividerPaint.color = dividerColor
        invalidate()
    }

    fun setTextSizePx(px: Float) {
        numberPaint.textSize = px
        currentPaint.textSize = px
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        // 按文本逻辑行数算位数，不依赖 layout 是否就绪：
        // 源码容器初始 GONE、首次测量 layout 为 null 时，
        // 存量 >99 行配置也不能按 2 位定宽被裁。
        val lineCount = editor?.let { edit ->
            edit.layout?.lineCount
                ?: (edit.text.count { it == '\n' } + 1)
        } ?: 1
        val digits = max(2, lineCount.toString().length)
        lastDigits = digits
        val digitWidth = numberPaint.measureText("0")
        // 左 10dp 呼吸 + 数字 + 右 8dp 与分割线隔开。
        val desired = (18 * density + digitWidth * digits).toInt()
        setMeasuredDimension(
            resolveSize(desired, widthMeasureSpec),
            resolveSize(0, heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val edit = editor ?: return
        val layout = edit.layout ?: return
        val density = resources.displayMetrics.density
        val textRight = width - 8 * density
        // 分割线贴右缘，与编辑器正文隔开。
        canvas.drawLine(
            width - 1f, 0f, width - 1f, height.toFloat(), dividerPaint,
        )
        val currentLine = layout.getLineForOffset(
            edit.selectionStart.coerceIn(0, edit.text.length)
        )
        val lineHeight = edit.lineHeight.coerceAtLeast(1)
        // 只画可见区间，大配置不逐行算 baseline。
        val firstLine = layout.getLineForVertical(edit.scrollY)
            .coerceIn(0, layout.lineCount - 1)
        val lastLine = layout.getLineForVertical(edit.scrollY + height)
            .coerceIn(firstLine, layout.lineCount - 1)
        for (line in firstLine..lastLine) {
            val baseline = layout.getLineBaseline(line) +
                edit.paddingTop - edit.scrollY
            if (baseline < -lineHeight || baseline > height + lineHeight) {
                continue
            }
            canvas.drawText(
                (line + 1).toString(),
                textRight,
                baseline.toFloat(),
                if (line == currentLine) currentPaint else numberPaint,
            )
        }
    }
}
