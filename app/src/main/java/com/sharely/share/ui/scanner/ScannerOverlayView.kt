package com.sharely.share.ui.scanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import com.sharely.share.R
import com.sharely.share.ui.view.dp

/** Opaque framing marks that leave the camera image clear. */
class ScannerOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.color_primary)
    }

    override fun onDraw(canvas: Canvas) {
        val side = minOf(width, height) * 0.76f
        val arm = minOf(dp(28f), side / 4)
        val thickness = minOf(dp(4f), arm)
        val left = (width - side) / 2f
        val top = (height - side) / 2f
        corner(canvas, left, top, arm, thickness)
        corner(canvas, left + side, top, -arm, thickness)
        corner(canvas, left, top + side, arm, -thickness)
        corner(canvas, left + side, top + side, -arm, -thickness)
    }

    private fun corner(canvas: Canvas, x: Float, y: Float, arm: Float, thickness: Float) {
        val horizontalThickness = if (arm < 0f) -kotlin.math.abs(thickness) else kotlin.math.abs(thickness)
        val verticalArm = if (thickness < 0f) -kotlin.math.abs(arm) else kotlin.math.abs(arm)
        drawBar(canvas, x, y, x + arm, y + thickness)
        drawBar(canvas, x, y, x + horizontalThickness, y + verticalArm)
    }

    private fun drawBar(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float) {
        canvas.drawRect(minOf(x1, x2), minOf(y1, y2), maxOf(x1, x2), maxOf(y1, y2), paint)
    }
}
