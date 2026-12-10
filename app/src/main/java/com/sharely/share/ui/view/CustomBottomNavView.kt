package com.sharely.share.ui.view

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.res.ResourcesCompat
import androidx.core.widget.TextViewCompat
import com.sharely.share.R
import kotlin.math.floor
import kotlin.math.roundToInt

enum class DashboardTab(val title: Int, val icon: Int) {
    HOME(R.string.home, R.drawable.ic_broadcast),
    SEND(R.string.send, R.drawable.ic_send_files),
    ONLINE(R.string.online, R.drawable.ic_online_p2p),
    HISTORY(R.string.history, R.drawable.ic_history),
    SETTINGS(R.string.settings, R.drawable.ic_settings),
}

class CustomBottomNavView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    FrameLayout(context, attrs) {
    private val inactive = context.getColor(R.color.color_text_secondary)
    private val active = context.getColor(R.color.color_on_primary)
    private val emerald = context.getColor(R.color.color_primary)
    private val focusedEmerald = context.getColor(R.color.color_primary_pressed)
    private val focusFill = context.getColor(R.color.color_surface_highest)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val row = LinearLayout(context).apply { isBaselineAligned = false }
    private val items: List<TabItem>
    private var selected = DashboardTab.HOME
    private var position = 0f
    private var slide: ValueAnimator? = null
    var onTabSelected: ((DashboardTab) -> Unit)? = null

    init {
        setWillNotDraw(false)
        addView(row, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL))
        items = DashboardTab.entries.map { tab ->
            TabItem(context, tab).also { item ->
                row.addView(item, LinearLayout.LayoutParams(0, LayoutParams.MATCH_PARENT, 1f))
                item.onBouncyClick { onTabSelected?.invoke(tab) }
                item.setOnFocusChangeListener { _, _ -> invalidate() }
            }
        }
        select(selected, animate = false)
    }

    fun select(tab: DashboardTab, animate: Boolean = true) {
        selected = tab
        slide?.cancel()
        val target = tab.ordinal.toFloat()
        if (animate && motionEnabled() && isLaidOut && position != target) {
            slide = ValueAnimator.ofFloat(position, target).apply {
                duration = 120L
                interpolator = DecelerateInterpolator()
                addUpdateListener {
                    position = it.animatedValue as Float
                    renderSelection()
                }
                start()
            }
        } else {
            position = target
            renderSelection()
        }
    }

    private fun renderSelection() {
        val visibleSelection = position.roundToInt()
        items.forEachIndexed { index, item ->
            item.isSelected = index == selected.ordinal
            val color = if (index == visibleSelection) active else inactive
            item.icon.setColorFilter(color)
            item.label.setTextColor(color)
        }
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!row.isLaidOut) return
        val gap = dp(2f)
        val radius = row.height / 2f
        fun drawPill(index: Float, color: Int) {
            val first = floor(index).toInt()
            val left = items[first]
            val right = items[(first + 1).coerceAtMost(items.lastIndex)]
            val t = index - first
            val x = row.left + left.left + (right.left - left.left) * t
            val w = left.width + (right.width - left.width) * t
            paint.color = color
            canvas.drawRoundRect(x + gap, row.top.toFloat(), x + w - gap, row.bottom.toFloat(), radius, radius, paint)
        }
        val focused = items.indexOfFirst { it.isFocused && !it.isInTouchMode }
        if (focused >= 0 && focused != selected.ordinal) drawPill(focused.toFloat(), focusFill)
        drawPill(position, if (focused == selected.ordinal) focusedEmerald else emerald)
    }

    override fun onDetachedFromWindow() {
        slide?.cancel()
        slide = null
        position = selected.ordinal.toFloat()
        renderSelection()
        super.onDetachedFromWindow()
    }

    private class TabItem(context: Context, tab: DashboardTab) : LinearLayout(context) {
        val icon = ImageView(context).apply {
            setImageResource(tab.icon)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val label = AppCompatTextView(context).apply {
            setTextAppearance(R.style.TextAppearance_ShareLy_LabelSmall)
            typeface = ResourcesCompat.getFont(context, R.font.jakarta_semibold)
            textSize = 11f
            letterSpacing = 0f
            val minSize = dp(9f).roundToInt()
            TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(
                this, minSize, textSize.roundToInt().coerceAtLeast(minSize + 1), 1, TypedValue.COMPLEX_UNIT_PX,
            )
            setText(tab.title)
            gravity = Gravity.CENTER
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            includeFontPadding = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            contentDescription = context.getString(tab.title)
            isFocusable = true
            if (Build.VERSION.SDK_INT >= 26) defaultFocusHighlightEnabled = false
            minimumHeight = dp(56f).roundToInt()
            setPadding(dp(2f).roundToInt(), dp(7f).roundToInt(), dp(2f).roundToInt(), dp(7f).roundToInt())
            addView(icon, LayoutParams(dp(18f).roundToInt(), dp(18f).roundToInt()))
            addView(label, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4f).roundToInt()
            })
        }

        override fun getAccessibilityClassName() = "android.widget.Button"
    }
}
