package org.open2352.player.ui

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.ui.overlay.ResidentPanelHost
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ResidentPanelHostTest {
    private fun panel(contentHeight: Int = 600): ResidentPanelHost {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        activity.setTheme(R.style.Theme_Open2352)
        val panel = ResidentPanelHost(activity) {}
        val scroll = ScrollView(activity)
        scroll.addView(LinearLayout(activity).apply {
            addView(View(activity), LinearLayout.LayoutParams(-1, contentHeight))
        })
        val card = scroll.getChildAt(0)
        scroll.removeView(card)
        panel.show(card)
        val host = FrameLayout(activity)
        activity.setContentView(host)
        host.addView(panel, FrameLayout.LayoutParams(300, -2).apply { topMargin = 200 })
        host.measure(exact(400), exact(500)); host.layout(0, 0, 400, 500)
        return panel
    }
    private fun exact(value: Int) = View.MeasureSpec.makeMeasureSpec(value, View.MeasureSpec.EXACTLY)
    private fun touch(panel: ResidentPanelHost, action: Int, y: Float) {
        val event = MotionEvent.obtain(0, 10, action, 10f, y, 0)
        panel.onTouchEvent(event); event.recycle()
    }

    @Test fun collapseSupersedesPendingRestoreBeforeNextLayout() {
        val panel = panel()
        panel.restorePosition(true, .75f)
        panel.setExpanded(false, false)
        val host = panel.parent as FrameLayout
        host.measure(exact(400), exact(500)); host.layout(0, 0, 400, 500)
        assertEquals("older restoration must not raise the collapsed card", 0f, panel.translationY, .01f)
        assertFalse(panel.expanded)
    }

    @Test fun naturalCardIsNotStretchedOrLimitedToRemainingViewport() {
        val panel = panel()
        assertEquals("all fields contribute natural height even offscreen", 600, panel.height)
        assertFalse("resident form must not be a scrolling viewport", panel.getChildAt(0) is ScrollView)
        val short = panel(70)
        assertEquals("short form must not create a long empty card", 70, short.height)
    }

    @Test fun directDragFollowsEveryDeltaAndReleaseKeepsIntermediatePosition() {
        val panel = panel()
        touch(panel, MotionEvent.ACTION_DOWN, 100f)
        touch(panel, MotionEvent.ACTION_MOVE, 80f)
        assertEquals(-20f, panel.translationY, .01f)
        touch(panel, MotionEvent.ACTION_MOVE, 45f)
        assertEquals(-55f, panel.translationY, .01f)
        touch(panel, MotionEvent.ACTION_UP, 45f)
        assertEquals("release does not snap", -55f, panel.translationY, .01f)
        touch(panel, MotionEvent.ACTION_DOWN, 100f)
        touch(panel, MotionEvent.ACTION_MOVE, 90f)
        assertEquals("new drag starts from previous offset", -65f, panel.translationY, .01f)
        touch(panel, MotionEvent.ACTION_MOVE, -1000f)
        assertEquals("bottom stops 8px above safe gesture boundary", 492f, panel.y + panel.height, .01f)
        touch(panel, MotionEvent.ACTION_MOVE, 1000f)
        assertEquals(0f, panel.translationY, .01f)
    }

    private fun timedSwipe(panel: ResidentPanelHost, startY: Float, step: Float, interval: Long) {
        val start = android.os.SystemClock.uptimeMillis()
        for (index in 0..4) {
            val action = when (index) {
                0 -> MotionEvent.ACTION_DOWN
                4 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val event = MotionEvent.obtain(start, start + interval * index, action, 10f, startY + step * index, 0)
            // Keep raw coordinates fixed in screen space while the card follows the finger.
            event.offsetLocation(0f, -panel.y)
            panel.dispatchTouchEvent(event)
            event.recycle()
        }
    }
    private fun finishTravel(panel: ResidentPanelHost) {
        val field = panel.javaClass.getDeclaredField("animator").apply { isAccessible = true }
        (field.get(panel) as? android.animation.ValueAnimator)?.end()
    }

    @Test fun fastUpwardReleaseFullyRaisesCard() {
        val panel = panel()
        timedSwipe(panel, 300f, -20f, 10)
        finishTravel(panel)
        assertEquals("fast upward release reaches the safe bottom", 492f, panel.y + panel.height, .01f)
    }

    @Test fun fastDownwardReleaseFullyRetractsCard() {
        val panel = panel()
        panel.setExpanded(true, false)
        timedSwipe(panel, 100f, 20f, 10)
        finishTravel(panel)
        assertEquals("fast downward release fully retracts", 0f, panel.translationY, .01f)
    }

    @Test fun slowReleaseRetainsIntermediateOffset() {
        val panel = panel()
        timedSwipe(panel, 300f, -10f, 500)
        val released = panel.translationY
        finishTravel(panel)
        assertEquals("slow drag follows the three MOVE samples", -30f, released, .01f)
        assertEquals("slow release never starts endpoint travel", released, panel.translationY, .01f)
    }

    @Test fun draggingDoesNotClickOriginalChildOrToggleOnRelease() {
        val panel = panel()
        var clicks = 0
        var child: View = panel.getChildAt(0)
        while (child is android.view.ViewGroup) child = child.getChildAt(0)
        child.setOnClickListener { clicks++ }
        fun dispatch(action: Int, y: Float) {
            val event = MotionEvent.obtain(0, 10, action, 10f, y, 0)
            panel.dispatchTouchEvent(event); event.recycle()
        }
        dispatch(MotionEvent.ACTION_DOWN, 100f)
        dispatch(MotionEvent.ACTION_MOVE, 70f)
        dispatch(MotionEvent.ACTION_UP, 70f)
        assertEquals(0, clicks)
        assertEquals(-30f, panel.translationY, .01f)
    }

    @Test fun unfocusedInputAllowsWholeCardDragButFocusedInputKeepsEditing() {
        val panel = panel()
        val host = panel.parent as FrameLayout
        val field = android.widget.EditText(panel.context).apply { setText("Album"); isFocusableInTouchMode = true }
        panel.show(LinearLayout(panel.context).apply {
            orientation = LinearLayout.VERTICAL
            addView(field, LinearLayout.LayoutParams(-1, 80))
            addView(View(context), LinearLayout.LayoutParams(-1, 600))
        })
        host.measure(exact(400), exact(500)); host.layout(0, 0, 400, 500)
        panel.isFocusableInTouchMode = true; panel.requestFocus()
        panel.setExpanded(true, false)
        val start = panel.translationY
        fun dispatch(action: Int, y: Float) {
            val event = MotionEvent.obtain(0, 10, action, 40f, y, 0)
            panel.dispatchTouchEvent(event); event.recycle()
        }
        dispatch(MotionEvent.ACTION_DOWN, 40f)
        dispatch(MotionEvent.ACTION_MOVE, 80f)
        dispatch(MotionEvent.ACTION_UP, 80f)
        assertEquals("unfocused field must not disable downward whole-card dragging", start + 40f, panel.translationY, .01f)
        field.requestFocus()
        val editing = panel.translationY
        dispatch(MotionEvent.ACTION_DOWN, 40f)
        dispatch(MotionEvent.ACTION_MOVE, 80f)
        dispatch(MotionEvent.ACTION_UP, 80f)
        assertEquals("actual text editing must keep selection gestures", editing, panel.translationY, .01f)
    }

    @Test fun focusedTallFormDoesNotUndoRaisedSafeBottomOnLayout() {
        val panel = panel()
        val host = panel.parent as FrameLayout
        val field = android.widget.EditText(panel.context)
        panel.show(LinearLayout(panel.context).apply {
            orientation = LinearLayout.VERTICAL
            addView(field, LinearLayout.LayoutParams(-1, 80))
            addView(View(context), LinearLayout.LayoutParams(-1, 700))
        })
        host.measure(exact(400), exact(500)); host.layout(0, 0, 400, 500)
        field.requestFocus()
        panel.setExpanded(true, false)
        panel.requestLayout()
        host.measure(exact(400), exact(500)); host.layout(0, 0, 400, 500)
        assertTrue("focused field must not push raised bottom out of safe viewport", panel.y + panel.height <= 492f)
    }

    @Test fun wheelMovesWholeCardAndStopsAtSameBoundary() {
        val panel = panel()
        fun wheel(amount: Float): Boolean {
            val coords = MotionEvent.PointerCoords().apply { setAxisValue(MotionEvent.AXIS_VSCROLL, amount) }
            val props = MotionEvent.PointerProperties().apply { id = 0; toolType = MotionEvent.TOOL_TYPE_MOUSE }
            val event = MotionEvent.obtain(0, 10, MotionEvent.ACTION_SCROLL, 1, arrayOf(props), arrayOf(coords), 0, 0, 1f, 1f, 0, 0, android.view.InputDevice.SOURCE_MOUSE, 0)
            return panel.onGenericMotionEvent(event).also { event.recycle() }
        }
        assertTrue(wheel(-1f)); assertEquals(-48f, panel.translationY, .01f)
        assertTrue(wheel(-100f)); assertEquals(492f, panel.y + panel.height, .01f)
        assertFalse(wheel(-1f))
        assertTrue(wheel(100f)); assertEquals(0f, panel.translationY, .01f)
    }

    @Test fun programmaticPullUsesNonlinearMd1ButDirectDragCancelsAnimation() {
        val panel = panel()
        panel.setExpanded(true)
        val field = panel.javaClass.getDeclaredField("animator").apply { isAccessible = true }
        val animator = field.get(panel) as android.animation.ValueAnimator
        assertEquals(300L, animator.duration)
        animator.currentPlayTime = animator.duration / 2
        assertEquals("standard MD1 curve at halfway", .7756f * 308f, -panel.translationY, 1f)
        assertTrue("standard curve travels farther than linear halfway", -panel.translationY > 154f)
        assertTrue("still mid-flight", -panel.translationY < 308f)
        touch(panel, MotionEvent.ACTION_DOWN, 100f)
        val start = panel.translationY
        touch(panel, MotionEvent.ACTION_MOVE, 90f)
        assertEquals("finger owns geometry immediately", start - 10f, panel.translationY, .01f)
        assertFalse(animator.isRunning)
        panel.setExpanded(false)
        val close = field.get(panel) as android.animation.ValueAnimator
        assertTrue("partial remaining travel is shorter than full travel", close.duration < 300L)
        close.currentPlayTime = close.duration / 2
        assertEquals("retraction uses the same standard MD1 curve", (start - 10f) * (1f - .7756f), panel.translationY, 2f)
        close.end()
        assertEquals(0f, panel.translationY, .01f)
    }

    @Test fun remainingDistanceAndReleaseSpeedShortenSettleDuration() {
        val panel = panel()
        val field = panel.javaClass.getDeclaredField("animator").apply { isAccessible = true }
        touch(panel, MotionEvent.ACTION_DOWN, 200f)
        touch(panel, MotionEvent.ACTION_MOVE, 46f)
        panel.setExpanded(true)
        val partial = field.get(panel) as android.animation.ValueAnimator
        assertEquals("half of the 308px travel uses half of the 300ms reference", 150L, partial.duration)
        partial.cancel()
        panel.setExpanded(true, releaseVelocity = -4000f)
        val fast = field.get(panel) as android.animation.ValueAnimator
        assertTrue("fast release shortens the same remaining travel", fast.duration < partial.duration)
        assertTrue("settling is animated, not an instantaneous jump", fast.duration > 0L)
        assertEquals("starting settle must not jump", -154f, panel.translationY, .01f)
        fast.end()
        assertEquals(-308f, panel.translationY, .01f)
    }

    @Test fun shadowPixelsExtendBelowSurfaceWithDownwardBias() {
        val panel = panel(70)
        val bitmap = Bitmap.createBitmap(340, 110, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.translate(20f, 20f)
        panel.draw(canvas)
        fun alpha(x: Int, y: Int) = Color.alpha(bitmap.getPixel(x, y))
        assertTrue("shadow must actually render outside bottom edge", alpha(170, 92) > 0)
        assertTrue("MD1 has a visible downward offset, not a centered outline", alpha(170, 92) > alpha(170, 17))
        assertTrue("soft side shadow is rendered too", alpha(18, 55) > 0)
        assertEquals("surface remains opaque", 255, alpha(170, 55))
    }
}
