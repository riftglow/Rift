package light.rift.ktx

import android.app.ActivityManager
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.FrameLayout
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import light.rift.R
import light.rift.database.DataStore
import java.util.Collections
import java.util.WeakHashMap
import java.util.function.Consumer

/**
 * 弹窗暖白圆角玻璃（2026-12-21 统一）：与玻璃菜单/抽屉/
 * 协议弹窗同一套语言——暖白 #F7F3EC（夜间深暖 #171410）、
 * 圆角 18dp、1dp 白高光内描边、约 90% 填充真半透明
 * （同玻璃菜单档，透上来的是底下真实画面）；弹窗收窄
 * 84% 屏宽、上下留白加大；标题/正文近黑暖棕（夜间暖白）、
 * 确定浅暖杏胶囊、取消纯文字、输入框半透明浅白底淡描边
 * 英文字段默认英文键盘。玻璃关或低内存机改实色，
 * 形状/配色不变。遮罩不加深。
 *
 * 265–267 试过宿主画面快照模糊垫底画磨玻璃，真机结论：
 * 快照位置对不上、点块与底下真实内容不符，看着脏且假
 * （267 用户定「不要快照画的，要真透明」）。269 删快照层，
 * 只留窗口背景 drawable 真半透明（同 GlassMenu 口径，不
 * 依赖系统 blur），cross-window blur 可用时叠加半径。
 * 功能与按钮逻辑不变，只动外观。
 */
private const val DIALOG_GLASS_BLUR_RADIUS = 60
private const val DIALOG_FILL_ALPHA = 0xE6 // 约 90%，同玻璃菜单档

// padded 防留白重复叠加。WeakHashMap 随弹窗回收，不泄漏。
private val dialogPadded: MutableSet<Dialog> =
    Collections.newSetFromMap(WeakHashMap())

// 已完整上过玻璃的弹窗（decor 已有内容时才记）：重复调用
// 直接返回，避免入场动画中途再改宽高/padding 造成跳位卡顿
// （290 视频：弹窗先左上出现、再被收窄推到居中）。
private val dialogGlassApplied: MutableSet<Dialog> =
    Collections.newSetFromMap(WeakHashMap())
private val dialogBlurRegistered: MutableSet<Dialog> =
    Collections.newSetFromMap(WeakHashMap())

// 光标已落到末尾的弹窗：每次显示只落一次。已应用分支
// 会被 OnShow/started/post 反复走到，无条件 setSelection
// 会在用户已点按定位/选中后把光标拽回末尾（审核中危）。
// 标记随 dismiss 清除（decor detach，见
// ensureCursorResetOnDetach）：同一 Dialog 对象重显时
// 重新落末尾，不被上次显示的标记挡住。文本还没填（全
// 空）时不记标记，文本后填、再走 apply 时仍落末尾。
private val dialogCursorPlaced: MutableSet<Dialog> =
    Collections.newSetFromMap(WeakHashMap())
private val dialogCursorResetRegistered: MutableSet<Dialog> =
    Collections.newSetFromMap(WeakHashMap())

private fun collectEditTexts(root: View): List<EditText> {
    val fields = mutableListOf<EditText>()
    fun walk(view: View) {
        if (view is EditText) fields.add(view)
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                walk(view.getChildAt(i))
            }
        }
    }
    walk(root)
    return fields
}

/**
 * dismiss 时清光标标记：Dialog 只有一个 OnDismissListener
 * 槽位、不能抢调用方的，改挂 decor 的 detach——dismiss
 * 时窗口 decor 从 WindowManager 摘下必触发 detach，重显
 * 时 OnShow 再走 apply 重新注册。只注册一次，detach 后
 * 自摘，免得 decor 换代时旧 listener 残留。
 */
private fun Dialog.ensureCursorResetOnDetach() {
    val decor = window?.decorView ?: return
    if (!dialogCursorResetRegistered.add(this)) return
    decor.addOnAttachStateChangeListener(
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                dialogCursorPlaced.remove(this@ensureCursorResetOnDetach)
                dialogCursorResetRegistered
                    .remove(this@ensureCursorResetOnDetach)
                v.removeOnAttachStateChangeListener(this)
            }
        }
    )
}

private fun Context.dp(v: Float): Int =
    (v * resources.displayMetrics.density).toInt()

private val Context.isNight: Boolean
    get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES

/**
 * 给弹窗上暖白圆角磨砂。任何弹窗都可安全调用；优先在
 * show() 之前调用（builder create / DialogFragment created），
 * 宽高与 padding 一次定死，入场动画不再中途跳位。
 */
fun Dialog.applyRiftGlass() {
    ensureCursorResetOnDetach()
    if (this in dialogGlassApplied) {
        // 样式已定死；blur listener 只在显示时注册（未显示的
        // 弹窗不挂 WindowManager listener 泄漏），OnShow 兜底
        // 走到这里补注册。
        if (isShowing) {
            ensureDialogBlur()
            // 打开落最后再核一次（326）：上玻璃时文本可能
            // 还没填（create 后才 setText），post 也可能赶在
            // 填入前跑完。本次显示首次走到这里时把所有输入
            // 框光标落到最后；只落一次，之后 started/post
            // 再走到这里不再无条件 setSelection，不打断用户
            // 已定位/选中的光标。标记 dismiss 时清除，重显
            // 重新落。输入框全空时不记标记——文本后填、再
            // 走到这里时仍落末尾（空框落 0 本就无意义）。
            window?.decorView?.let { root ->
                val fields = collectEditTexts(root)
                val placeCursor = this !in dialogCursorPlaced
                for (field in fields) {
                    // 粗光标再钉一次（327）：显示前钉的可能
                    // 被框架/TIL 后绑定重置成系统细光标。
                    field.applyRiftCursor()
                    if (placeCursor &&
                        field.selectionStart == field.selectionEnd
                    ) {
                        field.setSelection(field.text?.length ?: 0)
                    }
                }
                if (placeCursor &&
                    fields.any { !it.text.isNullOrEmpty() }
                ) {
                    dialogCursorPlaced.add(this)
                }
            }
        }
        return
    }
    val window = window ?: return
    // AppCompat 弹窗的 parentPanel 自带不透明白底（主题
    // windowBackground），只换窗口背景会被面板盖住、仍是纯白
    // 直角框（263 真机 EditTextPreference 弹窗漏网）。清掉
    // decor 与各面板背景，让窗口暖白圆角 drawable 露出来；
    // Material 弹窗面板本就透明，清掉无副作用。
    window.decorView.background = null
    for (id in intArrayOf(
        androidx.appcompat.R.id.parentPanel,
        androidx.appcompat.R.id.topPanel,
        androidx.appcompat.R.id.contentPanel,
        androidx.appcompat.R.id.customPanel,
        androidx.appcompat.R.id.buttonPanel,
    )) {
        window.decorView.findViewById<View>(id)?.background = null
    }
    val lowRam = (context.getSystemService(Context.ACTIVITY_SERVICE)
        as? ActivityManager)?.isLowRamDevice == true
    val glass = DataStore.glassEffect && !lowRam
    if (this is AlertDialog) {
        narrowDialog(window)
        padDialog(window)
    }
    styleDialogWindow(window, glass)
    // 英文字段（服务器/SNI/UUID 等）默认英文键盘；名称类弹窗
    // （配置名称/分组名/路由名称）保留中文输入。按标题判，
    // 数字/密码/多行 URI 等已有 inputType 不动。
    val title = window.decorView
        .findViewById<TextView>(androidx.appcompat.R.id.alertTitle)
        ?.text?.toString()
    val nameTitles = setOf(
        context.getString(R.string.profile_name),
        context.getString(R.string.group_name),
        context.getString(R.string.route_name),
    )
    styleDialogContent(
        window.decorView,
        englishInput = title !in nameTitles,
    )
    if (this is AlertDialog) styleDialogButtons(this)
    // 内容还没装进 decor（如 builder 未 create、DialogFragment
    // 的 view 后挂）时不记完成，显示后再补一次。判据看真实
    // 内容：AlertDialog 的 parentPanel、其余 android.R.id.content
    // 的子 View——decor 本身恒有 content parent，不能拿它判。
    val hasContent = if (this is AlertDialog) {
        window.decorView.findViewById<View>(
            androidx.appcompat.R.id.parentPanel
        ) != null
    } else {
        (window.decorView.findViewById<View>(android.R.id.content)
            as? ViewGroup)?.childCount?.let { it > 0 } == true
    }
    if (hasContent) dialogGlassApplied.add(this)
    if (isShowing) {
        // 首次上玻璃时已在显示：styleDialogContent 已把光标
        // 落到最后，记下已落，后续已应用分支不再重复落。
        // 输入框全空时不记：文本后填时已应用分支还要落。
        if (collectEditTexts(window.decorView)
                .any { !it.text.isNullOrEmpty() }
        ) {
            dialogCursorPlaced.add(this)
        }
        ensureDialogBlur()
    } else if (glass && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        // 显示前先把 blur 半径定好，第一帧就是磨砂不跳变；
        // listener 等显示时再注册，避免未显示弹窗泄漏。
        val windowManager = context.getSystemService(WindowManager::class.java)
        if (windowManager?.isCrossWindowBlurEnabled == true) {
            window.setBackgroundBlurRadius(DIALOG_GLASS_BLUR_RADIUS)
        }
    }
}

/** cross-window blur：显示时注册，开关变化同步，detach 注销并清标记可重显。 */
private fun Dialog.ensureDialogBlur() {
    val window = window ?: return
    val lowRam = (context.getSystemService(Context.ACTIVITY_SERVICE)
        as? ActivityManager)?.isLowRamDevice == true
    if (!DataStore.glassEffect || lowRam ||
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S
    ) {
        // 显示前预设过半径、show 前玻璃被关：清掉残留光晕。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            window.setBackgroundBlurRadius(0)
        }
        return
    }
    val windowManager = context.getSystemService(WindowManager::class.java)
        ?: return
    if (!dialogBlurRegistered.add(this)) return
    // blur 当下关着也注册 listener，显示期间打开能同步半径。
    val listener = Consumer<Boolean> { enabled ->
        window.setBackgroundBlurRadius(
            if (enabled) DIALOG_GLASS_BLUR_RADIUS else 0
        )
    }
    windowManager.addCrossWindowBlurEnabledListener(listener)
    window.decorView.addOnAttachStateChangeListener(
        object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: View) = Unit
            override fun onViewDetachedFromWindow(v: View) {
                windowManager.removeCrossWindowBlurEnabledListener(listener)
                dialogBlurRegistered.remove(this@ensureDialogBlur)
                v.removeOnAttachStateChangeListener(this)
            }
        }
    )
    window.setBackgroundBlurRadius(
        if (windowManager.isCrossWindowBlurEnabled) {
            DIALOG_GLASS_BLUR_RADIUS
        } else 0
    )
}

/** 弹窗收窄：屏宽 84%、上限 380dp，不贴边（二维码等非 AlertDialog 不动）。 */
private fun Dialog.narrowDialog(window: Window) {
    val screenW = context.resources.displayMetrics.widthPixels
    val target = minOf((screenW * 0.84f).toInt(), context.dp(380f))
        .coerceAtLeast(minOf(context.dp(300f), screenW - context.dp(32f)))
    val attrs = window.attributes
    if (attrs.width != target) {
        attrs.width = target
        window.attributes = attrs
    }
}

/** 上下留白加大：parentPanel 顶部 +8dp、底部 +4dp，只加一次。 */
private fun Dialog.padDialog(window: Window) {
    if (this in dialogPadded) return
    val panel = window.decorView
        .findViewById<View>(androidx.appcompat.R.id.parentPanel) ?: return
    dialogPadded.add(this)
    panel.setPadding(
        panel.paddingLeft,
        panel.paddingTop + context.dp(8f),
        panel.paddingRight,
        panel.paddingBottom + context.dp(4f),
    )
}

private fun styleDialogWindow(window: Window, glass: Boolean) {
    val context = window.context
    val night = context.isNight
    val fillBase = if (night) 0xFF171410.toInt() else 0xFFF7F3EC.toInt()
    // 真半透明：约 90% 填充，底下真实画面透上来（同玻璃
    // 菜单档）；玻璃关/低内存实色。
    val fill = ColorUtils.setAlphaComponent(
        fillBase,
        if (glass) DIALOG_FILL_ALPHA else 0xFF,
    )
    // 玻璃态 1dp 白高光内描边；实色态保留暖灰描边。
    val stroke = when {
        glass && night -> ColorUtils.setAlphaComponent(Color.WHITE, 0x33)
        glass -> ColorUtils.setAlphaComponent(Color.WHITE, 0xD9)
        night -> ColorUtils.setAlphaComponent(Color.WHITE, 0x2E)
        else -> ColorUtils.setAlphaComponent(0xFFCBB99F.toInt(), 0x73)
    }
    window.setBackgroundDrawable(GradientDrawable().apply {
        cornerRadius = context.dp(18f).toFloat()
        setColor(fill)
        setStroke(context.dp(1f), stroke)
    })
}

private fun styleDialogContent(
    root: View,
    englishInput: Boolean,
) {
    val context = root.context
    val night = context.isNight
    val textColor = if (night) 0xFFF3EDE4.toInt() else 0xFF2C2621.toInt()
    val secondaryColor = ColorUtils.setAlphaComponent(textColor, 0xB3)
    fun walk(
        view: View,
        inTextInputLayout: Boolean,
        parent: View? = null,
        ancestorTil: TextInputLayout? = null,
    ) {
        when (view) {
            // 自定义布局弹窗（连接测试链接/密码）的 TextInputLayout
            // 自带灰底直角 filled 框，与其它弹窗暖白圆角不一致
            // （2026-12-23 真机漏网）。中央去掉 TIL 框体，输入框
            // 本身统一上圆角框；密码显隐/错误提示功能保留。
            is TextInputLayout -> {
                view.boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_NONE
                view.setBoxBackgroundColor(Color.TRANSPARENT)
                view.setPadding(0, 0, 0, 0)
                // 无尾图标（订阅链接/连接测试链接）禁用错误图标：
                // 错误文字仍在框下显示，不再为可能动态出现的
                // 错误图标预留 48dp 右内边距——312 预留致文字
                // 尾后空一大截、光标离右缘 48dp 点不出来
                // （2026-12-25 真机）。密码眼睛弹窗有尾图标，
                // 不在此列，48dp 照留。
                if (view.endIconMode == TextInputLayout.END_ICON_NONE) {
                    view.errorIconDrawable = null
                }
                // 无 hint 还留标签区高度：标题与输入框之间空一大截、
                // 文字被压到框下半（305 真机）。关掉标签区贴框。
                if (view.hint.isNullOrEmpty()) view.isHintEnabled = false
            }
            is EditText -> {
                styleDialogEditText(
                    view, night, textColor,
                    frame = true, englishInput = englishInput,
                    forceFrame = inTextInputLayout,
                    // 312 审核：Material 把 EditText 收进 TIL
                    // 内部 FrameLayout，直接父级永远不是 TIL，
                    // 此前 endIcon 恒 false、48dp 留白从未生效，
                    // 长密码尾部钻到眼睛图标下。判祖先 TIL。
                    endIcon = ancestorTil?.endIconMode
                        ?.let { it != TextInputLayout.END_ICON_NONE } == true,
                )
                // 直接 setView(EditText) 的弹窗（MTU/WARP license/
                // 域名/面板 URL）自定义视图区无内边距，输入框两边
                // 顶到弹窗边缘；带容器的（DNS 等）容器自带 24dp。
                // 直接挂 FrameLayout 的补左右 24dp 统一。
                if (parent is FrameLayout && !inTextInputLayout) {
                    val lp = view.layoutParams as? ViewGroup.MarginLayoutParams
                    if (lp != null && lp.leftMargin == 0 && lp.rightMargin == 0) {
                        lp.leftMargin = context.dp(24f)
                        lp.rightMargin = context.dp(24f)
                        view.layoutParams = lp
                    }
                }
            }
            // CheckBox/RadioButton 是 Button 子类，此前被按钮
            // 分支吞掉、文字留系统色；与正文同色。
            is CheckBox, is RadioButton -> view.setTextColor(secondaryColor)
            is Button -> Unit // 按钮在 styleDialogButtons 按角色配色
            is ListView -> {
                // 先换 divider 再设高度：setDivider 会把
                // dividerHeight 重置为新 drawable 的固有高度
                // （ColorDrawable 为 0），顺序反了分割线消失。
                view.divider = ColorDrawable(
                    if (night) 0x24FFFFFF else 0x1A2C2218
                )
                view.dividerHeight = context.dp(0.75f)
                // 列表选择弹窗（setItems/单选/多选）行高收紧
                // 到玻璃菜单同档 36dp（336 全软件扫旧大卡：
                // 移动分组已改锚定 GlassMenu，余下居中列表
                // 弹窗的系统行高约 56dp 与菜单语言不一致，
                // 中央一并统一，不逐个调用点改）。行是
                // adapter 滚动回收现造的，挂 hierarchy 监听
                // 新行入列即收紧；已在列的行当场收紧。
                fun compactRow(child: View) {
                    if (child.getTag(R.id.dialog_list_row_styled) == true) return
                    child.setTag(R.id.dialog_list_row_styled, true)
                    val row = child as? TextView ?: return
                    val fontScale = context.resources.configuration.fontScale
                    row.minHeight = maxOf(
                        context.dp(36f), context.dp(36f * fontScale)
                    )
                    row.textSize = 15f
                    row.includeFontPadding = false
                    row.gravity = android.view.Gravity.CENTER_VERTICAL or
                        android.view.Gravity.START
                    // 单选/多选的勾选框 drawable 在行尾/行首，
                    // 左右留白同菜单 16dp，不顶边。
                    row.setPaddingRelative(
                        maxOf(context.dp(16f), row.paddingStart), 0,
                        maxOf(context.dp(16f), row.paddingEnd), 0
                    )
                }
                for (i in 0 until view.childCount) compactRow(view.getChildAt(i))
                view.setOnHierarchyChangeListener(
                    object : ViewGroup.OnHierarchyChangeListener {
                        override fun onChildViewAdded(parent: View, child: View) =
                            compactRow(child)
                        override fun onChildViewRemoved(parent: View, child: View) =
                            Unit
                    }
                )
            }
            is TextView -> {
                // 标题近黑、正文次要色；列表项等普通文本同正文色，
                // 不再留系统纯黑/纯白与暖白底打架。语义色（红
                // 警告等带色相的文字）不全量覆盖，保留原色。
                if (!view.hasSemanticTextColor()) {
                    val isTitle = view.id ==
                        androidx.appcompat.R.id.alertTitle
                    view.setTextColor(
                        if (isTitle) textColor else secondaryColor
                    )
                }
            }
        }
        if (view is ViewGroup) {
            val childInTil = inTextInputLayout || view is TextInputLayout
            val childTil = (view as? TextInputLayout) ?: ancestorTil
            for (i in 0 until view.childCount) {
                walk(view.getChildAt(i), childInTil, view, childTil)
            }
        }
    }
    walk(root, inTextInputLayout = false)
}

/**
 * 文字是否带语义色相（红警告/绿成功等）：RGB 通道差够大才算
 * 带色；黑/白/灰/暖棕正文通道差小，照常统一。alpha 不计。
 */
private fun TextView.hasSemanticTextColor(): Boolean {
    val color = currentTextColor
    val r = Color.red(color)
    val g = Color.green(color)
    val b = Color.blue(color)
    return maxOf(r, g, b) - minOf(r, g, b) > 48
}

private fun styleDialogEditText(
    field: EditText,
    night: Boolean,
    textColor: Int,
    frame: Boolean = true,
    englishInput: Boolean = false,
    endIcon: Boolean = false,
    forceFrame: Boolean = false,
) {
    val context = field.context
    // 已有自定义背景的输入框（如带状态色）不覆盖：只给系统
    // 默认下划线样式的换半透明浅白底 + 极淡白描边（去深色
    // 硬描边）。判据：背景为空或为系统 edit_text drawable。
    // TextInputLayout 内的框背景是 Material 灰底直角 filled，
    // 不在判据内、305 漏网仍灰框，强制换暖白圆角。
    val bgName = field.background?.javaClass?.simpleName
    if (frame && (forceFrame || field.background == null ||
        bgName == "InsetDrawable" || bgName == "StateListDrawable")
    ) {
        val frameDrawable = GradientDrawable().apply {
            cornerRadius = context.dp(12f).toFloat()
            setColor(
                if (night) ColorUtils.setAlphaComponent(Color.WHITE, 0x14)
                else ColorUtils.setAlphaComponent(Color.WHITE, 0x66)
            )
            setStroke(
                context.dp(1f),
                if (night) ColorUtils.setAlphaComponent(Color.WHITE, 0x2E)
                else ColorUtils.setAlphaComponent(Color.WHITE, 0x99)
            )
        }
        field.background = frameDrawable
        // 无清除 ×（2026-12-23 定：键盘删除够、防误删），
        // 左右内边距对称 16dp；带尾图标（密码显隐）右留 48dp
        // 防文字钻到图标下。行距/minHeight 对齐其它弹窗，
        // 不留自定义布局的高行距。文字垂直居中（305 偏下）。
        // 测试并发是小胶囊：内边距收紧、数字居中，不笨重。
        val compact = field.id == R.id.edit_concurrent
        val padStart = context.dp(if (compact) 8f else 16f)
        val padEnd = context.dp(
            when {
                compact -> 8f
                // 只有真有尾图标（密码眼睛）才留 48dp；无尾
                // 图标的 TIL 已在中央禁用错误图标，不会动态
                // 冒出图标压字，右内边距与其它弹窗同为 16dp，
                // 文字尾贴右缘、光标点得出来（2026-12-25）。
                endIcon -> 48f
                else -> 16f
            }
        )
        val padVertical = context.dp(if (compact) 6f else 12f)
        fun applyFrame() {
            field.background = frameDrawable
            field.setPaddingRelative(
                padStart, padVertical, padEnd, padVertical,
            )
            // 真多行顶对齐（312 审核：此前所有字段垂直居中，
            // 镜像链接一行字悬在三行框正中）；单行居中贴框。
            field.gravity = if (field.minLines > 1) {
                android.view.Gravity.TOP or android.view.Gravity.START
            } else {
                android.view.Gravity.CENTER_VERTICAL or
                    if (compact) android.view.Gravity.CENTER_HORIZONTAL
                    else android.view.Gravity.START
            }
            if (field.minLines <= 1) field.includeFontPadding = false
        }
        applyFrame()
        // TextInputLayout 测量时会改框内输入框的背景/上内边距
        // （标签区），post 到布局后重申一次，居中贴框才稳。
        if (forceFrame) field.post { applyFrame() }
        // TIL 内字段定 48dp：尾图标出现时 TIL 测量会把
        // minHeight 抬到图标高，此前定 0 致校验出错时弹窗
        // 打字中途长高跳变（312 审核）。其余字段不设下限。
        field.minHeight = if (forceFrame) context.dp(48f) else 0
        if (field.minLines <= 1) field.setLineSpacing(0f, 1f)
        // 等宽字体是自定义布局遗留，与其它弹窗不一致，去掉。
        if (field.typeface == android.graphics.Typeface.MONOSPACE) {
            field.typeface = android.graphics.Typeface.DEFAULT
        }
    }
    field.setTextColor(textColor)
    field.setHintTextColor(ColorUtils.setAlphaComponent(textColor, 0x80))
    // 选中底色/光标/选柄统一暖琥珀（2026-12-25 真机）：订阅
    // 链接/连接测试链接走 TIL 弹窗，Material 样式把选中底
    // 压成白色、暖白底上看不清，光标柄也是白的；下载测速是
    // 普通 EditTextPreference、暖黄正常。主题已设
    // textColorHighlight，这里中央再钉一遍盖过 TIL 样式，
    // 全软件弹窗输入框同款，不逐个弹窗改。
    field.highlightColor = androidx.core.content.ContextCompat
        .getColor(context, R.color.color_rift_text_highlight)
    // 光标恒可见 + 粗细统一（327，332 改回）：程序化新鲜 2dp 暖琥珀
    // drawable（applyRiftCursor），多行字段不走 EditTextPan
    // 也在这里中央钉死。326 真机两细一粗，post 再钉一次
    // 兜框架/TIL 后绑定重置成系统细光标的时序。
    field.applyRiftCursor()
    field.post { field.applyRiftCursor() }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val accent = if (night) 0xFFE8A33D.toInt() else 0xFFD97706.toInt()
        // 选柄属性只读（无 setter），mutate 后原地上色即可。
        field.textSelectHandleLeft?.mutate()?.setTint(accent)
        field.textSelectHandleRight?.mutate()?.setTint(accent)
        field.textSelectHandle?.mutate()?.setTint(accent)
    }
    if (englishInput) applyEnglishInput(field)
    // 弹窗输入统一单行横向滚动（2026-12-23）：名称、URL、
    // DNS、服务器、UUID、密码等长文本不折行撑高弹窗，光标
    // 始终可见。真多行只认 minLines>1（镜像链接/hosts 均
    // 显式设 3）：EditText 默认 inputType 自带 MULTI_LINE
    // flag，拿它判会把所有普通字段误判多行、单行永不生效
    // （303 链名/下载测速地址仍折两行）。
    if (field.minLines <= 1) {
        field.setSingleLine(true)
        field.setHorizontallyScrolling(true)
        field.maxLines = 1
        // 去多行 flag 防回车换行（同 302 名称口径）。
        field.inputType = field.inputType and
            InputType.TYPE_TEXT_FLAG_MULTI_LINE.inv()
        // 长条手指横滑看全（2026-12-24），点按定位保留。
        field.enableFingerPanScroll()
    }
    // 打开弹窗光标统一落最后（325）：此前有的在最前、有的
    // 在最后——框架 EditTextPreference 自己落最后，自定义
    // 弹窗 setText 后光标停在 0。中央钉死：立即一次，post
    // 再一次兜文本在上玻璃之后才填入的弹窗（post 排到
    // attach 后、用户点按之前）。单行多行同口径。
    field.setSelection(field.text?.length ?: 0)
    // post 兜底只在无选中时落末尾：用户若已长按选中，
    // 无条件 setSelection 会打掉选择工具栏（346）。
    field.post {
        if (field.selectionStart == field.selectionEnd) {
            field.setSelection(field.text?.length ?: 0)
        }
    }
}

/**
 * 英文字段默认英文键盘：普通文本 variation 换 URI +
 * NO_SUGGESTIONS（保留多行等 flag、去掉大写 flag）；数字/
 * 密码/已 URI 的不动。改完若已聚焦，重启输入法生效。
 */
private fun applyEnglishInput(field: EditText) {
    val type = field.inputType
    if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return
    val variation = type and InputType.TYPE_MASK_VARIATION
    if (variation != InputType.TYPE_TEXT_VARIATION_NORMAL) return
    val flags = type and InputType.TYPE_MASK_FLAGS
    val keptFlags = flags and (
        InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        )
    field.inputType = InputType.TYPE_CLASS_TEXT or
        InputType.TYPE_TEXT_VARIATION_URI or
        keptFlags or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
    if (field.isFocused) {
        (field.context.getSystemService(Context.INPUT_METHOD_SERVICE)
            as? InputMethodManager)?.restartInput(field)
    }
}

/**
 * 程序化密码输入框套显隐眼睛（2026-12-28 凭据统一）：
 * 与 layout_password_dialog 同口径——隐藏+眼睛、框体由
 * DialogGlass 中央上暖白圆角。调用方先把 inputType 设
 * 密码型，再把返回的容器放进弹窗。
 */
fun EditText.withPasswordToggle(
    horizontalMarginDp: Int = 0,
): TextInputLayout {
    val til = TextInputLayout(context)
    til.boxBackgroundMode = TextInputLayout.BOX_BACKGROUND_NONE
    til.isHintEnabled = false
    til.endIconMode = TextInputLayout.END_ICON_PASSWORD_TOGGLE
    val margin = (horizontalMarginDp *
        context.resources.displayMetrics.density).toInt()
    til.layoutParams = ViewGroup.MarginLayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    ).apply {
        marginStart = margin
        marginEnd = margin
    }
    til.addView(this)
    return til
}

private fun styleDialogButtons(dialog: AlertDialog) {
    val night = dialog.context.isNight
    val textColor = if (night) 0xFFF3EDE4.toInt() else 0xFF2C2621.toInt()
    // 确定焦糖字 + 浅暖杏胶囊底（主操作一眼锁定），取消/中性
    // 纯文字次要色；按钮逻辑与文案不变。
    val accent = if (night) 0xFFE8B36A.toInt() else 0xFFA66A1F.toInt()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.let { button ->
        val context = button.context
        button.setTextColor(accent)
        fun capsule(color: Int) = GradientDrawable().apply {
            cornerRadius = context.dp(999f).toFloat()
            setColor(color)
        }
        button.background = StateListDrawable().apply {
            addState(
                intArrayOf(android.R.attr.state_pressed),
                capsule(if (night) 0xFF3D2E1B.toInt() else 0xFFF6D29A.toInt()),
            )
            addState(
                intArrayOf(),
                capsule(if (night) 0xFF2A2113.toInt() else 0xFFFFEBD4.toInt()),
            )
        }
        button.stateListAnimator = null
        button.setPadding(
            context.dp(20f), context.dp(8f),
            context.dp(20f), context.dp(8f),
        )
        (button.layoutParams as? ViewGroup.MarginLayoutParams)?.let { lp ->
            lp.marginStart = context.dp(8f)
            button.layoutParams = lp
        }
    }
    dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        ?.setTextColor(ColorUtils.setAlphaComponent(textColor, 0xB3))
    dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
        ?.setTextColor(ColorUtils.setAlphaComponent(textColor, 0xB3))
}

/**
 * Material dialog builder that applies [Dialog.applyRiftGlass] to every
 * dialog it produces. Use this instead of [MaterialAlertDialogBuilder]
 * for all dialogs; the call sites are a mechanical rename.
 */
class RiftAlertDialogBuilder : MaterialAlertDialogBuilder {
    constructor(context: Context) : super(context)
    constructor(context: Context, themeResId: Int) : super(context, themeResId)

    override fun show(): AlertDialog = super.show()

    override fun create(): AlertDialog = super.create().also { dialog ->
        // 显示前就上玻璃：先 create 装好内容（builder.create
        // 本身不 installContent），宽高/padding 一次定死，入场
        // 动画全程同一尺寸，不再先左上出现再跳到居中（290）。
        // OnShow 只作兜底补 blur 注册。
        runCatching { dialog.create() }.onFailure { Logs.w(it) }
        dialog.applyRiftGlass()
        dialog.setOnShowListener { dialog.applyRiftGlass() }
    }
}

/**
 * 框架 Preference 弹窗（EditTextPreference 等）走框架自己的
 * DialogFragment，不是 RiftAlertDialogBuilder 建的，不会自己上玻璃。
 * 弹窗显示后，找到它的 DialogFragment，手动上玻璃。
 * dialog 还没显示时，OnShowListener 会在显示时再上一次，兜底。
 */
fun androidx.fragment.app.FragmentManager.applyGlassToPreferenceDialog() {
    try {
        executePendingTransactions()
    } catch (_: Exception) {
        // 执行不了也不放弃：下方 post 到下一帧再找一次。
    }
    val apply = {
        val frag = findFragmentByTag(
            "androidx.preference.PreferenceFragment.DIALOG"
        ) as? androidx.fragment.app.DialogFragment
        frag?.dialog?.let { dialog ->
            dialog.setOnShowListener { dialog.applyRiftGlass() }
            dialog.applyRiftGlass()
            // 内容可能还没装进 decor（按钮/EditText 找不到），
            // 下一帧再上一次兜底。
            dialog.window?.decorView?.post { dialog.applyRiftGlass() }
        }
    }
    apply()
    // 263 真机漏网：show() 是异步 commit，此刻 dialog 可能还没
    // 建好/没显示，旧代码 frag.dialog 为空直接 return，玻璃永远
    // 没上。post 到下一帧重试，配合全局生命周期钩子双兜底。
    android.os.Handler(android.os.Looper.getMainLooper()).post { apply() }
}

/**
 * 全局弹窗玻璃钩子（2026-12-21，263 漏网修复）：注册在
 * Activity 的 supportFragmentManager 上（recursive 覆盖所有子
 * FragmentManager），任何 DialogFragment 一 activityCreated（显示前）
 * 就给它的 Dialog 上玻璃——框架 Preference 弹窗、
 * AlertDialogFragment、二维码弹窗全覆盖，不再靠各页面
 * onDisplayPreferenceDialog 手动找 tag（时机太早 dialog
 * 还没建好会静默漏掉）。显示前定死宽高，入场不跳位（290）；
 * started/OnShow 只作兜底，已完整应用时直返。
 * 直接 show() 的 RiftAlertDialogBuilder 弹窗不走 Fragment，
 * 由 builder 在 create 时上玻璃。
 */
fun androidx.fragment.app.FragmentManager.registerRiftDialogGlass() {
    registerFragmentLifecycleCallbacks(
        object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
            // onFragmentCreated 时 DialogFragment 的 dialog 还没建
            // （要到 prepareDialog/onCreateDialog），钩子会空转；
            // activityCreated 时 dialog 已建、view 已挂、尚未 show。
            override fun onFragmentActivityCreated(
                fm: androidx.fragment.app.FragmentManager,
                f: androidx.fragment.app.Fragment,
                savedInstanceState: android.os.Bundle?,
            ) {
                val dialog = (f as? androidx.fragment.app.DialogFragment)
                    ?.dialog ?: return
                // 先 create 装好内容再上玻璃，全部在 show 前完成；
                // create 幂等，show 时不会重复装。个别弹窗 create
                // 异常记日志不挡显示，started 兜底再上。
                runCatching { dialog.create() }
                    .onFailure { Logs.w(it) }
                dialog.setOnShowListener { dialog.applyRiftGlass() }
                dialog.applyRiftGlass()
            }

            override fun onFragmentStarted(
                fm: androidx.fragment.app.FragmentManager,
                f: androidx.fragment.app.Fragment,
            ) {
                val dialog = (f as? androidx.fragment.app.DialogFragment)
                    ?.dialog ?: return
                dialog.setOnShowListener { dialog.applyRiftGlass() }
                dialog.applyRiftGlass()
                dialog.window?.decorView?.post { dialog.applyRiftGlass() }
            }
        },
        true,
    )
}
