package com.sharely.share.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import com.sharely.share.R
import kotlin.math.PI
import kotlin.math.sin

class SmartWaveLoader @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LoopingMotionView(context, attrs, 780L) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.color_primary) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val barWidth = minOf(width / 7f, dp(6f))
        repeat(3) { index ->
            val wave = (sin(2 * PI * (phase - index * 0.20)) + 1).toFloat() / 2f
            val barHeight = height * (0.28f + 0.67f * wave)
            val x = width / 2f + (index - 1) * barWidth * 1.65f
            val top = (height - barHeight) / 2f
            val radius = barWidth / 2f
            canvas.drawRoundRect(x - radius, top, x + radius, top + barHeight, radius, radius, paint)
        }
    }
}
