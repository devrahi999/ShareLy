package com.sharely.share.ui.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.util.AttributeSet
import android.view.SoundEffectConstants
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.DecelerateInterpolator
import android.widget.Checkable
import androidx.core.graphics.ColorUtils
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CHECKED_STATE_FALSE
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.CHECKED_STATE_TRUE
import com.sharely.share.R
import kotlin.math.roundToInt

/** A solid 48 × 28 dp switch with a minimum 48 dp tall touch target. */
class SolidPillToggle @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : View(context, attrs, defStyleAttr), Checkable {
    private val density = resources.displayMetrics.density
    private val trackWidth = 48f * density
    private val trackHeight = 28f * density
    private val thumbInset = 4f * density
    private val touchHeight = resources.getDimensionPixelSize(R.dimen.touch_target)

    private val trackOff = context.getColor(R.color.color_surface_highest)
    private val trackOn = context.getColor(R.color.color_primary)
    private val trackOnFocused = context.getColor(R.color.color_primary_pressed)
    private val thumbOff = context.getColor(R.color.color_text_secondary)
    private val thumbOn = context.getColor(R.color.color_on_primary)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    private var checkedState = false
    private var position = 0f
    private var thumbAnimator: ValueAnimator? = null

    /** Invoked for user clicks, not for state assigned via [setChecked]. */
    var onCheckedChangeListener: ((Boolean) -> Unit)? = null

    init {
        isClickable = true
        isFocusable = true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            defaultFocusHighlightEnabled = false
        }
        applyBouncyTap()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredWidth = trackWidth.roundToInt() + paddingLeft + paddingRight
        val desiredHeight = maxOf(touchHeight, trackHeight.roundToInt() + paddingTop + paddingBottom)
        setMeasuredDimension(
            resolveSize(maxOf(suggestedMinimumWidth, desiredWidth), widthMeasureSpec),
            resolveSize(maxOf(suggestedMinimumHeight, desiredHeight), heightMeasureSpec),
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val contentWidth = width - paddingLeft - paddingRight
        val contentHeight = height - paddingTop - paddingBottom
        val size = minOf(1f, contentWidth / trackWidth, contentHeight / trackHeight)
        if (size <= 0f) return

        val pillWidth = trackWidth * size
        val pillHeight = trackHeight * size
        val left = paddingLeft + (contentWidth - pillWidth) / 2f
        val top = paddingTop + (contentHeight - pillHeight) / 2f
        val radius = pillHeight / 2f
        val keyFocus = isFocused && !isInTouchMode

        paint.color = ColorUtils.blendARGB(
            if (keyFocus) thumbOff else trackOff,
            if (keyFocus) trackOnFocused else trackOn,
            position,
        )
        canvas.drawRoundRect(left, top, left + pillWidth, top + pillHeight, radius, radius, paint)

        val direction = if (layoutDirection == LAYOUT_DIRECTION_RTL) 1f - position else position
        val centerX = left + radius + (pillWidth - pillHeight) * direction
        paint.color = if (keyFocus) thumbOn else ColorUtils.blendARGB(thumbOff, thumbOn, position)
        canvas.drawCircle(centerX, top + radius, radius - thumbInset * size, paint)
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun isChecked() = checkedState

    override fun setChecked(checked: Boolean) {
        if (checkedState == checked) return
        checkedState = checked
        val end = if (checked) 1f else 0f
        thumbAnimator?.cancel()

        if (isLaidOut && isShown && motionEnabled()) {
            thumbAnimator = ValueAnimator.ofFloat(position, end).apply {
                duration = 120L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    position = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        } else {
            position = end
            invalidate()
        }
    }

    override fun toggle() = setChecked(!checkedState)

    override fun performClick(): Boolean {
        if (!isEnabled) return false
        toggle()
        if (!super.performClick()) playSoundEffect(SoundEffectConstants.CLICK)
        onCheckedChangeListener?.invoke(checkedState)
        return true
    }

    override fun getAccessibilityClassName(): CharSequence = "android.widget.Switch"

    override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
        super.onInitializeAccessibilityNodeInfo(info)
        info.isCheckable = true
        AccessibilityNodeInfoCompat.wrap(info).setChecked(
            if (checkedState) CHECKED_STATE_TRUE else CHECKED_STATE_FALSE,
        )
    }

    override fun onInitializeAccessibilityEvent(event: AccessibilityEvent) {
        super.onInitializeAccessibilityEvent(event)
        event.isChecked = checkedState
    }

    override fun onDetachedFromWindow() {
        thumbAnimator?.cancel()
        thumbAnimator = null
        position = if (checkedState) 1f else 0f
        super.onDetachedFromWindow()
    }
}
