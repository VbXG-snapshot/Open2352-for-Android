package org.open2352.player.ui

import android.graphics.Insets
import android.view.View
import android.view.WindowInsets
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.ui.appearance.ScreenAppearance
import org.robolectric.Robolectric
import org.robolectric.annotation.Config
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35, 37])
class WindowInsetsTest {
    @Test fun repeatedBarsCutoutAndKeyboardInsetsPreserveBaselineWithoutAccumulation() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).create().get()
        val root = View(activity)
        root.setPadding(3, 5, 7, 11)
        activity.setContentView(root)
        ScreenAppearance.applySystemBars(activity, true, activity.window)
        val bars = WindowInsets.Builder()
            .setInsets(WindowInsets.Type.statusBars(), Insets.of(0, 24, 0, 0))
            .setInsets(WindowInsets.Type.navigationBars(), Insets.of(0, 0, 0, 48))
            .setInsets(WindowInsets.Type.displayCutout(), Insets.of(20, 0, 0, 0))
            .build()
        repeat(3) { root.dispatchApplyWindowInsets(bars) }
        assertEquals(23, root.paddingLeft); assertEquals(29, root.paddingTop)
        assertEquals(7, root.paddingRight); assertEquals(59, root.paddingBottom)
        val keyboard = WindowInsets.Builder(bars)
            .setInsets(WindowInsets.Type.ime(), Insets.of(0, 0, 0, 300)).build()
        repeat(3) { root.dispatchApplyWindowInsets(keyboard) }
        assertEquals(311, root.paddingBottom)
        root.dispatchApplyWindowInsets(bars)
        assertEquals(59, root.paddingBottom)
    }

    @Test fun openOverlayCardRepositionsInsideKeyboardReducedHost() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).create().get()
        val host = android.widget.FrameLayout(activity)
        val anchor = View(activity)
        val scrim = android.widget.FrameLayout(activity)
        val card = View(activity)
        host.addView(anchor, android.widget.FrameLayout.LayoutParams(40, 20))
        host.addView(scrim, android.widget.FrameLayout.LayoutParams(-1, -1))
        scrim.addView(card, android.widget.FrameLayout.LayoutParams(260, 100))
        activity.setContentView(host)
        host.layout(0, 0, 300, 600); anchor.layout(100, 500, 140, 520)
        scrim.visibility = View.VISIBLE; card.visibility = View.VISIBLE
        val owner = org.open2352.player.ui.overlay.CardHost(host, anchor)
        // Root is resized by its parent's IME padding while the editor remains open.
        host.layout(0, 0, 300, 200)
        assertTrue("card must stay above IME", (card.layoutParams as android.widget.FrameLayout.LayoutParams).topMargin + card.measuredHeight <= 200)
        assertTrue(card.measuredHeight > 0)
    }

    @Test @Config(sdk = [21]) fun legacyWindowNeverAddsModernInsetsOrResetsPadding() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).create().get()
        val root = View(activity); root.setPadding(3, 5, 7, 11); activity.setContentView(root)
        ScreenAppearance.applySystemBars(activity, false, activity.window)
        assertEquals(3, root.paddingLeft); assertEquals(5, root.paddingTop)
        assertEquals(7, root.paddingRight); assertEquals(11, root.paddingBottom)
    }
}
