package light.rift.ui

import android.app.ActivityManager
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.RenderEffect
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.ViewGroup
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

/**
 * 首页两个菜单（+添加 / ⋮）光影磨砂（2026-12-18 设计文稿）。
 *
 * 高不透明度毛玻璃：填充 #FFFDF9 84%（夜间 #1E1E1E 84%），圆角 18dp，
 * 1dp 描边（白 70% / 夜间白 18%），暖深灰柔和阴影；底层内容实时
 * 高斯模糊 18dp（复用抽屉景深虚化的 RenderEffect 路子，虚化工具栏
 * 以下的首页内容，工具栏与触发按钮保持清晰）。触发按钮展开时加
 * 圆角 11dp 暖琥珀 20% 底块标明归属。
 *
 * 玻璃开关关、Android <12 或低内存机：不模糊、底色改实色（半透明
 * 无模糊会透字重叠，2026-12-02 弹窗真机结论），形状/图标/分组不变。
 * 菜单项点击仍走原 MenuItem 与 onMenuItemClick，行为不变。
 */
class GlassMenuItem(
    val id: Int,
    val title: CharSequence,
    val iconRes: Int = 0,
    val danger: Boolean = false,
    val enabled: Boolean = true,
    val checked: Boolean = false,
    val submenu: (() -> List<GlassMenuSection>)? = null,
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

/**
 * 弹出磨砂菜单。[blurTargets] 为菜单底下要虚化的首页内容（工具栏
 * 以下）；[onItem] 收到被点项 id。子菜单在同一锚点换一层新弹窗。
 */
fun showGlassMenu(
    anchor: View,
    blurTargets: List<View>,
    sections: List<GlassMenuSection>,
    onItem: (Int) -> Unit,
) {
    val context = anchor.context
    val night = context.isNight
    val lowRam = (context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
        ?.isLowRamDevice == true
    val blur = DataStore.glassEffect && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !lowRam

    val fillBase = if (night) 0xFF1E1E1E.toInt() else 0xFFFFFDF9.toInt()
    val fill = if (blur) ColorUtils.setAlphaComponent(fillBase, 0xD6) else fillBase
    val stroke = if (night) ColorUtils.setAlphaComponent(Color.WHITE, 0x2E)
    else ColorUtils.setAlphaComponent(Color.WHITE, 0xB3)
    val textColor = if (night) 0xFFF3EDE4.toInt() else 0xFF2C2621.toInt()
    val headerColor = ColorUtils.setAlphaComponent(textColor, 0x8C) // 55%
    val dividerColor = if (night) 0x1FFFFFFF else 0x14000000
    val amber = if (night) 0xFFE8A33D.toInt() else 0xFFC47A2B.toInt()
    val brick = if (night) 0xFFE08A7A.toInt() else 0xFFB8543F.toInt()

    val list = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, context.dp(6f), 0, context.dp(6f))
    }
    var popup: PopupWindow? = null
    sections.forEachIndexed { index, section ->
        if (index > 0) list.addView(View(context).apply {
            setBackgroundColor(dividerColor)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, context.dp(0.75f)
            ).apply { topMargin = context.dp(4f); bottomMargin = context.dp(4f) }
        })
        section.title?.let { title ->
            list.addView(TextView(context).apply {
                text = title
                textSize = 12f
                setTextColor(headerColor)
                setPadding(context.dp(16f), context.dp(8f), context.dp(16f), context.dp(2f))
            })
        }
        section.items.forEach { item ->
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = context.dp(46f)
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
                        if (sub != null) {
                            popup?.dismiss()
                            anchor.post { showGlassMenu(anchor, blurTargets, sub(), onItem) }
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
                        if (item.danger) brick else amber
                    )
                    layoutParams = LinearLayout.LayoutParams(context.dp(20f), context.dp(20f))
                        .apply { marginEnd = context.dp(12f) }
                })
            }
            row.addView(TextView(context).apply {
                text = item.title
                textSize = 15f
                setTextColor(if (item.danger) brick else textColor)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            if (item.checked) {
                row.addView(TextView(context).apply {
                    text = "✓"
                    textSize = 15f
                    setTextColor(amber)
                })
            } else if (item.submenu != null) {
                row.addView(TextView(context).apply {
                    text = "›"
                    textSize = 18f
                    setTextColor(headerColor)
                })
            }
            list.addView(row)
        }
    }

    val scroll = ScrollView(context).apply {
        isVerticalScrollBarEnabled = false
        addView(list)
        background = GradientDrawable().apply {
            cornerRadius = context.dp(18f).toFloat()
            setColor(fill)
            setStroke(context.dp(1f), stroke)
        }
        clipToOutline = true
        elevation = context.dp(14f).toFloat()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val shadow = ColorUtils.setAlphaComponent(0xFF2C2218.toInt(), 0xFF)
            outlineSpotShadowColor = shadow
            outlineAmbientShadowColor = shadow
        }
    }

    val screenW = context.resources.displayMetrics.widthPixels
    val screenH = context.resources.displayMetrics.heightPixels
    val width = minOf(context.dp(284f), screenW - context.dp(24f))
    popup = PopupWindow(scroll, width, ViewGroup.LayoutParams.WRAP_CONTENT, true).apply {
        isOutsideTouchable = true
        elevation = context.dp(14f).toFloat()
        setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
    }
    // 高度封顶 72% 屏高，长菜单（手动输入协议列表）内部滚动。
    list.measure(
        View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.UNSPECIFIED
    )
    if (list.measuredHeight > screenH * 72 / 100) {
        popup.height = screenH * 72 / 100
    }

    // 触发按钮底块 + 底层虚化，关闭时还原。
    val anchorBg = anchor.background
    anchor.background = GradientDrawable().apply {
        cornerRadius = context.dp(11f).toFloat()
        setColor(ColorUtils.setAlphaComponent(0xFFD99B4E.toInt(), 0x33)) // 20%
    }
    if (blur && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val radius = context.dp(18f).toFloat()
        blurTargets.forEach {
            it.setRenderEffect(
                RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP)
            )
        }
    }
    popup.setOnDismissListener {
        anchor.background = anchorBg
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            blurTargets.forEach { it.setRenderEffect(null) }
        }
    }

    // 右对齐锚点右缘（留 8dp 边距），锚点下方 6dp。
    val loc = IntArray(2)
    anchor.getLocationOnScreen(loc)
    val x = (loc[0] + anchor.width - width).coerceIn(context.dp(8f), screenW - width - context.dp(8f))
    val y = loc[1] + anchor.height + context.dp(6f)
    popup.showAtLocation(anchor, Gravity.NO_GRAVITY, x, y)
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
