package light.rift.ktx

import android.app.ActivityManager
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.RadioButton
import android.widget.ListView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.graphics.ColorUtils
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import light.rift.database.DataStore
import java.util.function.Consumer

/**
 * 弹窗暖白圆角磨砂（2026-12-21 统一）：与玻璃菜单/抽屉/协议
 * 弹窗同一套语言——暖白 #F7F3EC（夜间深暖 #171410）真半透明
 * 92%、圆角 18dp、1dp 暖灰描边；标题/正文近黑暖棕（夜间
 * 暖白）、确定按钮焦糖色、取消/中性按钮次要色、输入框暖白
 * 圆角底。玻璃关或低内存机改实色，形状/配色不变。
 *
 * 此前（-35 起）只做 cross-window blur + 背景 alpha，2026-12-02
 * 真机结论小米 blur 不生效后 alpha 回 255，弹窗实际是系统纯白
 * 直角框，与现设计不一致；本次改为直接换窗口背景 drawable
 * 真半透明（同 GlassMenu 口径，不依赖系统 blur），blur 可用
 * 时叠加半径。功能与按钮逻辑不变，只动外观。
 */
private const val DIALOG_GLASS_BLUR_RADIUS = 60
private const val DIALOG_FILL_ALPHA = 0xEB // 92%，同玻璃菜单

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
    styleDialogWindow(window, glass)
    styleDialogContent(window.decorView)
    if (this is AlertDialog) styleDialogButtons(this)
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

private fun styleDialogWindow(window: Window, glass: Boolean) {
    val context = window.context
    val night = context.isNight
    val fillBase = if (night) 0xFF171410.toInt() else 0xFFF7F3EC.toInt()
    val fill = ColorUtils.setAlphaComponent(
        fillBase, if (glass) DIALOG_FILL_ALPHA else 0xFF
    )
    val stroke = if (night) {
        ColorUtils.setAlphaComponent(Color.WHITE, 0x2E)
    } else {
        ColorUtils.setAlphaComponent(0xFFCBB99F.toInt(), 0x73)
    }
    window.setBackgroundDrawable(GradientDrawable().apply {
        cornerRadius = context.dp(18f).toFloat()
        setColor(fill)
        setStroke(context.dp(1f), stroke)
    })
}

private fun styleDialogContent(root: View) {
    val context = root.context
    val night = context.isNight
    val textColor = if (night) 0xFFF3EDE4.toInt() else 0xFF2C2621.toInt()
    val secondaryColor = ColorUtils.setAlphaComponent(textColor, 0xB3)
    fun walk(view: View, inTextInputLayout: Boolean) {
        when (view) {
            // TextInputLayout 内的输入框自带框体（描边/底色由
            // TIL 画），再套一层圆角底就是双框——只统一字色。
            is EditText -> styleDialogEditText(
                view, night, textColor, frame = !inTextInputLayout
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
) {
    val context = field.context
    // 已有自定义背景的输入框（如带状态色）不覆盖：只给系统
    // 默认下划线样式的换暖白圆角底。判据：背景为空或为系统
    // edit_text drawable 时才换。
    val bgName = field.background?.javaClass?.simpleName
    if (frame && (field.background == null || bgName == "InsetDrawable" ||
        bgName == "StateListDrawable")
    ) {
        field.background = GradientDrawable().apply {
            cornerRadius = context.dp(12f).toFloat()
            setColor(
                if (night) ColorUtils.setAlphaComponent(Color.WHITE, 0x14)
                else ColorUtils.setAlphaComponent(Color.WHITE, 0x8C)
            )
            setStroke(
                context.dp(1f),
                if (night) ColorUtils.setAlphaComponent(Color.WHITE, 0x2E)
                else ColorUtils.setAlphaComponent(0xFFCBB99F.toInt(), 0x73)
            )
        }
        field.setPadding(
            context.dp(16f), context.dp(12f),
            context.dp(16f), context.dp(12f),
        )
    }
    field.setTextColor(textColor)
    field.setHintTextColor(ColorUtils.setAlphaComponent(textColor, 0x80))
}

private fun styleDialogButtons(dialog: AlertDialog) {
    val night = dialog.context.isNight
    val textColor = if (night) 0xFFF3EDE4.toInt() else 0xFF2C2621.toInt()
    // 确定焦糖色（同玻璃菜单锚点琥珀语言、压暗保对比），
    // 取消/中性次要色；按钮逻辑与文案不变。
    val accent = if (night) 0xFFE8B36A.toInt() else 0xFFA66A1F.toInt()
    dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(accent)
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
