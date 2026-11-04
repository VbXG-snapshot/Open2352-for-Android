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

    @Test @Config(sdk = [28, 35, 37]) fun modalScrimDimsStatusBarAndRestoresItAfterClose() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().visible().get()
        activity.setTheme(org.open2352.player.R.style.Theme_Open2352_Light)
        activity.setContentView(org.open2352.player.R.layout.activity_main)
        val root = activity.findViewById<android.widget.FrameLayout>(org.open2352.player.R.id.screen)
        ScreenAppearance.applySystemBars(activity, true, activity.window)
        root.setPadding(0, 24, 0, 0)
        root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 400, 800)
        val scrim = root.findViewById<View>(org.open2352.player.R.id.about_scrim)
        val bg = ThemeUtils.themeColor(activity, org.open2352.player.R.attr.cBg)
        fun statusColor(): Int {
            root.viewTreeObserver.dispatchOnPreDraw()
            if (android.os.Build.VERSION.SDK_INT < 35) return activity.window.statusBarColor
            val bitmap = android.graphics.Bitmap.createBitmap(400, 800, android.graphics.Bitmap.Config.ARGB_8888)
            root.draw(android.graphics.Canvas(bitmap))
            return bitmap.getPixel(200, 12)
        }
        assertEquals(bg, statusColor())
        scrim.visibility = View.VISIBLE
        root.measure(View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY))
        root.layout(0, 0, 400, 800)
        scrim.alpha = 1f
        val dimmed = statusColor()
        assertTrue("status bar must darken with modal scrim: bg=$bg actual=$dimmed width=${scrim.width} padding=${root.paddingTop} shown=${scrim.isShown}", android.graphics.Color.red(dimmed) < android.graphics.Color.red(bg) - 40)
        scrim.alpha = 0.5f
        val halfway = statusColor()
        assertTrue(android.graphics.Color.red(halfway) > android.graphics.Color.red(dimmed))
        assertTrue(android.graphics.Color.red(halfway) < android.graphics.Color.red(bg))
        scrim.visibility = View.GONE
        assertEquals(bg, statusColor())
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
