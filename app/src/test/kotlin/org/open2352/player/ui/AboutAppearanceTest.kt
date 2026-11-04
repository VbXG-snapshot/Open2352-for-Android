package org.open2352.player.ui

import android.graphics.Color
import android.graphics.RectF
import android.graphics.drawable.BitmapDrawable
import android.util.TypedValue
import android.view.ViewOutlineProvider
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.hypot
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
        assertTrue("About artwork must be a static bitmap, never an adaptive icon",
            f.icon.drawable is BitmapDrawable)
        assertNull("Preserve the artwork's original colors", f.icon.imageTintList)
        assertNull(f.icon.colorFilter)
        assertEquals(f.dp(88), f.icon.width)
        assertEquals(f.dp(88), f.icon.height)
        assertEquals(ImageView.ScaleType.FIT_CENTER, f.icon.scaleType)
        assertFalse("The artwork itself must be circular", f.icon.clipToOutline)
        assertSame("Do not install a custom outline", ViewOutlineProvider.BACKGROUND, f.icon.outlineProvider)
        assertNull(f.icon.clipBounds)
        val drawable = f.icon.drawable as BitmapDrawable
        assertEquals(drawable.intrinsicWidth, drawable.intrinsicHeight)
        val mapped = RectF(0f, 0f, drawable.intrinsicWidth.toFloat(), drawable.intrinsicHeight.toFloat())
        f.icon.imageMatrix.mapRect(mapped)
        assertEquals("Show the complete artwork, not a crop", RectF(0f, 0f, f.icon.width.toFloat(), f.icon.height.toFloat()), mapped)
        val bitmap = drawable.bitmap
        assertCircularAlpha(bitmap.width, bitmap.height) { x, y -> Color.alpha(bitmap.getPixel(x, y)) }

        // Compare the resolved resource bytes with the original density artwork, not an adaptive rendering.
        val resourceId = f.context.resources.getIdentifier("about_app_icon", "drawable", f.context.packageName)
        assertTrue("Use an About-owned bitmap resource", resourceId != 0)
        val value = TypedValue()
        f.context.resources.getValue(resourceId, value, true)
        val bucket = mapOf(160 to "mdpi", 240 to "hdpi", 320 to "xhdpi", 480 to "xxhdpi", 640 to "xxxhdpi")[value.density]
        assertNotNull("Resolve a density-specific PNG", bucket)
        assertEquals(resourceId, shadowOf(drawable).createdFromResId)
        val original = ImageIO.read(File("src/main/res/mipmap-$bucket/ic_launcher_round.png"))
        val packaged = f.context.resources.openRawResource(resourceId).use { ImageIO.read(it) }
        assertEquals(original.width, packaged.width)
        assertEquals(original.height, packaged.height)
        for (y in 0 until original.height) for (x in 0 until original.width) {
            assertEquals("Keep original design pixels ($x,$y)", original.getRGB(x, y), packaged.getRGB(x, y))
        }
    }

    private fun assertCircularAlpha(width: Int, height: Int, alpha: (Int, Int) -> Int) {
        assertEquals(width, height)
        assertEquals(0, alpha(0, 0))
        assertEquals(0, alpha(width - 1, 0))
        assertEquals(0, alpha(0, height - 1))
        assertEquals(0, alpha(width - 1, height - 1))
        val radius = width / 2.0
        for (y in 0 until height) for (x in 0 until width) {
            val distance = hypot(x + 0.5 - radius, y + 0.5 - radius)
            // Original PNG resampling leaves alpha 0..4 outside and 251..255 inside.
            // Allow those existing fringes plus a two-pixel antialiased boundary.
            if (distance > radius + 2) assertTrue("Transparent outside circle ($x,$y)", alpha(x, y) <= 4)
            if (distance < radius - 2) assertTrue("Opaque inside circle ($x,$y)", alpha(x, y) >= 251)
        }
    }

    @Test fun originalRoundPngsHaveInherentCircularAlpha() {
        for ((bucket, size) in mapOf("mdpi" to 48, "hdpi" to 72, "xhdpi" to 96, "xxhdpi" to 144, "xxxhdpi" to 192)) {
            val image = ImageIO.read(File("src/main/res/mipmap-$bucket/ic_launcher_round.png"))
            println("Original $bucket: ${image.width}x${image.height}, alpha=${image.colorModel.hasAlpha()}")
            assertEquals(size, image.width)
            assertTrue(image.colorModel.hasAlpha())
            assertCircularAlpha(image.width, image.height) { x, y -> image.getRGB(x, y) ushr 24 }
        }
    }

    @Test @Config(sdk = [26, 28], qualifiers = "mdpi")
    fun staticArtworkMdpi() = roundArtwork(false, 360, 640)
    @Test @Config(sdk = [26, 28], qualifiers = "hdpi")
    fun staticArtworkHdpi() = roundArtwork(false, 360, 640)
    @Test @Config(sdk = [26, 28], qualifiers = "xhdpi")
    fun staticArtworkXhdpi() = roundArtwork(false, 360, 640)
    @Test @Config(sdk = [26, 28], qualifiers = "xxhdpi")
    fun staticArtworkXxhdpi() = roundArtwork(false, 360, 640)
    @Test @Config(sdk = [26, 28], qualifiers = "xxxhdpi")
    fun staticArtworkXxxhdpi() = roundArtwork(false, 360, 640)
    @Test @Config(sdk = [26, 28], qualifiers = "420dpi")
    fun staticArtworkNonstandardDensity() = roundArtwork(true, 360, 640)

    @Test fun lightCompactGroupGap() = groupGap(true, 360, 640)
    @Test fun darkCompactGroupGap() = groupGap(false, 360, 640)
    @Test fun lightFoldGroupGap() = groupGap(true, 873, 903)
    @Test fun darkFoldGroupGap() = groupGap(false, 873, 903)
    @Test fun lightCompactRoundArtwork() = roundArtwork(true, 360, 640)
    @Test fun darkCompactRoundArtwork() = roundArtwork(false, 360, 640)
    @Test fun lightFoldRoundArtwork() = roundArtwork(true, 873, 903)
    @Test fun darkFoldRoundArtwork() = roundArtwork(false, 873, 903)
}
