package com.sharely.share.ui.view

import android.animation.ValueAnimator
import android.content.Context
import android.os.Build
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup
import android.view.animation.AnimationUtils
import android.view.animation.LinearInterpolator
import androidx.core.view.children
import com.sharely.share.R

internal fun motionEnabled() = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled()

internal fun View.dp(value: Float) = value * resources.displayMetrics.density

internal fun View.onBouncyClick(action: () -> Unit) {
    applyBouncyTap()
    setOnClickListener { action() }
}

internal fun ViewGroup.enterSections() {
    val motion = motionEnabled()
    val easing = if (motion) AnimationUtils.loadInterpolator(context, R.interpolator.surface_enter) else null
    children.filter { it.visibility == View.VISIBLE }.forEach { section ->
        section.animate().cancel()
        section.alpha = if (motion) 0f else 1f
        section.translationY = if (motion) dp(16f) else 0f
        if (motion) {
            section.animate().alpha(1f).translationY(0f).setDuration(220L).setInterpolator(easing).start()
        }
    }
}

/** Keeps decoration animators out of hidden tabs and out of a background window. */
abstract class LoopingMotionView(
    context: Context,
    attrs: AttributeSet?,
    private val cycleMillis: Long,
    private var requested: Boolean = true,
) : View(context, attrs) {
    private var visibleInWindow = false
    private var loop: ValueAnimator? = null
    protected var phase = 0f
        private set

    protected fun setMotionRequested(requested: Boolean) {
        this.requested = requested
        updateLoop()
        invalidate()
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        visibleInWindow = isVisible
        updateLoop()
    }

    override fun onDetachedFromWindow() {
        visibleInWindow = false
        updateLoop()
        super.onDetachedFromWindow()
    }

    private fun updateLoop() {
        if (!requested || !visibleInWindow || !motionEnabled()) {
            loop?.cancel()
            loop = null
        } else if (loop == null) {
            loop = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = cycleMillis
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    phase = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
    }
}
