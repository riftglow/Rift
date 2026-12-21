package light.rift.ui

import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.RenderEffect
import android.graphics.Shader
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
import light.rift.database.DataStore
import light.rift.ktx.Logs

/**
 * 首页两个菜单（+添加 / ⋮）光影磨砂（2026-12-18 设计文稿）。
 *
 * 暖白磨砂：底色暖白 #F7F3EC（夜间深暖 #171410），非纯白。
 * 玻璃开时截窗口 1/4 缩略图垫底模糊 18dp、暖白 85% 覆其上，
 * 透出底下光影色块但字糊掉不叠（2026-12-18 真机定：菜单有模糊垫底，
 * 92% 太实看不出透，回 85%；协议弹窗/抽屉无模糊，留 92% 压住底下字）；
 * 只菜单一块磨砂，边上保持清楚
 * ——不做整屏模糊（2026-12-18 用户定）。圆角 18dp，1dp 描边
 * （暖灰 45% / 夜间白 18%），暖深灰柔和阴影。靠右贴屏边，
 * 项间内缩分割线，与协议弹窗同一套暖白语言。
 * 宽度按最长一项收窄贴右上角，不留大片空白。图标与文字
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
)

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
// 避免 +/⋮ 连点叠两层、旧快照 bitmap 与锚点底块无人回收。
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
    // 有模糊垫底时的填充 alpha：默认 85%。节点 ⋮/分享菜单盖在白卡片
    // 上同值显得偏实（2026-12-21 真机），调用方降一档到 78% 对齐
    // 右上角菜单的透感；无模糊时仍 95% 不透字，不受此参数影响。
    fillAlphaWithBackdrop: Int = 0xD9,
    onItem: (Int) -> Unit,
) {
    // anchor 未 attach（视图已销毁/子菜单 post 时页面已切走）不 show，
    // 否则 showAtLocation 拿不到有效 window token 会抛 BadToken。
    if (!anchor.isAttachedToWindow) return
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
    val dividers = mutableListOf<View>()
    // 带尾标（✓/›）行的标题：定宽后再给权重把尾标推到右缘，
    // 测量阶段带权重会把菜单撑到最大宽。
    val trailingTitles = mutableListOf<TextView>()
    sections.forEachIndexed { index, section ->
        // 分隔线先宽 0：MATCH_PARENT 会在 AT_MOST 测量时把菜单撑到
        // 最大宽，收窄失效；量完定宽后再拉满（见下方）。
        if (index > 0) list.addView(View(context).apply {
            setBackgroundColor(dividerColor)
            layoutParams = LinearLayout.LayoutParams(0, context.dp(0.75f))
                .apply { topMargin = context.dp(1f); bottomMargin = context.dp(1f) }
            dividers += this
        })
        section.title?.let { title ->
            list.addView(TextView(context).apply {
                text = title
                textSize = 12f
                setTextColor(headerColor)
                setPadding(context.dp(16f), context.dp(4f), context.dp(16f), 0)
            })
        }
        section.items.forEachIndexed { itemIndex, item ->
            // 项间分割线：左内缩到文字起始处（16+20+12），右留 16。
            if (itemIndex > 0) list.addView(View(context).apply {
                setBackgroundColor(dividerColor)
                layoutParams = LinearLayout.LayoutParams(0, context.dp(0.75f))
                    .apply {
                        marginStart = context.dp(48f)
                        marginEnd = context.dp(16f)
                    }
                dividers += this
            })
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(40f)
                setPadding(context.dp(16f), 0, context.dp(16f), 0)
                isEnabled = item.enabled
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
                                        fillAlphaWithBackdrop, onItem,
                                    )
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
                    imageTintList = android.content.res.ColorStateList.valueOf(
                        if (item.enabled) textColor else headerColor
                    )
                    layoutParams = LinearLayout.LayoutParams(context.dp(20f), context.dp(20f))
                        .apply { marginEnd = context.dp(12f) }
                })
            }
            val titleView = TextView(context).apply {
                text = item.title
                textSize = 15f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(if (item.enabled) textColor else headerColor)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }
            row.addView(titleView)
            if (item.checked || item.submenu != null) trailingTitles += titleView
            if (item.checked) {
                row.addView(TextView(context).apply {
                    text = "✓"
                    textSize = 15f
                    setTextColor(textColor)
                    setPadding(context.dp(12f), 0, 0, 0)
                })
            } else if (item.submenu != null) {
                row.addView(TextView(context).apply {
                    text = "›"
                    textSize = 18f
                    setTextColor(headerColor)
                    setPadding(context.dp(12f), 0, 0, 0)
                })
            }
            list.addView(row)
        }
    }

    // 定位用 window 坐标、尺寸用窗口大小（分屏时窗口不占满屏幕，
    // 用屏幕坐标/屏宽会把菜单推偏、backdrop 也对不齐）。
    val rootView = anchor.rootView
    val windowW = rootView.width.takeIf { it > 0 }
        ?: context.resources.displayMetrics.widthPixels
    val windowH = rootView.height.takeIf { it > 0 }
        ?: context.resources.displayMetrics.heightPixels
    // 宽度按内容收窄：先以最大宽量一遍，取实测宽贴右上角。
    val maxWidth = minOf(context.dp(320f), windowW - context.dp(16f))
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
    // 宽已定，标题权重撑满，✓/› 贴右缘（行尾 padding 16dp 内）。
    trailingTitles.forEach {
        it.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        )
    }
    // 靠右对齐：菜单右缘贴窗口右留 8dp（RTL 贴左），锚点下方 6dp。
    // PopupWindow 是父窗口的子窗口，x/y 按 window 坐标解释。
    val loc = IntArray(2)
    anchor.getLocationInWindow(loc)
    val rtl = anchor.layoutDirection == View.LAYOUT_DIRECTION_RTL
    val x = if (rtl) context.dp(8f)
    else (windowW - width - context.dp(8f)).coerceAtLeast(context.dp(8f))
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
    if (belowH < wantedH && aboveH > belowH) {
        val heightUp = minOf(wantedH, aboveH).coerceAtLeast(1)
        y = loc[1] - context.dp(6f) - heightUp
    }
    val remainingH = windowH - y - context.dp(8f)
    if (remainingH <= 0) return
    val height = minOf(wantedH, remainingH).coerceAtLeast(1)

    // 真磨砂：截锚点所在窗口 1/4 缩略图垫在菜单底下模糊（同抽屉
    // 做法），暖白填充覆其上——透出底下色块、字糊掉不叠。玻璃
    // 关/低内存/Android<12/截不到时无快照，填充改近实色不透字。
    val backdropBitmap = if (glass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (rootView.width > 0 && rootView.height > 0) runCatching {
            Bitmap.createBitmap(
                (rootView.width / 4).coerceAtLeast(1),
                (rootView.height / 4).coerceAtLeast(1),
                Bitmap.Config.ARGB_8888,
            ).also { bmp ->
                val canvas = Canvas(bmp)
                canvas.scale(0.25f, 0.25f)
                rootView.draw(canvas)
            }
        }.getOrNull() else null
    } else null
    // 快照根视图在窗口中的偏移：backdrop 平移须扣掉它，分屏/窗口
    // 不贴屏幕原点时透出的色块才与底下真实内容对齐。
    val rootLoc = IntArray(2)
    rootView.getLocationInWindow(rootLoc)
    var backdropView: ImageView? = null
    val fillAlpha = when {
        !glass -> 0xFF
        backdropBitmap != null -> fillAlphaWithBackdrop // 默认 85%，有模糊垫底不叠字（协议/抽屉无模糊留 92%）
        else -> 0xF2 // 95%，无模糊时不透字
    }
    val fill = ColorUtils.setAlphaComponent(fillBase, fillAlpha)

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
        if (backdropBitmap != null) {
            backdropView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.MATRIX
                setImageBitmap(backdropBitmap)
                // backdrop 自身圆角 outline 裁剪：带 RenderEffect 的
                // 硬件层会绕过父级 clipToOutline，只靠容器裁剪会在
                // 圆角外露直角（协议弹窗 223 教训）。
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, radius)
                    }
                }
                clipToOutline = true
                // 快照放大回窗口尺寸再按菜单在窗口中的位置反向平移
                // （扣快照根视图自身偏移），透出的色块与底下真实
                // 内容对齐，超出部分被圆角裁掉。
                imageMatrix = Matrix().apply {
                    setScale(
                        rootView.width.toFloat() / backdropBitmap.width,
                        rootView.height.toFloat() / backdropBitmap.height,
                    )
                    postTranslate(
                        -(x - rootLoc[0]).toFloat(),
                        -(y - rootLoc[1]).toFloat(),
                    )
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val blur = context.dp(18f).toFloat()
                    setRenderEffect(
                        RenderEffect.createBlurEffect(blur, blur, Shader.TileMode.CLAMP)
                    )
                }
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            backdropView?.let { addView(it) }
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

    // 触发按钮底块，关闭时还原并释放快照。四周内收 4dp，
    // 不贴满按钮格、底边不挨导航栏下缘（2026-12-18 细节）。
    val anchorBg = anchor.background
    anchor.background = android.graphics.drawable.InsetDrawable(
        GradientDrawable().apply {
            cornerRadius = context.dp(9f).toFloat()
            setColor(ColorUtils.setAlphaComponent(0xFFD99B4E.toInt(), 0x33)) // 20%
        },
        context.dp(4f),
    )
    // 清理只跑一次：还原锚点底块、backdrop 先摘 bitmap 再 recycle
    //（直接 recycle 仍挂在 ImageView 上的 bitmap 会画已回收图），
    // 并清全局单例引用。dismiss 与 show 异常共用这一条路。
    var cleaned = false
    fun cleanup() {
        if (cleaned) return
        cleaned = true
        anchor.background = anchorBg
        backdropView?.setImageBitmap(null)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            backdropView?.setRenderEffect(null)
        }
        backdropBitmap?.takeIf { !it.isRecycled }?.recycle()
        if (activeGlassPopup === popup) activeGlassPopup = null
    }
    popup.setOnDismissListener {
        cleanup()
        onPopup?.invoke(null)
    }

    activeGlassPopup = popup
    try {
        // 构建期间 anchor 可能已脱离（页面切走），show 前再查一次。
        if (!anchor.isAttachedToWindow) {
            cleanup()
            onPopup?.invoke(null)
            return
        }
        popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
        onPopup?.invoke(popup)
    } catch (e: Exception) {
        // show 异常（如 activity 正在结束的 BadToken）：清理快照与
        // 底块、不把异常抛给点击处理，菜单没弹出来但不崩。
        Logs.w(e)
        try {
            popup.dismiss()
        } catch (_: Exception) {
            // dismiss 再抛也不挡下面的清理。
        }
        cleanup()
        onPopup?.invoke(null)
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
