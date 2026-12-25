package light.rift.ui

import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.view.menu.ActionMenuItemView
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import light.rift.R
import light.rift.database.DataStore
import light.rift.ktx.Logs

/**
 * 首页两个菜单（+添加 / ⋮）光影磨砂（2026-12-18 设计文稿）。
 *
 * 暖白磨砂：底色暖白 #F7F3EC（夜间深暖 #171410），非纯白。
 * 玻璃开时真半透明直接透出底下真实界面（2026-12-21 改：原截窗口
 * 快照垫底模糊是假磨砂，不透明位图盖住真实界面、填充又与白卡同色，
 * 节点菜单调 alpha 也透不出来；与抽屉/协议弹窗统一真半透明）。
 * 右上角菜单 92%（同抽屉/协议弹窗），节点 ⋮/分享 90%；
 * 只菜单一块半透明，边上保持清楚
 * ——不做整屏模糊（2026-12-18 用户定）。圆角 18dp，1dp 描边
 * （暖灰 45% / 夜间白 18%），暖深灰柔和阴影。右缘与卡片右缘
 * 对齐、留 16dp 边距（2026-12-21 定，原贴屏边 8dp），
 * 项间内缩分割线，与协议弹窗同一套暖白语言。
 * 宽度按最长一项收窄贴右上角，不留大片空白。行高正常字号定死
 * 36dp（2026-12-21 用户定紧凑档），大字号按 fontScale 等比放大
 * 免裁字；图标 20dp、字 15sp 不变，
 * 分组标题行同步收紧。图标与文字
 * 统一近黑（清理类也黑，2026-12-18 用户定），不用彩色。触发按钮展开时加内收 4dp、
 * 圆角 9dp 暖琥珀 20% 底块标明归属。尾标 ✓/› 贴菜单右缘。
 *
 * 玻璃开关关或低内存机：底色改实色，形状/图标/分组不变。
 * 菜单项点击仍走原 MenuItem 与 onMenuItemClick，行为不变。
 */
class GlassMenuItem(
    val id: Int,
    val title: CharSequence,
    val iconRes: Int = 0,
    val enabled: Boolean = true,
    val checked: Boolean = false,
    val submenu: (() -> List<GlassMenuSection>)? = null,
    val onClick: (() -> Unit)? = null,
    // 标题后小字副标题（同名节点协议·地址）：同行内联小字，
    // 不撑高 36dp 行高；null/空不显示。
    val subtitle: String? = null,
)

/**
 * 异步选择器代次守卫：每次发起新选择/新刷新拿一个 token，
 * 回调回来先验 token 还是不是最新——用户连点两个选择器、
 * 或先选节点又改选直连时，旧回调不许把过期弹窗弹回来盖掉
 * 新操作。只在主线程增减（发起与回调都在主线程判）。
 */
internal class GenerationGuard {
    private var generation = 0

    fun next(): Int = ++generation

    fun isCurrent(token: Int): Boolean = token == generation

    /** 作废所有在途回调（用户已改走别的路）。 */
    fun invalidate() {
        generation++
    }
}

class GlassMenuSection(val title: String?, val items: List<GlassMenuItem>)

private fun Context.dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()

private val Context.isNight: Boolean
    get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES

/** 递归按 id 找菜单项（含子菜单），点击时把原 MenuItem 交回原处理逻辑。 */
fun Menu.findItemDeep(id: Int): MenuItem? {
    for (i in 0 until size()) {
        val item = getItem(i)
        if (item.itemId == id) return item
        item.subMenu?.findItemDeep(id)?.let { return it }
    }
    return null
}

// 全局只允许一个玻璃弹窗（仅主线程访问）：新开先 dismiss 旧的，
// 避免 +/⋮ 连点叠两层、旧锚点底块无人还原。
private var activeGlassPopup: PopupWindow? = null

/**
 * 弹出磨砂菜单。[onItem] 收到被点项 id。子菜单在同一锚点换一层新弹窗。
 * [onPopup] 回传当前弹窗（显示时为弹窗本身、dismiss/失败时为 null），
 * 供持有方在视图销毁时主动 dismiss；子菜单换层也会回传最新一层。
 */
fun showGlassMenu(
    anchor: View,
    sections: List<GlassMenuSection>,
    onPopup: ((PopupWindow?) -> Unit)? = null,
    // 真半透明填充 alpha：默认 92%（0xEB，同抽屉/协议弹窗）。
    // 节点 ⋮/分享菜单盖在白卡片上，调用方传 90%（0xE6）透感
    // 稍强一档；玻璃关/低内存仍 100% 实色，不受此参数影响。
    fillAlpha: Int = 0xEB,
    // 下拉类（编辑页/设置页 SimpleMenuPreference 等）：菜单右缘对齐
    // 锚点行右缘，而不是贴窗口右上角；仍夹在窗口内、向上翻转不变。
    alignToAnchorEnd: Boolean = false,
    // 锚点高亮内收（左/上/右/下，px）：默认四周 4dp 盖满锚点。
    // 锚点比可见控件宽时（如服务分流 Spinner minWidth 撑宽、胶囊
    // 只占左侧）传贴胶囊边界的内收，高亮收短到胶囊同宽口径，
    // 不再伸到箭头区贴边（292 真机圈出长色块）。
    anchorHighlightInsets: IntArray? = null,
    // 菜单最大宽（dp）：默认 320。节点名长的分组选择器传更宽，
    // 仍夹在窗口内（两侧各留 16dp）。
    menuMaxWidthDp: Int = 320,
    // 点外/返回键取消时回调；点选一项、进子菜单换层不算取消。
    // 调用方靠它把触发控件拨回原位（如服务分流 Spinner）。
    onDismiss: (() -> Unit)? = null,
    onItem: (Int) -> Unit,
) {
    // anchor 未 attach（视图已销毁/子菜单 post 时页面已切走）不 show，
    // 否则 showAtLocation 拿不到有效 window token 会抛 BadToken。
    // 早退也要回调 onPopup(null)：持有方靠它清引用，不回调会
    // 留着上一层的过期弹窗引用。
    if (!anchor.isAttachedToWindow) {
        onPopup?.invoke(null)
        onDismiss?.invoke()
        return
    }
    activeGlassPopup?.let { old ->
        if (old.isShowing) old.dismiss() else activeGlassPopup = null
    }
    val context = anchor.context
    val night = context.isNight
    val lowRam = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
        ?.isLowRamDevice == true
    val glass = DataStore.glassEffect && !lowRam

    val fillBase = if (night) 0xFF171410.toInt() else 0xFFF7F3EC.toInt()
    // 描边/分割线与协议弹窗同一套暖灰语言。
    val stroke = if (night) ColorUtils.setAlphaComponent(Color.WHITE, 0x2E)
    else ColorUtils.setAlphaComponent(0xFFCBB99F.toInt(), 0x73) // 暖灰 45%
    val textColor = if (night) 0xFFF3EDE4.toInt() else 0xFF2C2621.toInt()
    val headerColor = ColorUtils.setAlphaComponent(textColor, 0x8C) // 55%
    val dividerColor = if (night) 0x24FFFFFF else 0x1A2C2218

    val list = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, context.dp(2f), 0, context.dp(2f))
    }
    var popup: PopupWindow? = null
    // 点选/进子菜单触发的 dismiss 不是取消，置位后不回调 onDismiss。
    var dismissSuppressed = false
    var dismissNotified = false
    fun notifyDismiss() {
        if (dismissSuppressed || dismissNotified) return
        dismissNotified = true
        onDismiss?.invoke()
    }
    val dividers = mutableListOf<View>()
    // 带尾标（✓/›）行的标题：定宽后再给权重把尾标推到右缘，
    // 测量阶段带权重会把菜单撑到最大宽。
    val trailingTitles = mutableListOf<TextView>()
    // 全部菜单行：量完定宽后拉满菜单宽（见下方），测量阶段保持
    // WRAP_CONTENT 免把菜单撑到最大宽。
    val rows = mutableListOf<LinearLayout>()
    // 行高：正常字号 36dp（用户定紧凑档，不许变高）；大字号按
    // fontScale 等比放大免 15sp/18sp 字被裁，小字号不缩到 36dp 以下。
    val fontScale = context.resources.configuration.fontScale
    val rowHeight = maxOf(context.dp(36f), context.dp(36f * fontScale))
    sections.forEachIndexed { index, section ->
        // 分隔线先宽 0：MATCH_PARENT 会在 AT_MOST 测量时把菜单撑到
        // 最大宽，收窄失效；量完定宽后再拉满（见下方）。
        if (index > 0) list.addView(View(context).apply {
            setBackgroundColor(dividerColor)
            layoutParams = LinearLayout.LayoutParams(0, context.dp(0.75f))
            dividers += this
        })
        section.title?.let { title ->
            list.addView(TextView(context).apply {
                text = title
                textSize = 12f
                // 标题行同步收紧：去字体内边距、上留白 4→2dp。
                includeFontPadding = false
                setTextColor(headerColor)
                setPadding(context.dp(16f), context.dp(2f), context.dp(16f), 0)
            })
        }
        section.items.forEachIndexed { itemIndex, item ->
            // 项间分割线：左内缩到文字起始处（16+20+12），右留 16。
            if (itemIndex > 0) list.addView(View(context).apply {
                setBackgroundColor(dividerColor)
                layoutParams = LinearLayout.LayoutParams(0, context.dp(0.75f))
                    .apply {
                        // 无图标的下拉项文字从 16dp 起，分割线同步内缩到
                        // 文字处；带图标菜单仍对齐图标后文字（48dp）。
                        marginStart = context.dp(
                            if (section.items.any { it.iconRes != 0 }) 48f else 16f
                        )
                        marginEnd = context.dp(16f)
                    }
                dividers += this
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                // 行高 rowHeight（正常字号 36dp 紧凑档，大字号随
                // fontScale 放大）：不用 minimumHeight，免得字体
                // 内边距把行撑高、每台机行距不一。
                // 宽先 WRAP_CONTENT：MATCH_PARENT 会在 AT_MOST 测量时
                // 把菜单撑到最大宽，收窄失效（同分割线先宽 0 的教训）；
                // 量完定宽后统一拉满菜单宽（见下方 rows 处理）。
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, rowHeight
                )
                setPadding(context.dp(16f), 0, context.dp(16f), 0)
                isEnabled = item.enabled
                // 置灰只靠行 alpha 一层，图标/文字用正常色：再叠
                // headerColor 55% 会乘到约 22%，禁用项几乎看不见。
                // 40% 看得见但明显弱于正常项，✓/› 相对层级不变。
                alpha = if (item.enabled) 1f else 0.4f
                if (item.enabled) {
                    val ripple = android.util.TypedValue()
                    context.theme.resolveAttribute(
                        android.R.attr.selectableItemBackground, ripple, true
                    )
                    setBackgroundResource(ripple.resourceId)
                    isClickable = true
                    setOnClickListener {
                        val sub = item.submenu
                        dismissSuppressed = true
                        if (item.onClick != null) {
                            popup?.dismiss()
                            item.onClick.invoke()
                        } else if (sub != null) {
                            popup?.dismiss()
                            // post 间隙里用户已开别的菜单时，不让这层
                            // 过期子菜单把新菜单顶掉（全局单例）。
                            anchor.post {
                                if (activeGlassPopup == null) {
                                    showGlassMenu(
                                        anchor, sub(), onPopup,
                                        fillAlpha, alignToAnchorEnd,
                                        anchorHighlightInsets,
                                        menuMaxWidthDp, onDismiss, onItem,
                                    )
                                } else {
                                    // 子菜单被新菜单顶掉没弹成：按取消
                                    // 回调，触发控件该复位的复位。先解
                                    // 抑制，否则 notifyDismiss 被挡住。
                                    dismissSuppressed = false
                                    notifyDismiss()
                                }
                            }
                        } else {
                            popup?.dismiss()
                            onItem(item.id)
                        }
                    }
                }
            }
            if (item.iconRes != 0) {
                row.addView(ImageView(context).apply {
                    setImageResource(item.iconRes)
                    imageTintList = android.content.res.ColorStateList.valueOf(textColor)
                    layoutParams = LinearLayout.LayoutParams(context.dp(20f), context.dp(20f))
                        .apply { marginEnd = context.dp(12f) }
                })
            }
            val titleView = TextView(context).apply {
                text = item.title
                textSize = 15f
                includeFontPadding = false
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(textColor)
                // 选中态标记：✓ 之外标题加粗，一眼分清当前值。
                if (item.checked) typeface = android.graphics.Typeface.DEFAULT_BOLD
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            row.addView(titleView)
            if (!item.subtitle.isNullOrBlank()) {
                // 同名副标题内联在标题后：标题让位收缩省略，
                // 副标题（协议·地址）完整可读才分得清同名节点。
                trailingTitles += titleView
                row.addView(TextView(context).apply {
                    text = item.subtitle
                    textSize = 12f
                    includeFontPadding = false
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    maxWidth = context.dp(180f)
                    setTextColor(headerColor)
                    setPadding(context.dp(8f), 0, 0, 0)
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                })
            }
            if (item.checked || item.submenu != null) trailingTitles += titleView
            // ✓ 与 › 可并存：分组选择器里已选节点所在分组既要标
            // 已选、也要留展开箭头（295）。
            if (item.checked) {
                row.addView(TextView(context).apply {
                    text = "✓"
                    textSize = 15f
                    setTextColor(textColor)
                    setPadding(context.dp(12f), 0, 0, 0)
                })
            }
            if (item.submenu != null) {
                row.addView(TextView(context).apply {
                    text = "›"
                    textSize = 18f
                    setTextColor(headerColor)
                    setPadding(context.dp(12f), 0, 0, 0)
                })
            }
            rows += row
            list.addView(row)
        }
    }

    // 定位用 window 坐标、尺寸用窗口大小（分屏时窗口不占满屏幕，
    // 用屏幕坐标/屏宽会把菜单推偏）。
    val rootView = anchor.rootView
    val windowW = rootView.width.takeIf { it > 0 }
        ?: context.resources.displayMetrics.widthPixels
    val windowH = rootView.height.takeIf { it > 0 }
        ?: context.resources.displayMetrics.heightPixels
    // 宽度按内容收窄：先以最大宽量一遍，取实测宽贴右上角。
    // 两侧各留 16dp（右缘与卡片对齐，左缘同距不贴屏）。
    val maxWidth = minOf(context.dp(menuMaxWidthDp.toFloat()), windowW - context.dp(32f))
        .coerceAtLeast(1)
    list.measure(
        View.MeasureSpec.makeMeasureSpec(maxWidth, View.MeasureSpec.AT_MOST),
        View.MeasureSpec.UNSPECIFIED
    )
    // 窄屏/分屏时 maxWidth 可能小于 168dp，coerceIn 下限大于上限会抛。
    val width = list.measuredWidth.coerceIn(minOf(context.dp(200f), maxWidth), maxWidth)
    dividers.forEach {
        val lp = it.layoutParams as LinearLayout.LayoutParams
        lp.width = (width - lp.marginStart - lp.marginEnd).coerceAtLeast(0)
    }
    // 宽已定，每行拉满菜单宽：短行右侧也可点、ripple 铺满整行，
    // 不再只有文字那截能点。list 横向无 padding，行宽即菜单宽。
    rows.forEach {
        (it.layoutParams as LinearLayout.LayoutParams).width = width
    }
    // 行已拉满，标题权重撑满，✓/› 贴右缘（行尾 padding 16dp 内）。
    trailingTitles.forEach {
        it.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        )
    }
    // 靠右对齐：菜单右缘与卡片右缘对齐、留 16dp（RTL 贴左同距），
    // 锚点下方 6dp。PopupWindow 是父窗口的子窗口，x/y 按 window
    // 坐标解释。
    val loc = IntArray(2)
    anchor.getLocationInWindow(loc)
    val rtl = anchor.layoutDirection == View.LAYOUT_DIRECTION_RTL
    val x = if (alignToAnchorEnd) {
        // 下拉对齐锚点行右缘但内收 8dp（同玻璃菜单贴边口径，
        // 2026-12-21：不贴屏幕右缘、不超出卡片），再夹窗口内。
        val anchorEnd = if (rtl) loc[0] else loc[0] + anchor.width
        val raw = if (rtl) anchorEnd + context.dp(8f)
        else anchorEnd - context.dp(8f) - width
        raw.coerceIn(
            context.dp(8f),
            (windowW - width - context.dp(8f)).coerceAtLeast(context.dp(8f))
        )
    } else if (rtl) context.dp(16f)
    else (windowW - width - context.dp(16f)).coerceAtLeast(context.dp(16f))
    var y = loc[1] + anchor.height + context.dp(6f)

    // 高度封顶：72% 窗口高与锚点下方剩余窗口高取小者，长菜单
    // 内部滚动。节点 ⋮ 菜单锚点在列表中下部（2026-12-21 套
    // 磨砂）：下方剩余不足以放下菜单且上方更宽裕时翻到锚点
    // 上方展开，不贴底截断、也不直接不弹。
    list.measure(
        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.UNSPECIFIED
    )
    val wantedH = minOf(list.measuredHeight, windowH * 72 / 100)
    val belowH = windowH - y - context.dp(8f)
    val aboveH = loc[1] - context.dp(6f) - context.dp(8f)
    var flippedUp = false
    if (belowH < wantedH && aboveH > belowH) {
        flippedUp = true
        val heightUp = minOf(wantedH, aboveH).coerceAtLeast(1)
        y = loc[1] - context.dp(6f) - heightUp
    }
    val remainingH = windowH - y - context.dp(8f)
    if (remainingH <= 0) {
        onPopup?.invoke(null)
        notifyDismiss()
        return
    }
    val height = minOf(wantedH, remainingH).coerceAtLeast(1)

    // 真半透明：填充直接透出底下真实界面，不截快照垫底（快照是
    // 画上去的假磨砂，抽屉/协议弹窗已改掉，菜单是最后一处，
    // 2026-12-21）。玻璃关/低内存回 100% 实色；Android<12 同样透，
    // 无静默回退档。
    val effectiveAlpha = if (glass) fillAlpha else 0xFF
    val fill = ColorUtils.setAlphaComponent(fillBase, effectiveAlpha)

    val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(list)
    }
    val radius = context.dp(18f).toFloat()
    val container = FrameLayout(context).apply {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        clipToOutline = true
        elevation = context.dp(14f).toFloat()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val shadow = ColorUtils.setAlphaComponent(0xFF2C2218.toInt(), 0xFF)
            outlineSpotShadowColor = shadow
            outlineAmbientShadowColor = shadow
        }
        addView(View(context).apply {
            background = GradientDrawable().apply {
                cornerRadius = radius
                setColor(fill)
                setStroke(context.dp(1f), stroke)
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        })
        addView(
            scroll,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
    }
    popup = PopupWindow(container, width, height, true).apply {
        isOutsideTouchable = true
        elevation = context.dp(14f).toFloat()
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    }

    // 触发按钮底块，关闭时还原。四周内收 4dp，
    // 不贴满按钮格、底边不挨导航栏下缘（2026-12-18 细节）。
    val anchorBg = anchor.background
    // 换背景会把 drawable 的 padding 顶进 view padding
    // （InsetDrawable 内收 4dp）：宽行锚点（如下拉行）内容
    // 当场左移错位（287 真机：DNS 缓存行点开下拉整行左移）。
    // 换前存、换后与还原后都把原 padding 钉回去。
    val anchorPadding = intArrayOf(
        anchor.paddingLeft, anchor.paddingTop,
        anchor.paddingRight, anchor.paddingBottom,
    )
    fun restoreAnchorPadding() {
        anchor.setPadding(
            anchorPadding[0], anchorPadding[1],
            anchorPadding[2], anchorPadding[3],
        )
    }
    // 自定义内收须四元且不把高亮挤没，形状不对回默认 4dp。
    val highlightInsets = anchorHighlightInsets
        ?.takeIf {
            it.size == 4 && it.all { inset -> inset >= 0 } &&
                it[0] + it[2] < anchor.width &&
                it[1] + it[3] < anchor.height
        }
    val highlightShape = GradientDrawable().apply {
        // 自定义内收时高亮与胶囊同 bounds：圆角取高亮高的一半
        // 跟胶囊全圆，不在胶囊圆角外露出色块尖角（292）。
        cornerRadius = if (highlightInsets != null) {
            ((anchor.height - highlightInsets[1] - highlightInsets[3]) / 2f)
                .coerceAtLeast(context.dp(9f).toFloat())
        } else {
            context.dp(9f).toFloat()
        }
        setColor(ColorUtils.setAlphaComponent(0xFFD99B4E.toInt(), 0x33)) // 20%
    }
    anchor.background = if (highlightInsets == null) {
        android.graphics.drawable.InsetDrawable(highlightShape, context.dp(4f))
    } else {
        // 四边不同内收的 InsetDrawable 构造器要 API 26、minSdk 21
        // 用不了，自绘包装按内收缩 bounds 再画形状。getPadding
        // 默认不报 padding，锚点原 padding 不被顶（同 287 口径）。
        object : android.graphics.drawable.Drawable() {
            override fun draw(canvas: android.graphics.Canvas) {
                highlightShape.setBounds(
                    bounds.left + highlightInsets[0],
                    bounds.top + highlightInsets[1],
                    bounds.right - highlightInsets[2],
                    bounds.bottom - highlightInsets[3],
                )
                highlightShape.draw(canvas)
            }

            override fun setAlpha(alpha: Int) {
                highlightShape.alpha = alpha
            }

            override fun setColorFilter(
                colorFilter: android.graphics.ColorFilter?
            ) {
                highlightShape.colorFilter = colorFilter
            }

            @Deprecated("Deprecated in Java")
            override fun getOpacity(): Int =
                android.graphics.PixelFormat.TRANSLUCENT
        }
    }
    restoreAnchorPadding()
    // anchor detach 自清理（覆盖全部调用方）：旋转/切页/列表行
    // 回收时锚点脱离窗口，PopupWindow 是独立窗口不会自己关，
    // 不主动 dismiss 会悬空留在旧窗口上、锚点底块也无人还原。
    // 此前只有首页靠 onDestroyView 登记 dismiss，其余调用方
    // （溢出/下拉/分组菜单）全漏。dismiss 走既有清理路。
    val detachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(v: View) = Unit
        override fun onViewDetachedFromWindow(v: View) {
            popup?.dismiss()
        }
    }
    // 清理只跑一次：还原锚点底块、摘 detach 监听并清全局
    // 单例引用。dismiss 与 show 异常共用这一条路。
    var cleaned = false
    fun cleanup() {
        if (cleaned) return
        cleaned = true
        anchor.removeOnAttachStateChangeListener(detachListener)
        anchor.background = anchorBg
        restoreAnchorPadding()
        if (activeGlassPopup === popup) activeGlassPopup = null
    }
    popup.setOnDismissListener {
        cleanup()
        onPopup?.invoke(null)
        notifyDismiss()
    }
    anchor.addOnAttachStateChangeListener(detachListener)

    activeGlassPopup = popup
    try {
        // 构建期间 anchor 可能已脱离（页面切走），show 前再查一次。
        if (!anchor.isAttachedToWindow) {
            cleanup()
            onPopup?.invoke(null)
            notifyDismiss()
            return
        }
        // 入场动画（290 自查同类）：原先无动画硬弹，半透明+阴影+
        // 裁剪首帧全量绘制看着卡。从锚点角落淡入微缩放，硬件层
        // 承接动画帧，结束摘层。显示前先定初始态免闪一帧全尺寸。
        container.pivotX = if (rtl) 0f else width.toFloat()
        container.pivotY = if (flippedUp) height.toFloat() else 0f
        container.alpha = 0f
        container.scaleX = 0.96f
        container.scaleY = 0.96f
        container.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
        container.animate()
            .alpha(1f).scaleX(1f).scaleY(1f)
            .setDuration(140)
            .setInterpolator(android.view.animation.DecelerateInterpolator())
            .withEndAction {
                container.setLayerType(View.LAYER_TYPE_NONE, null)
            }
            .start()
        onPopup?.invoke(popup)
    } catch (e: Exception) {
        // show 异常（如 activity 正在结束的 BadToken）：清理底块、
        // 不把异常抛给点击处理，菜单没弹出来但不崩。
        Logs.w(e)
        try {
            popup.dismiss()
        } catch (_: Exception) {
            // dismiss 再抛也不挡下面的清理。
        }
        cleanup()
        onPopup?.invoke(null)
        notifyDismiss()
    }
}

/** 工具栏上某个菜单项的实际按钮 view（拦截点击用）。 */
fun Toolbar.menuItemView(itemId: Int): View? {
    for (i in 0 until childCount) {
        val child = getChildAt(i)
        if (child is ViewGroup) {
            for (j in 0 until child.childCount) {
                val itemView = child.getChildAt(j) as? ActionMenuItemView ?: continue
                if (itemView.itemData?.itemId == itemId) return itemView
            }
        }
    }
    return null
}

/**
 * 单选下拉（编辑页/设置页 SimpleMenuPreference、MTU/日志级别、
 * 服务分流目标等）：玻璃菜单同套——真半透明、36dp 紧凑行高、
 * 分割线、选中 ✓+加粗。锚点行下方展开、空间不足向上翻转
 * （showGlassMenu 既有逻辑），右缘对齐锚点行。
 */
fun showGlassChoiceMenu(
    anchor: View,
    entries: List<CharSequence>,
    selectedIndex: Int,
    header: String? = null,
    // 同 showGlassMenu：锚点比可见控件宽时传控件边界内收（292）。
    anchorHighlightInsets: IntArray? = null,
    onDismiss: (() -> Unit)? = null,
    onSelect: (Int) -> Unit,
) {
    if (entries.isEmpty()) {
        onDismiss?.invoke()
        return
    }
    showGlassMenu(
        anchor,
        listOf(
            GlassMenuSection(
                header,
                entries.mapIndexed { index, entry ->
                    GlassMenuItem(
                        id = index,
                        title = entry,
                        checked = index == selectedIndex,
                    )
                }
            )
        ),
        alignToAnchorEnd = true,
        anchorHighlightInsets = anchorHighlightInsets,
        onDismiss = onDismiss,
    ) { index -> onSelect(index) }
}

/** 分组节点选择器的一名节点：id + 显示名 + 同名时才有的副标题。 */
data class GlassPickerProfile(
    val id: Long,
    val name: String,
    val subtitle: String? = null,
)

/** 分组节点选择器的一组：分组名 + 组内节点。 */
class GlassProfileGroup(
    val name: String,
    val profiles: List<GlassPickerProfile>,
)

/**
 * 按分组归拢节点（295 纯逻辑，单测钉住）：分组按 [groups] 顺序、
 * 组内按 [profiles] 顺序，空分组不出现；groupId 对不上任何分组
 * 的孤儿节点收进末尾 [orphanName] 一组。调用方先按分组顺序/
 * userOrder 排好再传进来，这里不重排。[subtitles] 是 id ->
 * 协议·地址，只给组内同名节点挂副标题分得清谁是谁，名字
 * 唯一的不挂、保持列表干净。
 */
fun groupProfilesForPicker(
    groups: List<Pair<Long, String>>,
    profiles: List<Triple<Long, Long, String>>,
    orphanName: String,
    subtitles: Map<Long, String> = emptyMap(),
): List<GlassProfileGroup> {
    fun pickerProfiles(
        members: List<Triple<Long, Long, String>>,
    ): List<GlassPickerProfile> {
        val nameCounts = members.groupingBy { it.third }.eachCount()
        return members.map { (id, _, name) ->
            GlassPickerProfile(
                id = id,
                name = name,
                subtitle = if ((nameCounts[name] ?: 0) > 1) {
                    subtitles[id]?.takeIf { it.isNotBlank() }
                } else {
                    null
                },
            )
        }
    }
    val byGroup = profiles.groupBy { it.second }
    val result = ArrayList<GlassProfileGroup>()
    for ((groupId, name) in groups) {
        val members = byGroup[groupId].orEmpty()
        if (members.isEmpty()) continue
        result += GlassProfileGroup(name, pickerProfiles(members))
    }
    val known = groups.map { it.first }.toSet()
    val orphans = profiles.filter { it.second !in known }
    if (orphans.isNotEmpty()) {
        result += GlassProfileGroup(orphanName, pickerProfiles(orphans))
    }
    return result
}

/**
 * 分组节点选择（295）：先弹分组列表（组名 · 个数 ›，已选节点
 * 所在分组带 ✓），点分组换一层组内节点（标题为组名、首行
 * 返回、已选 ✓+加粗），点节点回调 id。不再整页铺开全部节点
 * （服务分流选节点、分组前置/落地、节点前置代理共用）。
 * [leadingItems] 排在分组列表最前面（如前置代理的「无」/
 * 「节点已删除」），自带 onClick 与 ✓，id 须避开分组下标与
 * 返回行 -1。取消（点外/返回键）走 [onDismiss]，点选与进出
 * 层级不算取消。
 */
fun showGlassGroupedProfileMenu(
    anchor: View,
    header: String,
    groups: List<GlassProfileGroup>,
    selectedId: Long?,
    anchorHighlightInsets: IntArray? = null,
    leadingItems: List<GlassMenuItem> = emptyList(),
    onDismiss: (() -> Unit)? = null,
    onSelect: (Long) -> Unit,
) {
    if (groups.isEmpty() && leadingItems.isEmpty()) {
        onDismiss?.invoke()
        return
    }
    val context = anchor.context
    fun groupSections(): List<GlassMenuSection> = listOf(
        GlassMenuSection(
            header,
            leadingItems + groups.mapIndexed { index, group ->
                GlassMenuItem(
                    id = index,
                    title = "${group.name} · ${group.profiles.size}",
                    checked = group.profiles.any { it.id == selectedId },
                    submenu = {
                        listOf(
                            GlassMenuSection(
                                group.name,
                                listOf(
                                    GlassMenuItem(
                                        id = -1,
                                        title = "‹ " + context.getString(
                                            R.string.glass_picker_back
                                        ),
                                        submenu = { groupSections() },
                                    )
                                ) + group.profiles.mapIndexed { i, profile ->
                                    GlassMenuItem(
                                        id = i,
                                        title = profile.name,
                                        checked = profile.id == selectedId,
                                        onClick = { onSelect(profile.id) },
                                        // 组内同名才有副标题（协议·地址）。
                                        subtitle = profile.subtitle,
                                    )
                                }
                            )
                        )
                    },
                )
            }
        )
    )
    showGlassMenu(
        anchor,
        groupSections(),
        alignToAnchorEnd = true,
        anchorHighlightInsets = anchorHighlightInsets,
        // 节点名长：比普通菜单宽一档，仍夹窗口内不贴边。
        menuMaxWidthDp = 360,
        onDismiss = onDismiss,
    ) { }
}

/**
 * 工具栏 ⋮ 溢出菜单换 GlassMenu（2026-12-21 夜批②：路由/资源页
 * 右上角纯白系统菜单与整套暖白不像同一软件，全仓同类一起换）。
 *
 * 口径：菜单 XML 里原溢出项（showAsAction="never"）改
 * visible="false" 只作模型——不再有可见溢出项，AppCompat 就不
 * 生成系统 ⋮ 与纯白弹窗；另加常驻 action_glass_overflow ⋮
 * 按钮（位置/图标同原溢出按钮）。点它走这里：按 [itemIds] 顺序
 * 读 menu 现状（标题/可用/选中）组装磨砂菜单，点选把原
 * MenuItem 交回原处理（onMenuItemClick/onOptionsItemSelected），
 * 行为不变。不去拦截 AppCompat 内部溢出按钮的点击——那是内部
 * view、菜单刷新会重绑，盲拦不可靠；显式按钮的点击是确定通路。
 *
 * [prepare] 组装前跑一遍状态刷新（原 onPrepareOptionsMenu 的
 * 活，如资源页自动更新勾选），收到本工具栏的 menu。
 */
fun Toolbar.showGlassOverflowMenu(
    itemIds: List<Int>,
    prepare: ((Menu) -> Unit)? = null,
    onItem: (MenuItem) -> Unit,
) {
    prepare?.invoke(menu)
    val items = itemIds.mapNotNull { menu.findItem(it) }.map { item ->
        GlassMenuItem(
            item.itemId, item.title ?: "",
            enabled = item.isEnabled, checked = item.isChecked,
        )
    }
    if (items.isEmpty()) return
    val anchor = menuItemView(R.id.action_glass_overflow) ?: this
    showGlassMenu(anchor, listOf(GlassMenuSection(null, items))) { id ->
        menu.findItem(id)?.let(onItem)
    }
}

/** 关掉当前玻璃菜单（MENU 硬件键开关溢出菜单用）；关了返回 true。 */
fun dismissGlassMenu(): Boolean {
    val popup = activeGlassPopup ?: return false
    if (!popup.isShowing) return false
    popup.dismiss()
    return true
}
