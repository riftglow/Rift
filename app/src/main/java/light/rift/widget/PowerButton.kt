package light.rift.widget

import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.os.Build
import android.util.AttributeSet
import android.view.PointerIcon
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.appcompat.widget.TooltipCompat
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.progressindicator.BaseProgressIndicator
import light.rift.R
import light.rift.bg.BaseService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 首页状态卡右侧的圆形电源开关（201 第6批，UI 批修正 2026-12-17 定版）：
 * 50dp 深底圆 + 细线条电源图标，深底圆内两圈同心细纹 + 外圈橙描边
 * + 柔和光晕（开关细节批，参照驿站层次用 Rift 橙）；已连橙图标 +
 * 两圈橙色波纹环从开关边缘一圈圈向外扩散并淡出（错相位），
 * 断开灰静止且纹理/描边/光晕变灰。
 * 波纹动画只在已连且页面可见时跑，断开/不可见/detach 立即停并复位，
 * 不耗电、不泄漏。连接中进度环延时转圈（快连不闪）。
 * 点击动作由 ConfigurationFragment 转给 MainActivity。
 */
class PowerButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FloatingActionButton(context, attrs, defStyleAttr),
    DynamicAnimation.OnAnimationEndListener {

    private var delayedProgress: Job? = null
    private lateinit var progress: BaseProgressIndicator<*>
    private var ripples: List<View> = emptyList()
    private var rippleAnimators: List<ObjectAnimator> = emptyList()
    // 开关细节层：光晕 / 外圈描边 / 同心细纹×2，按状态 tint 橙或灰。
    private var decor: List<View> = emptyList()
    private var lastState: BaseService.State = BaseService.State.Idle

    fun initProgress(progress: BaseProgressIndicator<*>) {
        this.progress = progress
        progress.progressDrawable?.addSpringAnimationEndListener(this)
    }

    fun initRipples(vararg rings: View) {
        ripples = rings.toList()
        updateRipples()
    }

    /** 细节层顺序固定：光晕、外圈描边、同心细纹外圈、同心细纹内圈。 */
    fun initDecor(glow: View, outerRing: View, textureOuter: View, textureInner: View) {
        decor = listOf(glow, outerRing, textureOuter, textureInner)
        updateDecor()
    }

    private fun updateDecor() {
        if (decor.isEmpty()) return
        val off = lastState == BaseService.State.Stopped || lastState == BaseService.State.Idle
        val colors = if (off) {
            listOf(
                R.color.color_rift_power_glow_off,
                R.color.color_rift_power_off_icon,
                R.color.color_rift_power_texture_off,
                R.color.color_rift_power_texture_off
            )
        } else {
            listOf(
                R.color.color_rift_power_glow,
                R.color.color_rift_power_halo,
                R.color.color_rift_power_texture,
                R.color.color_rift_power_texture
            )
        }
        decor.zip(colors).forEach { (view, colorRes) ->
            view.backgroundTintList =
                ColorStateList.valueOf(ContextCompat.getColor(context, colorRes))
        }
    }

    override fun onAnimationEnd(
        animation: DynamicAnimation<out DynamicAnimation<*>>?, canceled: Boolean, value: Float,
        velocity: Float
    ) {
        if (!canceled && ::progress.isInitialized) progress.hide()
    }

    private fun updateRipples() {
        if (ripples.isEmpty()) return
        val shouldRipple = lastState == BaseService.State.Connected &&
            isShown && windowVisibility == View.VISIBLE
        if (shouldRipple) {
            if (rippleAnimators.isNotEmpty()) return
            // 两圈错相位：每圈从开关边缘（scale 1）扩散到 1.44 倍并淡出，
            // 第二圈延时半个周期起跑，形成一圈圈往外扩的波纹。
            val period = 2400L
            rippleAnimators = ripples.mapIndexed { index, ring ->
                ring.visibility = View.VISIBLE
                // 延时起跑的那圈先透明，避免静止环停在开关边缘。
                ring.alpha = 0f
                ObjectAnimator.ofPropertyValuesHolder(
                    ring,
                    PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.44f),
                    PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.44f),
                    // 起始透明度加深一档 0.6→0.85（UI 修整），波纹更看得见。
                    PropertyValuesHolder.ofFloat(View.ALPHA, 0.85f, 0f)
                ).apply {
                    duration = period
                    startDelay = period / ripples.size * index
                    repeatCount = ValueAnimator.INFINITE
                    repeatMode = ValueAnimator.RESTART
                    interpolator = DecelerateInterpolator()
                    start()
                }
            }
        } else {
            stopRipples()
        }
    }

    private fun stopRipples() {
        rippleAnimators.forEach { it.cancel() }
        rippleAnimators = emptyList()
        ripples.forEach { ring ->
            ring.visibility = View.GONE
            ring.alpha = 1f
            ring.scaleX = 1f
            ring.scaleY = 1f
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateRipples()
    }

    override fun onDetachedFromWindow() {
        stopRipples()
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateRipples()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateRipples()
    }

    fun changeState(state: BaseService.State) {
        lastState = state
        delayedProgress?.cancel()
        if (::progress.isInitialized) {
            when (state) {
                BaseService.State.Connecting -> {
                    delayedProgress = (context as? LifecycleOwner)?.lifecycleScope?.launch {
                        delay(
                            context.resources.getInteger(
                                android.R.integer.config_mediumAnimTime
                            ) + 1000L
                        )
                        progress.isIndeterminate = true
                        progress.show()
                    }
                }
                BaseService.State.Connected -> progress.setProgressCompat(1, true)
                else -> progress.hide()
            }
        }
        val off = state == BaseService.State.Stopped || state == BaseService.State.Idle
        backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                context,
                if (off) R.color.color_rift_power_off_bg else R.color.color_rift_power_on_bg
            )
        )
        imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                context,
                if (off) R.color.color_rift_power_off_icon else R.color.color_rift_power_on_icon
            )
        )
        updateDecor()
        updateRipples()
        val description = context.getText(if (state.canStop) R.string.stop else R.string.connect)
        contentDescription = description
        TooltipCompat.setTooltipText(this, description)
        val enabled = state.canStop || state == BaseService.State.Stopped
        isEnabled = enabled
        if (Build.VERSION.SDK_INT >= 24) pointerIcon = PointerIcon.getSystemIcon(
            context,
            if (enabled) PointerIcon.TYPE_HAND else PointerIcon.TYPE_WAIT
        )
    }
}
