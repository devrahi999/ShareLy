package com.sharely.share.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import com.sharely.share.R
import kotlin.math.PI
import kotlin.math.sin

class VoiceRecordingWave @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LoopingMotionView(context, attrs, 740L) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val emerald = context.getColor(R.color.color_primary)
    private val amber = context.getColor(R.color.color_amber)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val radius = minOf(dp(2f), width / 14f)
        repeat(5) { index ->
            paint.color = if (index % 2 == 0) amber else emerald
            val wave = (1f + sin(2 * PI * (phase - index * 0.15)).toFloat()) / 2f
            val halfHeight = height * (0.12f + 0.36f * wave)
            val x = width / 2f + (index - 2) * radius * 2.8f
            canvas.drawRoundRect(x - radius, height / 2f - halfHeight, x + radius, height / 2f + halfHeight, radius, radius, paint)
        }
    }
}
