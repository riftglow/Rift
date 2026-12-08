package light.rift.widget

import android.content.Context
import android.graphics.drawable.Drawable
import android.os.Build
import android.util.AttributeSet
import android.view.PointerIcon
import android.view.View
import androidx.annotation.DrawableRes
import androidx.appcompat.widget.TooltipCompat
import androidx.dynamicanimation.animation.DynamicAnimation
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import androidx.vectordrawable.graphics.drawable.Animatable2Compat
import androidx.vectordrawable.graphics.drawable.AnimatedVectorDrawableCompat
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.progressindicator.BaseProgressIndicator
import light.rift.R
import light.rift.bg.BaseService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import java.util.*

class ServiceButton @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) :
    FloatingActionButton(context, attrs, defStyleAttr), DynamicAnimation.OnAnimationEndListener {

    private val callback = object : Animatable2Compat.AnimationCallback() {
        override fun onAnimationEnd(drawable: Drawable) {
            super.onAnimationEnd(drawable)
            var next = animationQueue.peek() ?: return
            if (next.icon.current == drawable) {
                animationQueue.pop()
                next = animationQueue.peek() ?: return
            }
            next.start()
        }
    }

    private inner class AnimatedState(
        @DrawableRes resId: Int,
        private val onStart: BaseProgressIndicator<*>.() -> Unit = { hideProgress() }
    ) {
        val icon: AnimatedVectorDrawableCompat =
            AnimatedVectorDrawableCompat.create(context, resId)!!.apply {
                registerAnimationCallback(this@ServiceButton.callback)
            }

        fun start() {
            setImageDrawable(icon)
            icon.start()
            progress.onStart()
        }

        fun stop() = icon.stop()
    }

    private val iconStopped by lazy { AnimatedState(R.drawable.ic_service_stopped) }
    private val iconConnecting by lazy {
        AnimatedState(R.drawable.ic_service_connecting) {
            hideProgress()
            delayedAnimation = (context as LifecycleOwner).lifecycleScope.launchWhenStarted {
                delay(context.resources.getInteger(android.R.integer.config_mediumAnimTime) + 1000L)
                isIndeterminate = true
                // 2026-12-08：只在允许显示时才 show。连接中切页/在非节点页
                // 重连时，这一下会落在切页之后，无条件 show 就把开关顶回
                // 非节点页（偶发）。allowShow 由 MainActivity 在切页时同步设。
                if (allowShow) show()
            }
        }
    }
    private val iconConnected by lazy {
        AnimatedState(R.drawable.ic_service_connected) {
            delayedAnimation?.cancel()
            setProgressCompat(1, true)
        }
    }
    private val iconStopping by lazy { AnimatedState(R.drawable.ic_service_stopping) }
    private val animationQueue = ArrayDeque<AnimatedState>()

    private var checked = false
    private var delayedAnimation: Job? = null

    // 2026-12-08 偶发迷你开关：开关是否允许显示，由 MainActivity
    // .applyStatsBarVisibility 跟底栏的 allowShow 一起设（节点页 true，
    // 非节点页 + showBottomBar 关时 false）。延时 show 在执行那一刻才
    // 读它——连接中切到非节点页、或在非节点页重连，1.4s 后那一下不再
    // 把开关顶出来。
    var allowShow = true

    private lateinit var progress: BaseProgressIndicator<*>
    fun initProgress(progress: BaseProgressIndicator<*>) {
        this.progress = progress
        progress.progressDrawable?.addSpringAnimationEndListener(this)
    }

    override fun onAnimationEnd(
        animation: DynamicAnimation<out DynamicAnimation<*>>?, canceled: Boolean, value: Float,
        velocity: Float
    ) {
        if (!canceled) progress.hide()
    }

    private fun hideProgress() {
        delayedAnimation?.cancel()
        progress.hide()
    }

    override fun onCreateDrawableState(extraSpace: Int): IntArray {
        val drawableState = super.onCreateDrawableState(extraSpace + 1)
        if (checked) View.mergeDrawableStates(
            drawableState,
            intArrayOf(android.R.attr.state_checked)
        )
        return drawableState
    }

    fun changeState(state: BaseService.State, previousState: BaseService.State, animate: Boolean) {
        when (state) {
            BaseService.State.Connecting -> changeState(iconConnecting, animate)
            BaseService.State.Connected -> changeState(iconConnected, animate)
            BaseService.State.Stopping -> {
                changeState(iconStopping, animate && previousState == BaseService.State.Connected)
            }
            else -> changeState(iconStopped, animate)
        }
        checked = state == BaseService.State.Connected
        refreshDrawableState()
        updateButtonChrome(state)
    }

    /** 按钮外表跟着状态走：无障碍描述、悬浮提示、能不能点、鼠标指针形状。 */
    private fun updateButtonChrome(state: BaseService.State) {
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

    /**
     * 两个动画刚好互相抵消（停↔连中、已连↔停中）时，不必都播一遍，
     * 直接把队尾那个撤掉就行。
     */
    private fun cancelsOut(a: AnimatedState, b: AnimatedState): Boolean =
        a == iconStopped && b == iconConnecting ||
                a == iconConnecting && b == iconStopped ||
                a == iconConnected && b == iconStopping ||
                a == iconStopping && b == iconConnected

    /** 把动画排进队；队空就直接播。 */
    private fun enqueueAnimated(icon: AnimatedState) {
        if (animationQueue.size < 2 || !cancelsOut(animationQueue.last, icon)) {
            animationQueue.add(icon)
            if (animationQueue.size == 1) icon.start()
        } else animationQueue.removeLast()
    }

    /** 不播动画：停掉队里正在播的，立刻切到目标状态的首尾帧。 */
    private fun playNow(icon: AnimatedState) {
        animationQueue.peekFirst()?.stop()
        animationQueue.clear()
        icon.start()    // force ensureAnimatorSet to be called so that stop() will work
        icon.stop()
    }

    private fun changeState(icon: AnimatedState, animate: Boolean) {
        if (animate) enqueueAnimated(icon) else playNow(icon)
    }
}
