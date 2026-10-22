package org.open2352.player.ui

import android.graphics.Outline
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.ui.about.AboutCard
import org.open2352.player.ui.overlay.CardHost
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class AboutAppearanceTest {
    private class Fixture(light: Boolean, widthDp: Int, heightDp: Int) {
        val context = ContextThemeWrapper(RuntimeEnvironment.getApplication(),
            if (light) R.style.Theme_Open2352_Light else R.style.Theme_Open2352)
        val root = FrameLayout(context)
        val scrim = FrameLayout(context)
        val card = LayoutInflater.from(context).inflate(R.layout.dialog_about, scrim, false)
        val home: ViewGroup = card.findViewById(R.id.about_home)
        val header = home.getChildAt(0) as ViewGroup
        val icon = header.getChildAt(0) as ImageView
        init {
            root.addView(scrim, FrameLayout.LayoutParams(-1, -1))
            scrim.addView(card, FrameLayout.LayoutParams(-1, -2))
            val owner = AboutCard(context, CardHost(root, View(context)), scrim, card,
                Handler(Looper.getMainLooper()), { false }, { "Open2352" })
            fun layout() {
                val width = dp(widthDp)
                val height = dp(heightDp)
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
            }
            layout()
            owner.open(null)
            repeat(3) { layout() }
        }
        fun dp(value: Int) = ThemeUtils.dp(context, value.toFloat())
        fun bounds(view: View): Rect = Rect(0, 0, view.width, view.height).also {
            (card as ViewGroup).offsetDescendantRectToMyCoords(view, it)
        }
    }

    private fun groupGap(light: Boolean, width: Int, height: Int) {
        val f = Fixture(light, width, height)
        val field = f.bounds(f.card.findViewById(R.id.settings_theme))
        val entries = listOf(R.id.about_btn_license, R.id.about_btn_source,
            R.id.about_btn_privacy, R.id.about_btn_third, R.id.about_btn_maintainer)
        for (id in entries) {
            val entry = f.bounds(f.card.findViewById(id))
            assertEquals("Theme underline to entry group must have normal 24dp spacing",
                f.dp(24), entry.top - field.bottom)
            assertTrue("Entries must fit inside the card", entry.bottom <= f.card.height)
        }
        val icon = f.bounds(f.icon)
        val header = f.bounds(f.header)
        assertTrue("88dp artwork must not clip at the top", icon.top >= header.top)
        assertTrue("Header must not overlap theme field", header.bottom <= field.top)
        assertTrue("Header children must fit", f.header.getChildAt(2).bottom <= f.header.height)
    }

    private fun roundArtwork(light: Boolean, width: Int, height: Int) {
        val f = Fixture(light, width, height)
        assertEquals("Use the existing round launcher artwork", R.mipmap.ic_launcher_round,
            shadowOf(f.icon.drawable).createdFromResId)
        assertNull("Preserve the artwork's original colors", f.icon.imageTintList)
        assertNull(f.icon.colorFilter)
        assertEquals(f.dp(88), f.icon.width)
        assertEquals(f.dp(88), f.icon.height)
        assertTrue("OEM adaptive masks must be clipped to a circle", f.icon.clipToOutline)
        val outline = Outline()
        f.icon.outlineProvider.getOutline(f.icon, outline)
        val bounds = Rect()
        assertTrue("A circle has round-rect bounds", outline.getRect(bounds))
        assertEquals(Rect(0, 0, f.dp(88), f.dp(88)), bounds)
        assertEquals(f.dp(88) / 2f, outline.radius, 0.01f)
        assertTrue(outline.canClip())
    }

    @Test fun lightCompactGroupGap() = groupGap(true, 360, 640)
    @Test fun darkCompactGroupGap() = groupGap(false, 360, 640)
    @Test fun lightFoldGroupGap() = groupGap(true, 873, 903)
    @Test fun darkFoldGroupGap() = groupGap(false, 873, 903)
    @Test fun lightCompactRoundArtwork() = roundArtwork(true, 360, 640)
    @Test fun darkCompactRoundArtwork() = roundArtwork(false, 360, 640)
    @Test fun lightFoldRoundArtwork() = roundArtwork(true, 873, 903)
    @Test fun darkFoldRoundArtwork() = roundArtwork(false, 873, 903)
}
