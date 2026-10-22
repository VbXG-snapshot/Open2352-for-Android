package org.open2352.player.ui

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout
import kotlin.math.min
import kotlin.math.roundToInt

/** Keeps edge-aligned artwork and the full hit area, but anchors ink to the artwork. */
class IconRippleButton @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyleAttr: Int = 0
) : FrameLayout(context, attrs, defStyleAttr) {
    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        val icon = getChildAt(0) ?: return
        val cx = (icon.left + icon.right) / 2f
        val cy = (icon.top + icon.bottom) / 2f
        // A square avoids the oversized automatic radius of narrow, tall row buttons.
        val side = min(width, height)
        val x = (cx - side / 2f).roundToInt()
        val y = (cy - side / 2f).roundToInt()
        background?.setHotspotBounds(x, y, x + side, y + side)
        super.drawableHotspotChanged(cx, cy)
    }

    override fun drawableHotspotChanged(x: Float, y: Float) {
        val icon = getChildAt(0)
        if (icon == null || icon.width == 0) {
            super.drawableHotspotChanged(x, y)
        } else {
            // Touches near the edge of the larger hit target must not shift the ripple.
            super.drawableHotspotChanged((icon.left + icon.right) / 2f, (icon.top + icon.bottom) / 2f)
        }
    }
}
