package org.open2352.player.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.Drawable
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.ui.about.AboutCard
import org.open2352.player.ui.overlay.CardHost
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SettingsThemeColorsTest {
    private class Fixture(light: Boolean) {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(),
            if (light) R.style.Theme_Open2352_Light else R.style.Theme_Open2352)
        val root = FrameLayout(context)
        val scrim = FrameLayout(context)
        val card = LayoutInflater.from(context).inflate(R.layout.dialog_about, scrim, false)
        val selected = mutableListOf<String>()
        val owner: AboutCard
        val selector: View get() = card.findViewById(R.id.settings_theme)
        val menu: ViewGroup get() = root.findViewWithTag("settings-theme-menu")
        val items: LinearLayout get() = menu.getChildAt(0) as LinearLayout
        init {
            ThemeUtils.saveMode(context, if (light) ThemeUtils.MODE_LIGHT else ThemeUtils.MODE_DARK)
            root.addView(scrim, FrameLayout.LayoutParams(-1, -1))
            scrim.addView(card, FrameLayout.LayoutParams(-1, 500))
            owner = AboutCard(context, CardHost(root, View(context)), scrim, card,
                Handler(Looper.getMainLooper()), { false }, { "Open2352" })
            owner.setAccent(0xff009688.toInt())
            owner.bindSettings(View(context)) { selected += it; ThemeUtils.saveMode(context, it) }
            layout()
        }
        fun layout(width: Int = root.width.takeIf { it > 0 } ?: 400,
                   height: Int = root.height.takeIf { it > 0 } ?: 800) {
            repeat(3) {
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                root.viewTreeObserver.dispatchOnPreDraw()
                card.viewTreeObserver.dispatchOnPreDraw()
                root.findViewWithTag<View>("settings-theme-menu")?.viewTreeObserver?.dispatchOnPreDraw()
            }
        }
        fun settle() { Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(300)) }
        fun open() { selector.performClick(); layout(); settle() }
    }
    @Test @Config(sdk = [21, 22, 27, 37])
    fun buttonsAndPlatformDialogsUseNeutralThemeColors() {
        for (light in listOf(true, false)) {
            val f = Fixture(light)
            val expected = if (light) 0xff34383f.toInt() else 0xffd7d9dd.toInt()
            assertEquals(expected, f.card.findViewById<TextView>(R.id.settings_verification_history).currentTextColor)
            assertEquals(expected, ThemeUtils.themeColor(f.context, android.R.attr.colorControlActivated))
            val rip = LayoutInflater.from(f.context).inflate(R.layout.dialog_rip, f.root, false)
            for (id in listOf(R.id.rip_back, R.id.rip_apply, R.id.rip_confirm, R.id.rip_verification_history)) {
                assertEquals(expected, rip.findViewById<TextView>(id).currentTextColor)
            }
            val dialog = android.app.AlertDialog.Builder(f.context).setMessage("校验")
                .setPositiveButton(android.R.string.ok, null).setNegativeButton(android.R.string.cancel, null).create()
            assertEquals(expected, ThemeUtils.themeColor(dialog.context, android.R.attr.colorAccent))
        }
    }

    private fun pixels(drawable: Drawable): List<Int> {
        val bitmap = Bitmap.createBitmap(240, 48, Bitmap.Config.ARGB_8888)
        drawable.setBounds(0, 0, 240, 48)
        drawable.draw(Canvas(bitmap))
        val colors = IntArray(240 * 48)
        bitmap.getPixels(colors, 0, 240, 0, 0, 240, 48)
        bitmap.recycle()
        return colors.toList()
    }
    private fun visuals(light: Boolean) {
        val f = Fixture(light)
        assertTrue("Theme must reuse RIP's label/value field, not a Spinner", f.selector is LinearLayout)
        val selector = f.selector as LinearLayout
        val rip = LayoutInflater.from(f.context).inflate(R.layout.dialog_rip, f.root, false)
        val reference = rip.findViewById<LinearLayout>(R.id.spin_format_btn)
        val value = selector.getChildAt(0) as TextView
        val referenceValue = reference.getChildAt(0) as TextView
        assertEquals(if (light) "亮色" else "暗色", value.text.toString())
        assertEquals(reference.layoutParams.height, selector.layoutParams.height)
        assertEquals(reference.paddingBottom, selector.paddingBottom)
        assertEquals(referenceValue.currentTextColor, value.currentTextColor)
        assertEquals(referenceValue.textSize, value.textSize)
        assertEquals(pixels(reference.background), pixels(selector.background))
        assertEquals(pixels((reference.getChildAt(1) as ImageView).drawable),
            pixels((selector.getChildAt(1) as ImageView).drawable))
        val label = (selector.parent as ViewGroup).getChildAt(0) as TextView
        assertEquals("主题", label.text.toString())
        assertEquals(ThemeUtils.themeColor(f.context, R.attr.cMuted), label.currentTextColor)
        assertTrue(f.selected.isEmpty())
        f.open()
        assertEquals(View.VISIBLE, f.menu.visibility)
        assertEquals(selector.width, f.menu.layoutParams.width)
        assertEquals(1f, f.menu.alpha)
        assertNull(f.menu.clipBounds)
        assertEquals(0xff009688.toInt(), label.currentTextColor)
        assertEquals(3, f.items.childCount)
        for ((index, text) in listOf("亮色", "暗色", "跟随系统").withIndex()) {
            val row = f.items.getChildAt(index) as LinearLayout
            val textView = row.getChildAt(0) as TextView
            assertEquals(text, textView.text.toString())
            assertEquals(if (index == if (light) 0 else 1) 0xff009688.toInt()
                else ThemeUtils.themeColor(f.context, R.attr.cFg), textView.currentTextColor)
            assertEquals(ThemeUtils.dp(f.context, 48f), row.minimumHeight)
        }
        assertEquals(pixels(f.context.getDrawable(R.drawable.bg_card)!!), pixels(f.menu.background))
        f.items.getChildAt(2).performClick(); f.settle()
        assertEquals(listOf(ThemeUtils.MODE_AUTO), f.selected)
        assertEquals("跟随系统", value.text.toString())
        assertEquals(View.GONE, f.menu.visibility)
        assertEquals(ThemeUtils.themeColor(f.context, R.attr.cMuted), label.currentTextColor)
    }
    @Test fun lightSelectorAndMenuReuseRipVisuals() = visuals(true)
    @Test fun darkSelectorAndMenuReuseRipVisuals() = visuals(false)
    @Test fun backOutsideToggleAndGeometryDismissOnlyMenu() {
        val f = Fixture(false)
        f.open(); assertTrue(f.owner.handleBack()); f.settle()
        assertEquals(View.GONE, f.menu.visibility)
        assertEquals(View.VISIBLE, f.scrim.visibility)
        f.open(); f.scrim.performClick(); f.settle()
        assertEquals(View.GONE, f.menu.visibility)
        assertEquals(View.VISIBLE, f.scrim.visibility)
        f.open()
        val outside = f.root.getChildAt(f.root.indexOfChild(f.menu) - 1)
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_UP)) {
            val event = android.view.MotionEvent.obtain(0, 10, action, 1f, 1f, 0)
            assertTrue("Outside dismissal owns the gesture", outside.dispatchTouchEvent(event))
            event.recycle()
        }
        f.settle()
        assertEquals(View.GONE, f.menu.visibility)
        assertEquals(View.VISIBLE, f.scrim.visibility)
        f.open(); f.selector.performClick(); f.settle()
        assertEquals(View.GONE, f.menu.visibility)
        f.open(); f.items.getChildAt(1).performClick(); f.settle()
        assertTrue("Reselecting the saved theme must not request recreation", f.selected.isEmpty())
        f.open(); f.layout(873, 903)
        assertEquals(View.GONE, f.menu.visibility)
        f.open()
        assertEquals(f.selector.width, f.menu.layoutParams.width)
        val bounds = f.menu.layoutParams as FrameLayout.LayoutParams
        assertTrue(bounds.topMargin >= 0)
        assertTrue(bounds.topMargin + bounds.height <= f.root.height)
        assertTrue(f.selected.isEmpty())
    }
}
