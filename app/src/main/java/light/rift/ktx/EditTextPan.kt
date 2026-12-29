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
 * 长按选词不拦截（没移动就不进横滑）。横滑一旦接管，
 * 给 EditText 补发 ACTION_CANCEL 取消它的长按计时——
 * 否则 MOVE/UP 被横滑吞掉、长按计时无人取消，滑到
 * 一半计时到点就误选中变黄（311 真机教训）；滑动全程
 * 白底不选中，只有静止长按才选中，同行同款。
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

/**
 * 横滚上限：内容宽 + 左右内边距 - 框宽，不为负，再加尾部
 * 余量。余量只在真溢出时加（357 真机：密码弹窗用户 ID
 * 横滑到尾差一点、尾字贴着眼睛图标停住，光标定位却能再
 * 滚一截）。内容放得下时仍为 0，短字段不许空滑。纯函数可测。
 *
 * 余量口径（359 真机量图校准）：compound padding 已含尾
 * 图标预留，357 再加 16dp 是重复计算——横滑到尾尾字比
 * 光标落尾位置多退约 16dp，尾后空白一大截。余量只留
 * 光标宽 2dp：尾字刚完整露出、光标贴尾也放得下，与光标
 * 落尾时系统滚到的位置基本一致，不多留空白。
 */
internal fun panEndSlackPx(density: Float): Int =
    (2f * density + 0.5f).toInt().coerceAtLeast(2)

internal fun panMaxScroll(
    contentWidth: Int,
    padding: Int,
    viewWidth: Int,
    endSlack: Int = 0,
): Int {
    val overflow = (contentWidth + padding - viewWidth).coerceAtLeast(0)
    return if (overflow == 0) 0 else overflow + endSlack.coerceAtLeast(0)
}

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
 * 选中状态下轻点是否收起选中、落光标到点按处：系统点
 * 选中文本本身保持选中不出光标（2026-12-25 订阅链接
 * 弹窗真机：长按选中后点不出光标），全单行框统一轻点
 * 即落光标。长按（时长到超时）与横滑不算轻点，选中
 * 照常保留。纯函数可测。
 */
internal fun shouldCollapseSelectionOnTap(
    hadSelectionAtDown: Boolean,
    wasPanning: Boolean,
    durationMs: Long,
    longPressTimeoutMs: Long,
    dx: Float,
    dy: Float,
    touchSlop: Int,
): Boolean =
    hadSelectionAtDown && !wasPanning &&
        durationMs < longPressTimeoutMs &&
        abs(dx) <= touchSlop && abs(dy) <= touchSlop

/**
 * 全软件统一粗光标（327，332 改回）：2dp 暖琥珀。326 真机三处弹窗
 * 两细一粗（订阅链接/下载测速约 1px、连接测试约 5px，
 * 粗为标准）——资源 shape drawable 经主题/DialogGlass/
 * EditTextPan 三路下发，个别字段吃到的是系统默认细光标
 * （时序上被框架/TIL 后绑定重置，或共享 drawable 状态）。
 * 改程序化新鲜 GradientDrawable、尺寸按 density 现算，
 * 每字段一份不共享；DialogGlass 在 post 与 OnShow 再钉
 * 一次，重置也盖得回来。主题 textCursorDrawable 仍指
 * cursor_rift.xml 作多行/页面字段兜底，同 2dp 口径。
 * 331 加粗到 3dp 真机仍粗细跳变、且太粗不精致，
 * 332 改回 2dp；个别落点亚像素发细降最低优先级。
 */
fun android.widget.EditText.applyRiftCursor() {
    isCursorVisible = true
    if (android.os.Build.VERSION.SDK_INT <
        android.os.Build.VERSION_CODES.Q
    ) {
        return
    }
    val density = resources.displayMetrics.density
    val widthPx = (2f * density + 0.5f).toInt().coerceAtLeast(2)
    val heightPx = (24f * density + 0.5f).toInt().coerceAtLeast(widthPx)
    textCursorDrawable =
        android.graphics.drawable.GradientDrawable().apply {
            shape = android.graphics.drawable.GradientDrawable.RECTANGLE
            setSize(widthPx, heightPx)
            setColor(
                androidx.core.content.ContextCompat.getColor(
                    context, R.color.color_rift_accent,
                )
            )
            alpha = 0xFF
        }
}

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
    // 长按粘贴/选中复制工具栏通路显式钉死（346 真机：
    // 订阅链接弹窗工具栏整体不出来）。横滑只接管移动
    // 手势，静止长按必须走系统选择工具栏，主题/框架
    // 若把 longClickable 或可选关掉，这里盖回来。
    isLongClickable = true
    setTextIsSelectable(true)
    // 光标恒可见 + 粗细统一（327 程序化新鲜 drawable，
    // 见 applyRiftCursor）。
    applyRiftCursor()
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
    // 312 审核：多指时 event.x 会切到另一根手指致横滚
    // 瞬移；锁定首指 id，只认它的坐标，第二指吞掉/弃接管。
    var activePointerId = MotionEvent.INVALID_POINTER_ID
    var multiTouch = false
    // 手势开始前已有选中（手柄显示中）或长按已选词后拖动
    // 扩展选区：不接管横滑、不清选中，交系统处理。
    var hadSelectionAtDown = false
    var selectionDrag = false
    // 横滑中主指先抬起后剩余手指的死手势：全吞到全部抬起，
    // 防无 DOWN 的 MOVE/UP 漏给 EditText 扰动光标（312 复核）。
    var deadGesture = false
    // 补发给 EditText 的合成 CANCEL 正在派发中：监听放行
    // 让它直达 onTouchEvent（取消长按计时/选中状态），
    // 且不走自己的 CANCEL 分支重置横滑状态。
    var dispatchingCancel = false

    fun maxScroll(): Int {
        val layout = layout ?: return 0
        if (layout.lineCount == 0) return 0
        return panMaxScroll(
            // 行宽向上取整：toInt 截断会少算近 1px，尾字差一线。
            kotlin.math.ceil(layout.getLineWidth(0)).toInt(),
            // compound padding 含尾图标等 drawable 预留，比
            // 裸 padding 更接近系统光标定位的滚动口径。
            compoundPaddingLeft + compoundPaddingRight,
            width,
            // 尾部余量只留光标宽 2dp（359）：compound
            // padding 已含眼睛预留，再多加尾后空白一大截。
            endSlack = panEndSlackPx(resources.displayMetrics.density),
        )
    }

    fun flingStep() {
        if (scroller.computeScrollOffset()) {
            scrollTo(panClamp(scroller.currX, maxScroll()), scrollY)
            postOnAnimation { flingStep() }
        }
    }

    setOnTouchListener { view, event ->
        if (dispatchingCancel) return@setOnTouchListener false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                downX = event.x
                downY = event.y
                startScroll = scrollX
                panning = false
                activePointerId = event.getPointerId(0)
                multiTouch = false
                hadSelectionAtDown = selectionStart != selectionEnd
                selectionDrag = false
                deadGesture = false
                velocityTracker?.recycle()
                velocityTracker = VelocityTracker.obtain().also {
                    it.addMovement(event)
                }
                // 不拦截：聚焦/光标定位/长按选词走系统原路。
                false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // 第二根手指：横滑中吞掉防坐标切换瞬移；
                // 未接管则本手势弃接管，交系统处理。
                multiTouch = true
                panning || deadGesture
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val upId = event.getPointerId(event.actionIndex)
                if (panning && upId == activePointerId) {
                    // 主手指抬起、副指还压着：结束横滑并吞掉，
                    // 防剩余手指坐标接管造成跳滚；剩余事件进
                    // 死手势全吞，直到全部手指抬起。
                    panning = false
                    deadGesture = true
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    velocityTracker?.recycle()
                    velocityTracker = null
                    true
                } else {
                    panning || deadGesture
                }
            }
            MotionEvent.ACTION_MOVE -> {
                if (deadGesture) return@setOnTouchListener true
                if (selectionDrag) return@setOnTouchListener false
                val pointerIndex = event.findPointerIndex(activePointerId)
                if (pointerIndex < 0) return@setOnTouchListener panning
                if (event.pointerCount == 1) {
                    velocityTracker?.addMovement(event)
                }
                val dx = event.getX(pointerIndex) - downX
                val dy = event.getY(pointerIndex) - downY
                // 已有选中/长按选词后拖动：这是扩展选区，
                // 不接管、不清选中（312 审核）。长按判定看
                // 按下时长是否已过系统长按超时且已有选中。
                if (!panning && (hadSelectionAtDown ||
                        (selectionStart != selectionEnd &&
                            event.eventTime - event.downTime >=
                            ViewConfiguration.getLongPressTimeout()))
                ) {
                    if (abs(dx) > touchSlop) selectionDrag = true
                    return@setOnTouchListener false
                }
                // 内容不超框宽也接管（滚动量钳为 0）：全软件
                // 统一滑动白底不选中、静止长按才选中，短字段
                // 快速滑动同样不许误选中。
                if (!panning && !multiTouch && abs(dx) > touchSlop &&
                    abs(dx) > abs(dy)
                ) {
                    panning = true
                    // 横滑接管后不让父容器（页面纵滚）抢手势。
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                    // 通知 EditText 手势已被接管：它只在收到
                    // MOVE 超阈值/UP/CANCEL 时才取消长按计时，
                    // 而这些事件接下来全被横滑吞掉——不补发
                    // CANCEL，长按计时滑到一半到点就误选中
                    // 变黄。补发后滑动白底跟手，只有静止
                    // 长按（没进横滑）才走系统延时选中。
                    val cancel = MotionEvent.obtain(
                        event.downTime, event.eventTime,
                        MotionEvent.ACTION_CANCEL,
                        event.getX(pointerIndex),
                        event.getY(pointerIndex), event.metaState,
                    )
                    dispatchingCancel = true
                    view.dispatchTouchEvent(cancel)
                    dispatchingCancel = false
                    cancel.recycle()
                    // 慢滑时若长按已抢先选中，进横滑即收起
                    // 选中，滑动全程保持白底。
                    if (selectionStart != selectionEnd) {
                        setSelection(selectionEnd)
                    }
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
                if (deadGesture) {
                    deadGesture = false
                    multiTouch = false
                    activePointerId = MotionEvent.INVALID_POINTER_ID
                    return@setOnTouchListener true
                }
                val wasPanning = panning
                panning = false
                multiTouch = false
                selectionDrag = false
                activePointerId = MotionEvent.INVALID_POINTER_ID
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
                // 选中状态下轻点收起选中落光标（2026-12-25）：
                // 系统点选中文本本身保持选中不出光标。抬手先
                // 交系统处理（return false），post 里若选中
                // 还在，再收起到点按处；系统已收起则无操作。
                if (event.actionMasked == MotionEvent.ACTION_UP &&
                    shouldCollapseSelectionOnTap(
                        hadSelectionAtDown = hadSelectionAtDown,
                        wasPanning = wasPanning,
                        durationMs = event.eventTime - event.downTime,
                        longPressTimeoutMs =
                            ViewConfiguration.getLongPressTimeout().toLong(),
                        dx = event.x - downX,
                        dy = event.y - downY,
                        touchSlop = touchSlop,
                    )
                ) {
                    val tapX = event.x
                    val tapY = event.y
                    post {
                        if (selectionStart != selectionEnd) {
                            setSelection(getOffsetForPosition(tapX, tapY))
                        }
                    }
                }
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
