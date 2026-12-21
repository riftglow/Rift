package light.rift.ktx

import android.app.Activity
import android.app.ActivityManager
import android.app.Dialog
import android.content.Context
import android.content.ContextWrapper
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import light.rift.R
import light.rift.database.DataStore
import java.util.Collections
import java.util.WeakHashMap
import java.util.function.Consumer

/**
 * 弹窗暖白圆角磨砂（2026-12-21 统一，265 优化）：与玻璃
 * 菜单/抽屉/协议弹窗同一套语言——暖白 #F7F3EC（夜间深暖
 * #171410）、圆角 18dp、1dp 白高光内描边；宿主画面快照
 * 逐级减半过滤缩小到 1/16 模糊垫底 + 82% 填充真磨玻璃
 * （抓不到退 92% 真半透明）；
 * 弹窗收窄 84% 屏宽、上下留白加大；标题/正文近黑暖棕
 * （夜间暖白）、确定浅暖杏胶囊、取消纯文字、输入框半透明
 * 浅白底淡描边 + × 清空、英文字段默认英文键盘。玻璃关或
 * 低内存机改实色，形状/配色不变。遮罩不加深。
 *
 * 此前（-35 起）只做 cross-window blur + 背景 alpha，2026-12-02
 * 真机结论小米 blur 不生效后 alpha 回 255，弹窗实际是系统纯白
 * 直角框，与现设计不一致；本次改为直接换窗口背景 drawable
 * 真半透明（同 GlassMenu 口径，不依赖系统 blur），blur 可用
 * 时叠加半径。功能与按钮逻辑不变，只动外观。
 */
private const val DIALOG_GLASS_BLUR_RADIUS = 60
private const val DIALOG_FILL_ALPHA = 0xEB // 92%，同玻璃菜单（无快照时）
// 82%，快照模糊垫底时。266 真机 90%+1/32 糊看不出透明：
// 快照是不透明位图，鬼影只剩填充透出的那部分，90% 只透
// 10% 还被糊掉边缘；菜单 92% 真半透透的是锐边反而显透。
// 265 的 82% 发脏是快照点采样之过，266 逐级减半已修
// 干净，填充降回 82%（透 18% 模糊色块）才有玻璃感。
private const val DIALOG_FROST_FILL_ALPHA = 0xD1

// 快照模糊状态：弹窗 -> 1/16 缩小快照；attempted 防重复抓取，
// padded 防留白重复叠加。WeakHashMap 随弹窗回收，不泄漏。
private val dialogSnapshots = WeakHashMap<Dialog, Bitmap>()
private val dialogSnapshotAttempted: MutableSet<Dialog> =
    Collections.newSetFromMap(WeakHashMap())
private val dialogPadded: MutableSet<Dialog> =
    Collections.newSetFromMap(WeakHashMap())
private val clearIcons = WeakHashMap<EditText, Drawable>()

private fun Context.dp(v: Float): Int =
    (v * resources.displayMetrics.density).toInt()

private val Context.isNight: Boolean
    get() = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
        Configuration.UI_MODE_NIGHT_YES

/** 给已显示的弹窗上暖白圆角磨砂。任何弹窗都可安全调用。 */
fun Dialog.applyRiftGlass() {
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
    styleDialogWindow(window, glass, dialogSnapshots[this])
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
    styleDialogContent(window.decorView, englishInput = title !in nameTitles)
    if (this is AlertDialog) styleDialogButtons(this)
    if (glass) scheduleSnapshot(this, window)
    if (!glass || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
    val windowManager = context.getSystemService(WindowManager::class.java)
        ?: return
    if (!windowManager.isCrossWindowBlurEnabled) return
    // blur 开关变化时同步半径；decor detach 时注销。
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
                v.removeOnAttachStateChangeListener(this)
            }
        }
    )
    window.setBackgroundBlurRadius(DIALOG_GLASS_BLUR_RADIUS)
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
    if (!dialogPadded.add(this)) return
    val panel = window.decorView
        .findViewById<View>(androidx.appcompat.R.id.parentPanel) ?: return
    panel.setPadding(
        panel.paddingLeft,
        panel.paddingTop + context.dp(8f),
        panel.paddingRight,
        panel.paddingBottom + context.dp(4f),
    )
}

/**
 * 真磨玻璃快照（2026-12-21）：抓宿主 Activity 在弹窗区域的画面，
 * 全尺寸绘制后逐级减半、过滤缩小到 1/16，放大双线性即模糊，
 * 底字糊成色块不透字。不能直接 1/16 缩小绘制——那是点采样，
 * 字笔画碎成黑斑、放大后发花发脏（265 真机）。不用
 * RenderEffect——硬件层会绕过圆角裁剪露直角（224 教训）；
 * 裁剪在 FrostedDrawable 里用 clipPath 做。抓不到（无宿主/
 * 尺寸未定）就保持 92% 真半透明，不假报。
 */
private fun scheduleSnapshot(dialog: Dialog, window: Window) {
    if (dialogSnapshots.containsKey(dialog)) return
    if (!dialogSnapshotAttempted.add(dialog)) return
    // 双 post：等收窄后的布局落定再抓，位置/尺寸才准。
    window.decorView.post {
        window.decorView.post {
            val bitmap = captureSnapshot(dialog, window)
            if (bitmap == null) {
                dialogSnapshotAttempted.remove(dialog)
                return@post
            }
            dialogSnapshots[dialog] = bitmap
            val lowRam = (dialog.context
                .getSystemService(Context.ACTIVITY_SERVICE)
                as? ActivityManager)?.isLowRamDevice == true
            styleDialogWindow(
                window, DataStore.glassEffect && !lowRam, bitmap
            )
            window.decorView.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        v.removeOnAttachStateChangeListener(this)
                        dialogSnapshots.remove(dialog)?.recycle()
                        dialogSnapshotAttempted.remove(dialog)
                        // dialogPadded 不清：同一弹窗重显时面板留白
                        // 已在，不能再叠一遍。
                    }
                }
            )
        }
    }
}

private fun captureSnapshot(dialog: Dialog, window: Window): Bitmap? {
    val activity = dialog.ownerActivity ?: run {
        var ctx: Context? = dialog.context
        var found: Activity? = null
        while (ctx is ContextWrapper) {
            if (ctx is Activity) {
                found = ctx
                break
            }
            ctx = ctx.baseContext
        }
        found
    } ?: return null
    val decor = window.decorView
    val host = activity.window?.decorView ?: return null
    if (decor.width <= 0 || decor.height <= 0 || host === decor) return null
    if (!dialog.isShowing) return null
    val dialogLoc = IntArray(2).also { decor.getLocationOnScreen(it) }
    val hostLoc = IntArray(2).also { host.getLocationOnScreen(it) }
    // 全尺寸抓取（超宽弹窗先半尺寸，防瞬时内存过大），再逐级
    // 减半过滤缩小：每级都是面积平均，字笔画化成均匀色块，
    // 不留点采样的黑斑。目标约 1/16，底字不可辨、色块形状
    // 还在（1/32 糊过头，266 真机看不出透明）。
    val preScale = if (decor.width > 1600 || decor.height > 2400) 0.5f else 1f
    var bitmap = Bitmap.createBitmap(
        maxOf(1, (decor.width * preScale).toInt()),
        maxOf(1, (decor.height * preScale).toInt()),
        Bitmap.Config.ARGB_8888,
    )
    val canvas = Canvas(bitmap)
    canvas.scale(preScale, preScale)
    canvas.translate(
        -(dialogLoc[0] - hostLoc[0]).toFloat(),
        -(dialogLoc[1] - hostLoc[1]).toFloat(),
    )
    // 宿主画面先铺页面底色，透明区域不露黑。
    canvas.drawColor(
        if (dialog.context.isNight) 0xFF121212.toInt() else 0xFFF4F1EB.toInt()
    )
    host.draw(canvas)
    val targetW = maxOf(1, decor.width / 16)
    val targetH = maxOf(1, decor.height / 16)
    while (bitmap.width > targetW * 2 || bitmap.height > targetH * 2) {
        val next = Bitmap.createScaledBitmap(
            bitmap,
            maxOf(targetW, bitmap.width / 2),
            maxOf(targetH, bitmap.height / 2),
            true,
        )
        if (next !== bitmap) bitmap.recycle()
        bitmap = next
    }
    if (bitmap.width != targetW || bitmap.height != targetH) {
        val next = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        if (next !== bitmap) bitmap.recycle()
        bitmap = next
    }
    return bitmap
}

/** 快照模糊 + 暖白填充 + 1dp 白高光内描边，圆角裁剪一体。 */
private class FrostedDrawable(
    private val snapshot: Bitmap,
    private val fillColor: Int,
    private val strokeColor: Int,
    private val cornerRadius: Float,
    private val strokeWidth: Float,
) : Drawable() {
    private val bitmapPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = fillColor
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = strokeColor
        style = Paint.Style.STROKE
        this.strokeWidth = strokeWidth
    }
    private var drawableAlpha = 0xFF

    override fun draw(canvas: Canvas) {
        val rect = RectF(bounds)
        val path = Path().apply { addRoundRect(rect, cornerRadius, cornerRadius, Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(path)
        bitmapPaint.alpha = drawableAlpha
        canvas.drawBitmap(snapshot, null, rect, bitmapPaint)
        fillPaint.alpha = Color.alpha(fillColor) * drawableAlpha / 0xFF
        canvas.drawRect(rect, fillPaint)
        canvas.restore()
        val inset = strokeWidth / 2f
        val strokeRect = RectF(rect).apply { inset(inset, inset) }
        strokePaint.alpha = Color.alpha(strokeColor) * drawableAlpha / 0xFF
        canvas.drawRoundRect(
            strokeRect,
            cornerRadius - inset, cornerRadius - inset, strokePaint,
        )
    }

    override fun setAlpha(alpha: Int) {
        drawableAlpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        bitmapPaint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

private fun styleDialogWindow(window: Window, glass: Boolean, snapshot: Bitmap?) {
    val context = window.context
    val night = context.isNight
    val fillBase = if (night) 0xFF171410.toInt() else 0xFFF7F3EC.toInt()
    val frosted = glass && snapshot != null && !snapshot.isRecycled
    val fill = ColorUtils.setAlphaComponent(
        fillBase,
        when {
            !glass -> 0xFF
            frosted -> DIALOG_FROST_FILL_ALPHA
            else -> DIALOG_FILL_ALPHA
        },
    )
    // 玻璃态 1dp 白高光内描边；实色态保留暖灰描边。
    val stroke = when {
        glass && night -> ColorUtils.setAlphaComponent(Color.WHITE, 0x33)
        glass -> ColorUtils.setAlphaComponent(Color.WHITE, 0xD9)
        night -> ColorUtils.setAlphaComponent(Color.WHITE, 0x2E)
        else -> ColorUtils.setAlphaComponent(0xFFCBB99F.toInt(), 0x73)
    }
    if (frosted) {
        window.setBackgroundDrawable(
            FrostedDrawable(
                snapshot!!, fill, stroke,
                context.dp(18f).toFloat(), context.dp(1f).toFloat(),
            )
        )
    } else {
        window.setBackgroundDrawable(GradientDrawable().apply {
            cornerRadius = context.dp(18f).toFloat()
            setColor(fill)
            setStroke(context.dp(1f), stroke)
        })
    }
}

private fun styleDialogContent(root: View, englishInput: Boolean) {
    val context = root.context
    val night = context.isNight
    val textColor = if (night) 0xFFF3EDE4.toInt() else 0xFF2C2621.toInt()
    val secondaryColor = ColorUtils.setAlphaComponent(textColor, 0xB3)
    fun walk(view: View, inTextInputLayout: Boolean) {
        when (view) {
            // TextInputLayout 内的输入框自带框体（描边/底色由
            // TIL 画），再套一层圆角底就是双框——只统一字色。
            is EditText -> styleDialogEditText(
                view, night, textColor,
                frame = !inTextInputLayout, englishInput = englishInput,
            )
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
            for (i in 0 until view.childCount) {
                walk(view.getChildAt(i), childInTil)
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
) {
    val context = field.context
    // 已有自定义背景的输入框（如带状态色）不覆盖：只给系统
    // 默认下划线样式的换半透明浅白底 + 极淡白描边（去深色
    // 硬描边）。判据：背景为空或为系统 edit_text drawable。
    val bgName = field.background?.javaClass?.simpleName
    if (frame && (field.background == null || bgName == "InsetDrawable" ||
        bgName == "StateListDrawable")
    ) {
        field.background = GradientDrawable().apply {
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
        // 右侧留 × 清空位。
        field.setPadding(
            context.dp(16f), context.dp(12f),
            context.dp(40f), context.dp(12f),
        )
    }
    field.setTextColor(textColor)
    field.setHintTextColor(ColorUtils.setAlphaComponent(textColor, 0x80))
    if (frame) installClearButton(field, night, textColor)
    if (englishInput) applyEnglishInput(field)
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

/** 输入框右侧 × 一键清空：有字才显示，点右侧区域清空。 */
private fun installClearButton(field: EditText, night: Boolean, textColor: Int) {
    if (clearIcons.containsKey(field)) return
    val context = field.context
    // 已有尾部 drawable 的不抢位。
    if (field.compoundDrawablesRelative[2] != null) return
    val icon = ContextCompat.getDrawable(context, R.drawable.ic_navigation_close)
        ?.mutate() ?: return
    icon.setTint(ColorUtils.setAlphaComponent(textColor, 0x80))
    val size = context.dp(18f)
    icon.setBounds(0, 0, size, size)
    clearIcons[field] = icon
    if (field.paddingEnd < context.dp(40f)) {
        field.setPadding(
            field.paddingLeft, field.paddingTop,
            context.dp(40f), field.paddingBottom,
        )
    }
    fun refresh() {
        val drawables = field.compoundDrawablesRelative
        field.setCompoundDrawablesRelative(
            drawables[0], drawables[1],
            if (field.text.isNullOrEmpty()) null else icon,
            drawables[3],
        )
    }
    field.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        override fun afterTextChanged(s: Editable?) = refresh()
    })
    field.setOnTouchListener { v, event ->
        val rtl = v.layoutDirection == View.LAYOUT_DIRECTION_RTL
        val inClearArea = if (rtl) {
            event.x < context.dp(40f)
        } else {
            event.x > v.width - context.dp(40f)
        }
        if (inClearArea && !field.text.isNullOrEmpty()) {
            if (event.action == MotionEvent.ACTION_UP) {
                field.setText("")
                field.setSelection(0)
            }
            true
        } else {
            false
        }
    }
    refresh()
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
 * FragmentManager），任何 DialogFragment 一 started 就给它的
 * Dialog 上玻璃——框架 Preference 弹窗、AlertDialogFragment、
 * 二维码弹窗全覆盖，不再靠各页面 onDisplayPreferenceDialog
 * 手动找 tag（时机太早 dialog 还没建好会静默漏掉）。
 * 直接 show() 的 RiftAlertDialogBuilder 弹窗不走 Fragment，
 * 由 builder 自己的 OnShowListener 覆盖。
 */
fun androidx.fragment.app.FragmentManager.registerRiftDialogGlass() {
    registerFragmentLifecycleCallbacks(
        object : androidx.fragment.app.FragmentManager.FragmentLifecycleCallbacks() {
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
