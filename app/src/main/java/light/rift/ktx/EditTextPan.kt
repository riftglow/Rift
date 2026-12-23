package light.rift.ktx

import android.text.InputType
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.widget.EditText
import android.widget.Scroller
import kotlin.math.abs
import light.rift.R

/**
 * 长条单行输入框手指横滑滚动（2026-12-24）：下载测速地址
 * 这类长文本此前只能靠光标一点点挪到最右边看全。手指
 * 左右滑直接跟手横滚内容（左滑看右边），松手带惯性；
 * 点按（位移小于触摸阈值）不拦截，光标定位照常；
 * 长按选词不拦截（没移动就不进横滑）。
 *
 * 全软件统一入口：弹窗走 DialogGlass/CustomConfig 中央
 * 样式时装，页面输入框走 ThemedActivity 扫 decor 与
 * Fragment 视图时装。真多行（minLines>1 或多行 flag，如
 * 源码编辑器/镜像链接/hosts）不装，纵向滚动不受影响。
 */

// 已装标记：重复扫到不重复装监听。tag key 必须是资源 id——
// generateViewId 的值 setTag(int, Object) 运行时直接抛
// IllegalArgumentException（308 真机闪退根源），故用 R.id。
private fun EditText.panInstalled(): Boolean =
    getTag(R.id.edit_text_pan_installed) == true

/** 横滚上限：内容宽 + 左右内边距 - 框宽，不为负。纯函数可测。 */
internal fun panMaxScroll(contentWidth: Int, padding: Int, viewWidth: Int): Int =
    (contentWidth + padding - viewWidth).coerceAtLeast(0)

/** 横滑落点钳制在 [0, maxScroll]。纯函数可测。 */
internal fun panClamp(scroll: Int, maxScroll: Int): Int =
    scroll.coerceIn(0, maxScroll.coerceAtLeast(0))

/**
 * 是否单行字段：minLines>1 是真多行（镜像链接/hosts）；
 * 源码编辑器 gravity 顶对齐也是真多行。不能只看多行
 * flag——EditText 默认 inputType 自带该 flag，搜索框等
 * 普通字段会被误判排除（同 304 教训）。
 */
internal fun isSingleLineField(
    minLines: Int,
    gravity: Int,
): Boolean =
    minLines <= 1 &&
        gravity and android.view.Gravity.VERTICAL_GRAVITY_MASK !=
        android.view.Gravity.TOP

/**
 * 给单行输入框装手指横滑。装之前先统一单行横滚口径
 * （同弹窗 303/304：不折行、内容可横滚），页面字段
 * （搜索/WebDAV/路由查询等）长文本也不再折两行撑高。
 */
fun EditText.enableFingerPanScroll() {
    if (panInstalled()) return
    setTag(R.id.edit_text_pan_installed, true)
    // 点选统一（2026-12-24）：不自动全选，点哪光标落哪，
    // 长按才选词。下载测速地址一碰全黄、链名只选一两个
    // 字，是长按选词的词界差异（URL 是一个词、中文逐字
    // 分词），不是两套逻辑；显式关 selectAllOnFocus 防主题/
    // 框架弹窗默认带上全选，全软件单行框同一口径。
    setSelectAllOnFocus(false)
    setSingleLine(true)
    setHorizontallyScrolling(true)
    maxLines = 1
    inputType = inputType and
        InputType.TYPE_TEXT_FLAG_MULTI_LINE.inv()

    val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    val scroller = Scroller(context)
    var downX = 0f
    var downY = 0f
    var startScroll = 0
    var panning = false
    var velocityTracker: VelocityTracker? = null

    fun maxScroll(): Int {
        val layout = layout ?: return 0
        if (layout.lineCount == 0) return 0
        return panMaxScroll(
            layout.getLineWidth(0).toInt(),
            paddingLeft + paddingRight,
            width,
        )
    }

    fun flingStep() {
        if (scroller.computeScrollOffset()) {
            scrollTo(panClamp(scroller.currX, maxScroll()), scrollY)
            postOnAnimation { flingStep() }
        }
    }

    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                downX = event.x
                downY = event.y
                startScroll = scrollX
                panning = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also {
                    it.addMovement(event)
                }
                // 不拦截：聚焦/光标定位/长按选词走系统原路。
                false
            }
            MotionEvent.ACTION_MOVE -> {
                velocityTracker?.addMovement(event)
                val dx = event.x - downX
                val dy = event.y - downY
                if (!panning && abs(dx) > touchSlop &&
                    abs(dx) > abs(dy) && maxScroll() > 0
                ) {
                    panning = true
                    // 横滑接管后不让父容器（页面纵滚）抢手势。
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (panning) {
                    // 手指左滑 dx 为负，scroll 增大露出右边内容。
                    scrollTo(
                        panClamp(startScroll - dx.toInt(), maxScroll()),
                        scrollY,
                    )
                    true
                } else {
                    false
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val wasPanning = panning
                panning = false
                view.parent?.requestDisallowInterceptTouchEvent(false)
                if (wasPanning &&
                    event.actionMasked == MotionEvent.ACTION_UP
                ) {
                    velocityTracker?.let { tracker ->
                        tracker.addMovement(event)
                        tracker.computeCurrentVelocity(1000)
                        // 手指速度取反即内容滚动速度。
                        val velocity = -tracker.xVelocity.toInt()
                        if (abs(velocity) >
                            ViewConfiguration.get(context)
                                .scaledMinimumFlingVelocity
                        ) {
                            scroller.fling(
                                scrollX, 0, velocity, 0,
                                0, maxScroll(), 0, 0,
                            )
                            postOnAnimation { flingStep() }
                        }
                    }
                }
                velocityTracker?.recycle()
                velocityTracker = null
                // 横滑过就吞掉抬手，防光标被抬手位置重新定位。
                wasPanning
            }
            else -> false
        }
    }
}

/** 扫一棵视图树，给所有单行输入框装手指横滑（页面统一入口）。 */
fun View.installFingerPanOnSingleLineInputs() {
    if (this is EditText &&
        isSingleLineField(minLines, gravity)
    ) {
        enableFingerPanScroll()
    }
    if (this is ViewGroup) {
        for (i in 0 until childCount) {
            getChildAt(i).installFingerPanOnSingleLineInputs()
        }
    }
}
