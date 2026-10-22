package org.open2352.player.ui

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ObjectAnimator
import android.view.View
import android.view.ViewAnimationUtils
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout

/** MD 1.0 圆形揭开：卡片从按下的位置用圆形揭开，卡片本身不缩放。 */
class Reveals private constructor() {
    companion object {
        /**
         * 把卡片放到锚点上方或下方，左右贴内容边距。
         * 返回圆形揭开的圆心（相对卡片坐标），int[2] = {cx, cy}。
         */
        @JvmStatic
        fun placeCard(host: FrameLayout?, card: View?, anchor: View?, insetPx: Int): IntArray {
            val hostLoc = IntArray(2)
            val anchorLoc = IntArray(2)
            host!!.getLocationOnScreen(hostLoc)
            anchor!!.getLocationOnScreen(anchorLoc)
            val cx = anchorLoc[0] - hostLoc[0] + anchor.width / 2f
            val cy = anchorLoc[1] - hostLoc[1] + anchor.height / 2f

            val screenH = host.height
            val gap = ThemeUtils.dp(host.context, 8f)
            val lp0 = card!!.layoutParams
            val heightSpec = if (lp0 != null && lp0.height > 0) {
                View.MeasureSpec.makeMeasureSpec(lp0.height, View.MeasureSpec.EXACTLY)
            } else {
                View.MeasureSpec.makeMeasureSpec(screenH - gap * 2, View.MeasureSpec.AT_MOST)
            }
            card.measure(
                View.MeasureSpec.makeMeasureSpec(host.width - insetPx * 2, View.MeasureSpec.EXACTLY),
                heightSpec
            )
            val cardH = card.measuredHeight
            val anchorTop = anchorLoc[1] - hostLoc[1]
            var top = if (cy > screenH * 0.5f) {
                anchorTop - cardH - gap
            } else {
                anchorTop + anchor.height + gap
            }
            if (top < gap) top = gap
            if (top + cardH > screenH - gap) {
                top = Math.max(gap, screenH - gap - cardH)
            }
            val lp = card.layoutParams as FrameLayout.LayoutParams
            lp.topMargin = top
            card.layoutParams = lp
            val cardLeft = insetPx
            return intArrayOf(Math.round(cx - cardLeft), Math.round(cy - top))
        }

        /** 揭开：调用方保证卡片已 measure/layout（用 post 触发即可）。 */
        @JvmStatic
        fun open(scrim: View?, card: View?, cx: Int, cy: Int) {
            scrim!!.visibility = View.VISIBLE
            scrim.alpha = 0f
            ObjectAnimator.ofFloat(scrim, View.ALPHA, 0f, 1f).setDuration(120).start()
            card!!.visibility = View.VISIBLE
            val end = endRadius(card, cx, cy)
            val a = ViewAnimationUtils.createCircularReveal(card, cx, cy, 0f, end)
            a.duration = openMs(end)
            a.interpolator = DecelerateInterpolator()
            a.start()
        }

        /** 收起：动画结束（包括取消后的结束事件）后隐藏遮罩与卡片并回调。 */
        @JvmStatic
        fun close(scrim: View?, card: View?, cx: Int, cy: Int, onEnd: Runnable?) =
            closeIfCurrent(scrim, card, cx, cy, onEnd) { true }

        /** A replaced session still completes its callback, but no longer owns view cleanup. */
        fun closeIfCurrent(scrim: View?, card: View?, cx: Int, cy: Int, onEnd: Runnable?, isCurrent: () -> Boolean) {
            val fade = ObjectAnimator.ofFloat(scrim, View.ALPHA, 1f, 0f)
            fade.duration = 110
            fade.start()
            val end = endRadius(card, cx, cy)
            val a = ViewAnimationUtils.createCircularReveal(card, cx, cy, end, 0f)
            a.duration = closeMs(end)
            a.interpolator = AccelerateInterpolator()
            a.addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (isCurrent()) {
                        scrim!!.visibility = View.GONE
                        scrim.alpha = 1f
                        card!!.visibility = View.GONE
                        // 清掉 reveal 留下的裁剪，避免下次打开时残留
                        card.clipBounds = null
                    }
                    onEnd?.run()
                }
            })
            a.start()
        }

        private fun endRadius(card: View?, cx: Int, cy: Int): Float {
            val far = Math.hypot(
                Math.max(cx, card!!.width - cx).toDouble(),
                Math.max(cy, card.height - cy).toDouble()
            )
            return Math.ceil(far).toFloat() + 72f
        }

        // Promote the float radius for double products before Math.round(double).
        private fun openMs(end: Float): Long = Math.max(150L, Math.min(180L, Math.round(end * 0.32)))
        private fun closeMs(end: Float): Long = Math.max(100L, Math.min(130L, Math.round(end * 0.2)))
    }
}
