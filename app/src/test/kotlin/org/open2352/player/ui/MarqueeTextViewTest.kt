package org.open2352.player.ui

import android.app.Activity
import android.content.Context
import android.os.SystemClock
import android.util.AttributeSet
import android.view.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.*
import org.robolectric.annotation.*
import java.lang.reflect.Modifier
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class MarqueeTextViewTest {
    @Before fun theme() { RuntimeEnvironment.getApplication().setTheme(R.style.Theme_Open2352) }
    companion object {
        private fun field(obj: Any, name: String): Any? = MarqueeTextView::class.java.getDeclaredField(name).apply { isAccessible = true }.get(obj)
        private fun call(obj: Any, name: String) { MarqueeTextView::class.java.getDeclaredMethod(name).apply { isAccessible = true }.invoke(obj) }
    }
    class ConstructorProbe(context: Context, attrs: AttributeSet) : MarqueeTextView(context, attrs) {
        companion object { var callbacks = 0; var sawDefault = false }
        override fun onTextChanged(text: CharSequence?, start: Int, lengthBefore: Int, lengthAfter: Int) {
            callbacks++
            try {
                if (field(this, "mTicker") == null) { sawDefault = true; assertEquals(0f, field(this, "mSpeed") as Float, 0f) }
            } catch (e: Exception) { throw AssertionError(e) }
            super.onTextChanged(text, start, lengthBefore, lengthAfter)
        }
    }
    @Test fun superclassTextCallbacksRunWithJvmDefaultsAndXmlInflates() {
        ConstructorProbe.callbacks = 0; ConstructorProbe.sawDefault = false
        val attrs = Robolectric.buildAttributeSet().addAttribute(android.R.attr.text, "constructor text").build()
        val probe = ConstructorProbe(RuntimeEnvironment.getApplication(), attrs)
        assertEquals("constructor text", probe.text.toString()); assertTrue(ConstructorProbe.callbacks > 0); assertTrue(ConstructorProbe.sawDefault)
        val root = LayoutInflater.from(probe.context).inflate(R.layout.item_track, null)
        assertTrue(root.findViewById<View>(R.id.track_name) is MarqueeTextView)
        assertNotNull(MarqueeTextView(probe.context, attrs, android.R.attr.textViewStyle))
    }
    @Test fun windowVisibilityCallbackRetainsPublicRuntimeContract() {
        val callback = MarqueeTextView::class.java.getDeclaredMethod("onWindowVisibilityChanged", Int::class.javaPrimitiveType)
        assertTrue("Framework callback must remain public", Modifier.isPublic(callback.modifiers))
    }
    @Test fun implementationConstantsRemainPrivate() {
        for (name in arrayOf("HOLD_MS", "SPEED_DP_S", "PHASE_HOLD_START", "PHASE_SCROLL", "PHASE_HOLD_END")) {
            assertTrue(name, Modifier.isPrivate(MarqueeTextView::class.java.getDeclaredField(name).modifiers))
        }
        for (name in arrayOf("MORPH_MS", "PILL_MS")) {
            assertTrue(name, Modifier.isPrivate(PlayPauseButton::class.java.getDeclaredField(name).modifiers))
        }
    }
    class TickProbe(context: Context) : MarqueeTextView(context) {
        val pending = ArrayDeque<Runnable>()
        var posts = 0
        var removals = 0
        override fun postOnAnimation(action: Runnable) {
            assertNotNull(action); pending.addLast(action); posts++
            assertEquals("only one ticker may be queued", 1, pending.size)
        }
        override fun removeCallbacks(action: Runnable): Boolean {
            assertEquals(1, pending.size); assertSame(pending.removeFirst(), action); removals++; return true
        }
        fun tick(ms: Long) {
            assertEquals(1, pending.size); SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + ms)
            val before = posts; pending.removeFirst().run()
            assertEquals("a running tick posts exactly once", before + 1, posts); assertEquals(1, pending.size)
        }
    }
    private fun overflowingView(id: Int): TickProbe {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val view = TickProbe(activity)
        view.id = id; view.text = "a very long title that must scroll across the entire screen repeatedly"; view.textSize = 30f
        activity.setContentView(view)
        view.measure(View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(60, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 100, 60)
        return view
    }
    private fun assertState(view: TickProbe, phase: Int, offset: Float, until: Long) {
        assertEquals(phase, field(view, "mPhase")); assertEquals(offset, field(view, "mOffset") as Float, 0f)
        assertEquals(Math.round(offset), view.scrollX); assertEquals(until, field(view, "mPhaseUntil"))
        assertEquals(SystemClock.uptimeMillis(), field(view, "mLastTick")); assertTrue(field(view, "mRunning") as Boolean)
        assertEquals(1, view.pending.size)
    }
    @Test fun noncontinuousTickerClampsHoldsAtEndAndResetsExactly() {
        val view = overflowingView(View.NO_ID); val startUntil = field(view, "mPhaseUntil") as Long
        assertState(view, 0, 0f, startUntil)
        val posts = view.posts; call(view, "updateTicker"); call(view, "updateTicker")
        assertEquals("repeated updates cannot post duplicate tickers", posts, view.posts)
        view.tick(startUntil - SystemClock.uptimeMillis() - 1); assertState(view, 0, 0f, startUntil)
        view.tick(1); assertState(view, 1, 0f, startUntil)
        val max = field(view, "mMaxOffset") as Float
        view.tick(100000); val endUntil = SystemClock.uptimeMillis() + 2000
        assertState(view, 2, max, endUntil); view.tick(1999); assertState(view, 2, max, endUntil)
        view.tick(1); val resetUntil = SystemClock.uptimeMillis() + 2000
        assertState(view, 0, 0f, resetUntil); view.tick(1999); assertState(view, 0, 0f, resetUntil)
        view.tick(1); assertState(view, 1, 0f, resetUntil)
        view.tick(250); assertState(view, 1, 10f * view.resources.displayMetrics.density, resetUntil)
        call(view, "onDetachedFromWindow"); assertTrue(view.pending.isEmpty())
    }
    @Test fun continuousTickerWrapsToFreshThreeSecondHold() {
        val view = overflowingView(R.id.now_title); assertTrue(view.pending.isEmpty())
        view.setPlaybackAllowsScroll(true); val startUntil = SystemClock.uptimeMillis() + 3000
        assertState(view, 0, 0f, startUntil); view.tick(3000); assertState(view, 1, 0f, startUntil)
        view.tick(250); assertState(view, 1, 10f * view.resources.displayMetrics.density, startUntil)
        view.tick(100000); val wrapUntil = SystemClock.uptimeMillis() + 3000
        assertState(view, 0, 0f, wrapUntil); view.tick(2999); assertState(view, 0, 0f, wrapUntil)
        view.tick(1); assertState(view, 1, 0f, wrapUntil)
        view.setPlaybackAllowsScroll(false); assertFalse(field(view, "mRunning") as Boolean)
        assertEquals(0f, field(view, "mOffset") as Float, 0f); assertEquals(0, view.scrollX)
        assertEquals(0, field(view, "mPhase")); assertEquals(SystemClock.uptimeMillis() + 3000, field(view, "mPhaseUntil"))
        assertTrue(view.pending.isEmpty())
    }
    @Test fun tickerHonorsHoldPlaybackTextChangesAndDetachRemoval() {
        val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
        val view = TickProbe(activity); view.id = R.id.now_title
        view.text = "a very long title that must scroll across the entire screen repeatedly"; view.textSize = 30f
        activity.setContentView(view)
        view.measure(View.MeasureSpec.makeMeasureSpec(100, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(60, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 100, 60)
        assertFalse(field(view, "mRunning") as Boolean); view.setPlaybackAllowsScroll(true); assertTrue(field(view, "mRunning") as Boolean)
        view.tick(2990); assertEquals(0, view.scrollX); view.tick(20); assertEquals(0, view.scrollX)
        view.tick(250); assertTrue(view.scrollX > 0)
        view.text = "short"; assertEquals(0, view.scrollX)
        view.setPlaybackAllowsScroll(false); assertFalse(field(view, "mRunning") as Boolean)
        view.text = "another extremely long title for attachment lifecycle scrolling verification"
        view.layout(0, 0, 101, 60); view.setPlaybackAllowsScroll(true)
        call(view, "onDetachedFromWindow"); assertFalse(field(view, "mRunning") as Boolean)
        assertTrue(view.pending.isEmpty()); assertTrue(view.removals > 0)
        SystemClock.setCurrentTimeMillis(SystemClock.uptimeMillis() + 4000); assertEquals(0, view.scrollX)
        call(view, "onAttachedToWindow"); assertTrue(field(view, "mRunning") as Boolean)
        view.visibility = View.GONE; assertFalse(field(view, "mRunning") as Boolean)
        view.setHaloEnabled(true); assertTrue(view.isHaloEnabled()); view.setHaloEnabled(false); assertFalse(view.isHaloEnabled())
    }
}
