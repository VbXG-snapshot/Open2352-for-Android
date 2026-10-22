package org.open2352.player.ui

import android.view.LayoutInflater
import android.view.MotionEvent
import android.widget.FrameLayout
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class BarViewTest {
    @Before fun theme() { RuntimeEnvironment.getApplication().setTheme(R.style.Theme_Open2352) }

    @Test fun xmlInflationAndFractionClampKeepNaN() {
        val root = LayoutInflater.from(RuntimeEnvironment.getApplication()).inflate(R.layout.item_track, null)
        val bar = root.findViewById<BarView>(R.id.track_bar)
        assertNotNull(bar)
        bar.setFraction(-2f); assertEquals(0f, bar.getFraction(), 0f)
        bar.setFraction(2f); assertEquals(1f, bar.getFraction(), 0f)
        bar.setFraction(Float.NaN); assertTrue(bar.getFraction().isNaN())
    }

    @Test fun paddedTouchCancelReportsEndWithoutChangingLastDraggedFraction() {
        val bar = BarView(RuntimeEnvironment.getApplication())
        val parent = FrameLayout(bar.context); parent.addView(bar)
        bar.layout(0, 0, 120, 20); bar.setPadding(10, 0, 10, 0); bar.setInteractive(true)
        val events = mutableListOf<String>()
        bar.setOnSeekListener { r, d, u -> events.add("$r:$d:$u") }
        touch(bar, MotionEvent.ACTION_DOWN, -5f); touch(bar, MotionEvent.ACTION_MOVE, 60f)
        touch(bar, MotionEvent.ACTION_CANCEL, 200f)
        assertEquals(listOf("0.0:true:false", "0.5:false:false", "1.0:false:true"), events)
        assertEquals(.5f, bar.getFraction(), 0f)
        touch(bar, MotionEvent.ACTION_UP, 10f); assertEquals(.5f, bar.getFraction(), 0f)
        bar.layout(0, 0, 20, 20); touch(bar, MotionEvent.ACTION_MOVE, 15f)
        assertEquals(0f, bar.getFraction(), 0f)
        bar.setOnSeekListener(null); assertFalse(touch(bar, MotionEvent.ACTION_DOWN, 10f))
    }

    private fun touch(bar: BarView, action: Int, x: Float): Boolean {
        val event = MotionEvent.obtain(0, 0, action, x, 0f, 0)
        return try { bar.onTouchEvent(event) } finally { event.recycle() }
    }
}
