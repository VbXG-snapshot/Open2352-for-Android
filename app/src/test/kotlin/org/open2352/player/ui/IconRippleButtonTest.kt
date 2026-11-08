package org.open2352.player.ui

import android.graphics.Rect
import android.graphics.drawable.RippleDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [23, 28, 37])
class IconRippleButtonTest {
    @Config(sdk = [23, 28])
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.LEGACY)
    @Test fun loopIconIsLargerAndStartsMutedWithoutChangingTouchTarget() {
        for (theme in listOf(R.style.Theme_Open2352, R.style.Theme_Open2352_Light)) {
            val context = android.view.ContextThemeWrapper(RuntimeEnvironment.getApplication(), theme)
            val main = LayoutInflater.from(context).inflate(R.layout.activity_main, null) as ViewGroup
            val button = main.findViewById<ViewGroup>(R.id.btn_loop)
            val icon = main.findViewById<ImageView>(R.id.loop_icon)
            assertEquals(ThemeUtils.dp(context, 19f), icon.layoutParams.width)
            assertEquals(ThemeUtils.dp(context, 19f), icon.layoutParams.height)
            assertEquals(ThemeUtils.dp(context, 44f), button.layoutParams.width)
            assertEquals(ThemeUtils.dp(context, 48f), button.layoutParams.height)
            assertEquals(ThemeUtils.themeColor(context, R.attr.cFg), icon.imageTintList!!.defaultColor)
            assertEquals(0.38f, icon.alpha, 0.001f)
            assertEquals(R.drawable.ic_loop_all, org.robolectric.Shadows.shadowOf(icon.drawable).createdFromResId)
            for (id in listOf(R.id.btn_rip, R.id.btn_edit_album)) {
                val other = main.findViewById<ViewGroup>(id).getChildAt(0)
                assertEquals(ThemeUtils.dp(context, 18f), other.layoutParams.width)
                assertEquals(ThemeUtils.dp(context, 18f), other.layoutParams.height)
            }
        }
    }

    @Test fun lightThemeUsesDarkVisibleRippleInk() {
        val context = android.view.ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.Theme_Open2352_Light)
        val ink = ThemeUtils.themeColor(context, android.R.attr.colorControlHighlight)
        assertTrue("light surfaces need dark ripple ink", android.graphics.Color.red(ink) < 128)
        assertTrue("ripple must not be transparent", android.graphics.Color.alpha(ink) >= 30)
    }

    @Test fun everyMainAndTrackButtonCentersRippleOnIconInBothDirections() {
        val context = RuntimeEnvironment.getApplication()
        context.setTheme(R.style.Theme_Open2352)
        for (direction in listOf(View.LAYOUT_DIRECTION_LTR, View.LAYOUT_DIRECTION_RTL)) {
            val main = LayoutInflater.from(context).inflate(R.layout.activity_main, null) as ViewGroup
            val row = LayoutInflater.from(context).inflate(R.layout.item_track, null) as ViewGroup
            val ids = listOf(R.id.btn_tray, R.id.btn_stop, R.id.btn_rip,
                R.id.btn_edit_album, R.id.btn_settings, R.id.btn_prev, R.id.btn_next, R.id.btn_loop)
            val buttons = ids.map { main.findViewById<ViewGroup>(it) } + row.findViewById<ViewGroup>(R.id.track_edit)
            for (button in buttons) {
                button.layoutDirection = direction
                val width = button.layoutParams.width
                val height = if (button.layoutParams.height > 0) button.layoutParams.height else ThemeUtils.dp(context, 55f)
                button.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                button.layout(0, 0, width, height)
                val icon = button.getChildAt(0) as ImageView
                val bounds = Rect()
                (button.background as RippleDrawable).getHotspotBounds(bounds)
                val label = "button ${context.resources.getResourceEntryName(button.id)} direction=$direction"
                assertEquals("$label horizontal center", (icon.left + icon.right) / 2f, bounds.exactCenterX(), 0.5f)
                assertEquals("$label vertical center", (icon.top + icon.bottom) / 2f, bounds.exactCenterY(), 0.5f)
                assertEquals("$label square ripple bounds", bounds.width(), bounds.height())
                // Retain the original edge-aligned icon placement and full hit rectangle.
                val gravity = (icon.layoutParams as android.widget.FrameLayout.LayoutParams).gravity
                assertEquals("$label icon gravity", if (button.id == R.id.btn_prev || button.id == R.id.btn_next)
                    android.view.Gravity.CENTER else if (button.id in listOf(R.id.btn_rip, R.id.btn_edit_album, R.id.btn_loop))
                    android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                    else android.view.Gravity.END or android.view.Gravity.CENTER_VERTICAL, gravity)
                assertEquals(width, button.width)
                assertEquals(height, button.height)
            }
        }
    }
}
