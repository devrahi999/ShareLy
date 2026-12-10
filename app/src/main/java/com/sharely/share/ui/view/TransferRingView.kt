package com.sharely.share.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import com.sharely.share.R

class TransferRingView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LoopingMotionView(context, attrs, 1_150L, requested = false) {
    private val track = context.getColor(R.color.color_surface_highest)
    private val fill = context.getColor(R.color.color_live)
    private val bounds = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = dp(5f)
        strokeCap = Paint.Cap.ROUND
    }
    private var progress: Float? = 0f

    /** Zero is idle; null means an active stream with no reliable total. */
    fun show(fraction: Float?) {
        val next = fraction?.coerceIn(0f, 1f)
        if (progress == next) return
        progress = next
        setMotionRequested(next == null)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val x = width / 2f
        val y = height / 2f
        val radius = minOf(x, y) - dp(6f)
        if (radius <= 0f) return
        paint.color = track
        canvas.drawCircle(x, y, radius, paint)
        val fraction = progress
        if (fraction == 0f) return
        bounds.set(x - radius, y - radius, x + radius, y + radius)
        paint.color = fill
        val start = if (fraction == null) -90f + 360f * phase else -90f
        canvas.drawArc(bounds, start, fraction?.times(360f) ?: 78f, false, paint)
    }
}
