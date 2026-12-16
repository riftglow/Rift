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
import android.view.animation.AccelerateDecelerateInterpolator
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
 * 首页状态卡左侧的圆形电源开关（201 第6批，UI 专门批 2026-12-17 改版）：
 * 深底圆 + 细线条电源图标，已连橙图标 + 外圈呼吸光晕，断开灰静止。
 * 呼吸动画只在已连且页面可见时跑，断开/不可见/detach 立即停，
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
    private var halo: View? = null
    private var haloAnimator: ObjectAnimator? = null
    private var lastState: BaseService.State = BaseService.State.Idle

    fun initProgress(progress: BaseProgressIndicator<*>) {
        this.progress = progress
        progress.progressDrawable?.addSpringAnimationEndListener(this)
    }

    fun initHalo(halo: View) {
        this.halo = halo
        updateHalo()
    }

    override fun onAnimationEnd(
        animation: DynamicAnimation<out DynamicAnimation<*>>?, canceled: Boolean, value: Float,
        velocity: Float
    ) {
        if (!canceled && ::progress.isInitialized) progress.hide()
    }

    private fun updateHalo() {
        val halo = halo ?: return
        val shouldBreathe = lastState == BaseService.State.Connected &&
            isShown && windowVisibility == View.VISIBLE
        if (shouldBreathe) {
            if (haloAnimator?.isRunning == true) return
            halo.visibility = View.VISIBLE
            haloAnimator = ObjectAnimator.ofPropertyValuesHolder(
                halo,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 0.94f, 1.06f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 0.94f, 1.06f),
                PropertyValuesHolder.ofFloat(View.ALPHA, 0.55f, 0.12f)
            ).apply {
                duration = 1600
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                start()
            }
        } else {
            haloAnimator?.cancel()
            haloAnimator = null
            halo.visibility = View.GONE
            halo.alpha = 1f
            halo.scaleX = 1f
            halo.scaleY = 1f
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateHalo()
    }

    override fun onDetachedFromWindow() {
        haloAnimator?.cancel()
        haloAnimator = null
        halo?.visibility = View.GONE
        super.onDetachedFromWindow()
    }

    override fun onVisibilityChanged(changedView: View, visibility: Int) {
        super.onVisibilityChanged(changedView, visibility)
        updateHalo()
    }

    override fun onWindowVisibilityChanged(visibility: Int) {
        super.onWindowVisibilityChanged(visibility)
        updateHalo()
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
        updateHalo()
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
