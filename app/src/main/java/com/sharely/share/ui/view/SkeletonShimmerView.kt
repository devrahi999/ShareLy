package com.sharely.share.ui.view

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import androidx.core.graphics.ColorUtils
import com.sharely.share.R
import kotlin.math.PI
import kotlin.math.cos

class SkeletonShimmerView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    LoopingMotionView(context, attrs, 1150L) {
    private val base = context.getColor(R.color.color_surface_elevated)
    private val highlight = context.getColor(R.color.color_skeleton_highlight)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val offset = (top % 113) / 180f
        val mix = ((1 - cos(2 * PI * (phase + offset))) / 2).toFloat()
        paint.color = ColorUtils.blendARGB(base, highlight, mix)
        val radius = minOf(dp(14f), height / 2f)
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), radius, radius, paint)
    }
}
