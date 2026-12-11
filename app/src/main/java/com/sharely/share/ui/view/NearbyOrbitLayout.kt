package com.sharely.share.ui.view

import android.content.Context
import android.util.AttributeSet
import android.view.ViewGroup
import androidx.core.view.children
import com.sharely.share.R
import kotlin.math.roundToInt

/** Full-width overlay; only the six slots intercept touches, leaving the center power button free. */
class NearbyOrbitLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    private fun orbit(width: Int, height: Int) = OrbitSlots(
        width, height, resources.getDimensionPixelSize(R.dimen.beacon_size),
        dp(96f).roundToInt(), dp(6f).roundToInt(), dp(336f).roundToInt(),
    )

    private val nodeViews get() = children.filter { it.visibility != GONE }.take(OrbitSlots.CAPACITY)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        val slots = orbit(width, height)
        val nodeWidth = MeasureSpec.makeMeasureSpec(slots.nodeWidth, MeasureSpec.EXACTLY)
        val nodeHeight = MeasureSpec.makeMeasureSpec(slots.nodeMaxHeight, MeasureSpec.AT_MOST)
        nodeViews.forEach { it.measure(nodeWidth, nodeHeight) }
        setMeasuredDimension(width, height)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        val slots = orbit(width, height)
        nodeViews.forEachIndexed { index, view ->
            val box = slots.bounds(index, view.measuredHeight, layoutDirection == LAYOUT_DIRECTION_RTL)
            view.layout(box.left, box.top, box.right, box.bottom)
        }
    }
}

internal data class OrbitBox(val left: Int, val top: Int, val right: Int, val bottom: Int)

internal class OrbitSlots(
    private val width: Int, private val height: Int, beaconSize: Int, maxNodeWidth: Int,
    private val gap: Int, maxStageWidth: Int,
) {
    private val arenaWidth = minOf(width, maxStageWidth)
    private val side = ((arenaWidth - beaconSize) / 2).coerceAtLeast(0)
    private val end = ((height - beaconSize) / 2).coerceAtLeast(0)
    val nodeWidth = (side - gap * 2).coerceIn(0, maxNodeWidth)
    val nodeMaxHeight = (end - gap * 2).coerceAtLeast(0)

    fun bounds(index: Int, nodeHeight: Int, rtl: Boolean = false): OrbitBox {
        require(index in 0 until CAPACITY)
        val halfway = (maxOf(nodeWidth + 2 * gap, arenaWidth / 4)) / 2
        val edge = arenaWidth / 2 - gap - nodeWidth / 2
        val dx = when (index) {
            0, 3 -> -halfway
            1, 2 -> halfway
            4 -> -edge
            else -> edge
        }
        val y = when (index) {
            0, 2 -> end / 2
            1, 3 -> height - end / 2
            else -> height / 2
        }
        val naturalLeft = (width / 2 + dx - nodeWidth / 2).coerceIn(0, width - nodeWidth)
        val left = if (rtl) width - naturalLeft - nodeWidth else naturalLeft
        val top = y - nodeHeight / 2
        return OrbitBox(left, top, left + nodeWidth, top + nodeHeight)
    }

    companion object { const val CAPACITY = 6 }
}
