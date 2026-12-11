package com.sharely.share.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import androidx.core.graphics.ColorUtils
import com.sharely.share.R
import kotlin.math.PI
import kotlin.math.sin

class RadarPulseView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LoopingMotionView(context, attrs, 2800L, requested = false) {
    private val card = context.getColor(R.color.color_surface)
    private val quiet = context.getColor(R.color.color_surface_elevated)
    private val ring = context.getColor(R.color.color_surface_high)
    private val beaconRadius = resources.getDimension(R.dimen.beacon_size) / 2f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var pulsing = false
        set(value) {
            if (field == value) return
            field = value
            setMotionRequested(value)
        }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val x = width / 2f
        val y = height / 2f
        val outer = (minOf(x, y) - dp(6f)).coerceIn(0f, dp(118f))
        val inner = minOf(outer, beaconRadius)
        paint.style = Paint.Style.FILL
        paint.color = quiet
        canvas.drawCircle(x, y, inner, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = dp(1f)
        for (step in 1..3) {
            paint.color = if (step == 3) ring else quiet
            canvas.drawCircle(x, y, inner + (outer - inner) * step / 3, paint)
        }
        if (pulsing && motionEnabled()) {
            paint.color = ColorUtils.blendARGB(card, ring, sin(PI * phase).toFloat())
            canvas.drawCircle(x, y, inner + (outer - inner) * phase, paint)
        }
    }
}
