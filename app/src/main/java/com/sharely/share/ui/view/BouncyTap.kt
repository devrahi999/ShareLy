package com.sharely.share.ui.view

import android.annotation.SuppressLint
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator

private val pressInterpolator = DecelerateInterpolator()
private val releaseInterpolator = OvershootInterpolator(1.2f)

/** Adds a visual touch response without consuming clicks or scroll gestures. */
@SuppressLint("ClickableViewAccessibility") // The listener returns false; the View dispatches clicks normally.
fun View.applyBouncyTap(onGesture: ((MotionEvent) -> Boolean)? = null) {
    setOnTouchListener { view, event ->
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (view.isEnabled && motionEnabled()) {
                view.animate().cancel()
                view.animate().scaleX(0.95f).scaleY(0.95f)
                    .setDuration(120L).setInterpolator(pressInterpolator).start()
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                view.animate().cancel()
                if (motionEnabled()) {
                    view.animate().scaleX(1f).scaleY(1f)
                        .setDuration(120L).setInterpolator(releaseInterpolator).start()
                } else {
                    view.scaleX = 1f
                    view.scaleY = 1f
                }
            }
        }
        onGesture?.invoke(event) ?: false
    }
}
