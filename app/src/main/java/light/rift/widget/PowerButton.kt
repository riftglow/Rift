package light.rift.widget

import android.content.Context
import android.content.res.ColorStateList
import android.os.Build
import android.util.AttributeSet
import android.view.PointerIcon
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
 * 首页状态卡左侧的圆形电源开关（201 第6批首页改版）：原底部纸飞机
 * 悬浮按钮挪进状态卡，图标换电源字形。状态靠底色区分——已连/连接中/
 * 停止中琥珀，未连灰；连接中进度环延时转圈（快连不闪），连上进度环
 * 走满后收起。点击动作由 ConfigurationFragment 转给 MainActivity
 * （通知权限 + VPN 授权那条路不变）。
 */
class PowerButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : FloatingActionButton(context, attrs, defStyleAttr),
    DynamicAnimation.OnAnimationEndListener {

    private var delayedProgress: Job? = null
    private lateinit var progress: BaseProgressIndicator<*>

    fun initProgress(progress: BaseProgressIndicator<*>) {
        this.progress = progress
        progress.progressDrawable?.addSpringAnimationEndListener(this)
    }

    override fun onAnimationEnd(
        animation: DynamicAnimation<out DynamicAnimation<*>>?, canceled: Boolean, value: Float,
        velocity: Float
    ) {
        if (!canceled && ::progress.isInitialized) progress.hide()
    }

    fun changeState(state: BaseService.State) {
        delayedProgress?.cancel()
        if (::progress.isInitialized) {
            when (state) {
                BaseService.State.Connecting -> {
                    // 连接通常很快：延时一拍再转圈，避免每次连接都闪一下环。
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
        backgroundTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                context,
                if (state == BaseService.State.Stopped || state == BaseService.State.Idle) {
                    R.color.color_rift_power_off
                } else {
                    R.color.color_rift_fab
                }
            )
        )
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
