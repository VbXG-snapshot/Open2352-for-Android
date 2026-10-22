package org.open2352.player.ui

import android.animation.Animator
import android.animation.ValueAnimator
import android.graphics.Rect
import android.view.View
import android.view.ViewAnimationUtils
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [RevealsTest.RevealFactory::class])
class RevealsTest {
    private lateinit var scrim: View
    private lateinit var card: View
    @Before fun setUp() {
        RevealFactory.animation = null
        scrim = View(RuntimeEnvironment.getApplication())
        card = View(RuntimeEnvironment.getApplication())
        card.layout(0, 0, 200, 100)
        scrim.visibility = View.GONE
        card.visibility = View.GONE
    }
    @Test fun openShowsViewsAndUsesRoundedRadiusAndMinimumDuration() {
        Reveals.open(scrim, card, 100, 50)
        assertEquals(View.VISIBLE, scrim.visibility); assertEquals(View.VISIBLE, card.visibility)
        assertSame(card, RevealFactory.target)
        assertEquals(100, RevealFactory.cx); assertEquals(50, RevealFactory.cy)
        assertEquals(0f, RevealFactory.start, 0f); assertEquals(184f, RevealFactory.end, 0f)
        assertEquals(150L, RevealFactory.animation!!.duration)
        assertTrue(RevealFactory.animation!!.interpolator is DecelerateInterpolator)
        RevealFactory.animation!!.end()
        assertEquals(View.VISIBLE, card.visibility)
        assertEquals(1f, card.scaleX, 0f); assertEquals(1f, card.scaleY, 0f)
    }
    @Test fun largeCardCapsOpenAndCloseDurations() {
        card.layout(0, 0, 2000, 1000)
        Reveals.open(scrim, card, 0, 0)
        assertEquals(2309f, RevealFactory.end, 0f)
        assertEquals(180L, RevealFactory.animation!!.duration)
        RevealFactory.animation!!.end()
        Reveals.close(scrim, card, 0, 0, null)
        assertEquals(130L, RevealFactory.animation!!.duration)
        RevealFactory.animation!!.end(); assertClosed()
    }
    @Test fun interiorDurationsRoundBaselineDoubleProductsRatherThanTruncate() {
        // ceil(hypot(width, 1)) + 72; rounding uses baseline double products.
        val fixtures = arrayOf(intArrayOf(410, 483, 155, 100), intArrayOf(429, 502, 161, 100), intArrayOf(476, 549, 176, 110))
        for (fixture in fixtures) {
            card.layout(0, 0, fixture[0], 1)
            Reveals.open(scrim, card, 0, 0)
            assertEquals(fixture[1].toFloat(), RevealFactory.end, 0f)
            assertEquals(fixture[2].toLong(), RevealFactory.animation!!.duration)
            RevealFactory.animation!!.end()
            Reveals.close(scrim, card, 0, 0, null)
            assertEquals(fixture[1].toFloat(), RevealFactory.start, 0f)
            assertEquals(fixture[3].toLong(), RevealFactory.animation!!.duration)
            RevealFactory.animation!!.end()
        }
    }
    @Test fun closeEndsWithCleanupBeforeCallingCompletion() {
        prepareVisibleCard()
        val calls = intArrayOf(0)
        Reveals.close(scrim, card, 100, 50) { assertClosed(); calls[0]++ }
        assertEquals(0, calls[0]); assertEquals(View.VISIBLE, card.visibility)
        assertEquals(184f, RevealFactory.start, 0f); assertEquals(0f, RevealFactory.end, 0f)
        assertEquals(100L, RevealFactory.animation!!.duration)
        assertTrue(RevealFactory.animation!!.interpolator is AccelerateInterpolator)
        RevealFactory.animation!!.end()
        assertEquals(1, calls[0]); assertClosed()
    }
    @Test fun nullCompletionStillCleansUpAtAnimationEnd() {
        prepareVisibleCard(); Reveals.close(scrim, card, 100, 50, null)
        RevealFactory.animation!!.end(); assertClosed()
    }
    @Test fun cancelAlsoRunsEndCleanupAndCompletion() {
        prepareVisibleCard()
        val calls = intArrayOf(0)
        Reveals.close(scrim, card, 100, 50) { assertClosed(); calls[0]++ }
        RevealFactory.animation!!.cancel(); assertClosed(); assertEquals(1, calls[0])
    }
    @Test fun placeCardUsesAnchorPositionAndClampsToHostEdges() {
        RuntimeEnvironment.getApplication().resources.displayMetrics.density = 1f
        val host = FrameLayout(RuntimeEnvironment.getApplication())
        host.layout(0, 0, 300, 500)
        val anchor = object : View(host.context) {
            override fun getLocationOnScreen(location: IntArray) { location[0] = left; location[1] = top }
        }
        host.addView(anchor, FrameLayout.LayoutParams(40, 20))
        host.addView(card, FrameLayout.LayoutParams(260, 100))
        anchor.layout(100, 50, 140, 70)
        assertArrayEquals(intArrayOf(100, -18), Reveals.placeCard(host, card, anchor, 20))
        assertEquals(78, (card.layoutParams as FrameLayout.LayoutParams).topMargin)
        assertEquals(260, card.measuredWidth); assertEquals(100, card.measuredHeight)
        anchor.layout(100, 400, 140, 420)
        assertArrayEquals(intArrayOf(100, 118), Reveals.placeCard(host, card, anchor, 20))
        assertEquals(292, (card.layoutParams as FrameLayout.LayoutParams).topMargin)
        card.layoutParams = FrameLayout.LayoutParams(260, 480)
        Reveals.placeCard(host, card, anchor, 20)
        assertEquals(8, (card.layoutParams as FrameLayout.LayoutParams).topMargin)
    }
    private fun prepareVisibleCard() {
        scrim.visibility = View.VISIBLE; scrim.alpha = 1f
        card.visibility = View.VISIBLE; card.clipBounds = Rect(1, 2, 10, 20)
    }
    private fun assertClosed() {
        assertEquals(View.GONE, scrim.visibility); assertEquals(1f, scrim.alpha, 0f)
        assertEquals(View.GONE, card.visibility); assertNull(card.clipBounds)
    }
    // Nested (not inner): real ValueAnimator dispatches lifecycle callbacks.
    @Implements(ViewAnimationUtils::class)
    class RevealFactory {
        companion object {
            @JvmField var animation: ValueAnimator? = null
            @JvmField var target: View? = null
            @JvmField var cx = 0
            @JvmField var cy = 0
            @JvmField var start = 0f
            @JvmField var end = 0f
            @JvmStatic
            @Implementation
            fun createCircularReveal(view: View, x: Int, y: Int, startRadius: Float, endRadius: Float): Animator {
                target = view; cx = x; cy = y; start = startRadius; end = endRadius
                val result = ValueAnimator.ofFloat(startRadius, endRadius)
                animation = result
                return result
            }
        }
    }
}
