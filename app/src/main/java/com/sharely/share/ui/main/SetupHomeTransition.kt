package com.sharely.share.ui.main

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewAnimationUtils
import android.view.animation.PathInterpolator
import androidx.core.view.doOnLayout
import com.sharely.share.ui.view.motionEnabled
import kotlin.math.hypot

internal enum class SetupHomeRoute {
    ORIGINAL_LAUNCH, SETUP_RETURN, REVEAL_HOME;

    companion object {
        fun completionIntent(context: Context) = Intent(context, MainActivity::class.java)
            .setAction(MainActivity.ACTION_SETUP_COMPLETED)
            .putExtra(MainActivity.EXTRA_REVEAL_FROM_CENTER, true)
            .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)

        fun from(intent: Intent, setupComplete: Boolean, restored: Boolean = false) =
            resolve(intent.action, setupComplete, restored) {
                runCatching { intent.getBooleanExtra(MainActivity.EXTRA_REVEAL_FROM_CENTER, false) }.getOrDefault(false)
            }

        fun resolve(action: String?, setupComplete: Boolean, restored: Boolean = false, requestReveal: () -> Boolean) = when {
            action != MainActivity.ACTION_SETUP_COMPLETED -> ORIGINAL_LAUNCH
            setupComplete && !restored && requestReveal() -> REVEAL_HOME
            else -> SETUP_RETURN
        }
    }
}

/** Keeps the dashboard hidden during its initial layout, and restores it even if entry is interrupted. */
internal class SetupHomeReveal {
    private class Entry(val root: View) {
        var scheduled = false
        var animation: Animator? = null
    }

    private var current: Entry? = null

    fun prepare(root: View) {
        if (current?.root === root) return
        cancel()
        if (!motionEnabled()) return
        current = Entry(root)
        root.visibility = View.INVISIBLE
        root.alpha = 0f
        root.scaleX = INITIAL_SCALE
        root.scaleY = INITIAL_SCALE
    }

    fun startAfterLayout() {
        val entry = current ?: return
        if (entry.scheduled) return
        entry.scheduled = true
        entry.root.doOnLayout { root ->
            // Begin outside the traversal so layout and the first measurements don't eat the animation.
            root.post { if (current === entry) reveal(entry) }
        }
    }

    fun cancel() {
        val entry = current ?: return
        entry.animation?.cancel()
        restore(entry)
    }

    private fun reveal(entry: Entry) = with(entry.root) {
        if (!isAttachedToWindow || !isHardwareAccelerated || windowVisibility != View.VISIBLE ||
            width == 0 || height == 0 || !motionEnabled()
        ) {
            restore(entry)
            return
        }
        setLayerType(View.LAYER_TYPE_HARDWARE, null)
        try {
            val circle = ViewAnimationUtils.createCircularReveal(
                this, width / 2, height / 2, 0f, hypot(width.toDouble(), height.toDouble()).toFloat(),
            )
            val settle = ObjectAnimator.ofPropertyValuesHolder(
                this,
                PropertyValuesHolder.ofFloat(View.SCALE_X, INITIAL_SCALE, 1f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, INITIAL_SCALE, 1f),
                PropertyValuesHolder.ofFloat(View.ALPHA, 0.25f, 1f),
            )
            val animation = AnimatorSet().apply {
                playTogether(circle, settle)
                duration = 1_150L
                interpolator = PathInterpolator(0.16f, 1f, 0.3f, 1f)
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) = restore(entry)
                    override fun onAnimationCancel(animation: Animator) = restore(entry)
                })
            }
            entry.animation = animation
            visibility = View.VISIBLE
            animation.start()
        } catch (_: IllegalStateException) {
            cancel()
        }
    }

    private fun restore(entry: Entry) {
        if (current !== entry) return
        current = null
        with(entry.root) {
            setLayerType(View.LAYER_TYPE_NONE, null)
            scaleX = 1f
            scaleY = 1f
            alpha = 1f
            visibility = View.VISIBLE
        }
    }

    private companion object {
        const val INITIAL_SCALE = 0.95f
    }
}
