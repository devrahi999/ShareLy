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
    LoopingMotionView(context, attrs, 2100L, requested = false) {
    private val outerFill = context.getColor(R.color.color_surface_elevated)
    private val background = context.getColor(R.color.color_background)
    private val idleFill = context.getColor(R.color.color_surface_high)
    private val liveFill = context.getColor(R.color.color_primary_container)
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
        val outer = minOf(x, y, beaconRadius)
        if (pulsing && motionEnabled()) {
            paint.color = ColorUtils.blendARGB(background, liveFill, 0.35f * sin(PI * phase).toFloat())
            canvas.drawCircle(x, y, minOf(x, y, outer + dp(11f) * phase), paint)
        }
        paint.color = outerFill
        canvas.drawCircle(x, y, outer, paint)
        paint.color = if (pulsing) liveFill else idleFill
        canvas.drawCircle(x, y, outer * 0.75f, paint)
    }
}
