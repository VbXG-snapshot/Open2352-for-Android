package org.open2352.player.ui.appearance

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.util.TypedValue
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/**
 * Real packaged lossless WebP and framework BitmapDrawables. Assets are the approved
 * 1080px, non-dithered original-SVG resvg renders, encoded by Pillow with
 * lossless=true, quality=100, method=6. Metropolis replaces the size study's ranges;
 * its decoded pixels exactly match q_metropolis_<theme>.svg rendered at 1080px.
 * GraphicsShadowPicker's minApi is 26 even in NATIVE mode: API 21-24 intentionally run
 * byte-backed headers, resource selection, and draw-no-throw only. Their legacy decoder
 * returns a synthetic 100px bitmap for WebP, not the real image dimensions or pixels.
 * Decoded-size/pixel tests explicitly select API 28/37, not assume/skip or trust shadows.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 22, 23, 24, 28, 37], application = Application::class, qualifiers = "mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PlaceholderCoversResourceTest {
    private val resources get() = RuntimeEnvironment.getApplication().resources
    private val theme get() = RuntimeEnvironment.getApplication().theme

    @Test fun everyPackagedResourceInflatesAndDrawsAtMultipleSizes() {
        for (cover in covers) {
            val drawable = inflate(cover)
            assertNotNull(cover.name, drawable.constantState)
            for (size in listOf(48, 160, 256)) {
                val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                try {
                    drawable.setBounds(0, 0, size, size)
                    drawable.draw(Canvas(bitmap))
                    assertEquals(cover.name, Rect(0, 0, size, size), drawable.bounds)
                } finally {
                    bitmap.recycle()
                }
            }
        }
        report("inflation and draw-no-throw at 48/160/256px", covers.size)
    }

    @Test fun resolvedResourcesAreOriginalSizeLosslessWebpWithoutDensityScaling() {
        for (cover in covers) {
            val value = TypedValue().also { resources.getValue(cover.id, it, true) }
            // AAPT adds nodpi's minimum API (v4) when normalizing compiled paths.
            val selected = value.string.toString().replace("res/drawable-nodpi-v4/", "res/drawable-nodpi/")
            assertEquals(cover.name, "res/drawable-nodpi/${cover.name}.webp", selected)
            assertEquals(cover.name, TypedValue.DENSITY_NONE, value.density)
            val bytes = resources.openRawResource(cover.id).use { it.readBytes() }
            assertTrue("${cover.name}: complete simple lossless header", bytes.size >= 25)
            assertEquals(cover.name, "RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
            assertEquals(cover.name, "WEBP", String(bytes, 8, 4, Charsets.US_ASCII))
            assertEquals(cover.name, "VP8L", String(bytes, 12, 4, Charsets.US_ASCII))
            assertEquals(cover.name, 0x2f, bytes[20].toInt() and 0xff)
            // The approved Pillow files use a simple VP8L chunk, not extended VP8X.
            // Read the real encoded dimensions even where Robolectric shadows decoding.
            val bits = (0..3).fold(0L) { n, i ->
                n or ((bytes[21 + i].toLong() and 255) shl (8 * i))
            }
            assertEquals(cover.name, SOURCE_SIZE, (bits and 0x3fff).toInt() + 1)
            assertEquals(cover.name, SOURCE_SIZE, ((bits shr 14) and 0x3fff).toInt() + 1)
            inflate(cover)
        }
        report("nodpi lossless WebP headers with encoded 1080px dimensions (not shadow decode pixels)", covers.size)
    }

    @Test @Config(qualifiers = "xxxhdpi")
    fun highDensityResourcesKeepNodpiSelectionAndEncodedSize() {
        assertEquals(640, resources.displayMetrics.densityDpi)
        resolvedResourcesAreOriginalSizeLosslessWebpWithoutDensityScaling()
    }

    @Test @Config(sdk = [28, 37])
    fun nativeDecodedBitmapsKeepOriginalSizeAtMdpi() {
        assertEquals(160, resources.displayMetrics.densityDpi)
        assertNativeDecodedSize()
    }

    @Test @Config(sdk = [28, 37], qualifiers = "xxxhdpi")
    fun nativeDecodedBitmapsKeepOriginalSizeAtXxxhdpi() {
        assertEquals(640, resources.displayMetrics.densityDpi)
        assertNativeDecodedSize()
    }

    private fun assertNativeDecodedSize() {
        for (cover in covers) {
            val drawable = inflate(cover)
            assertEquals(cover.name, SOURCE_SIZE, drawable.bitmap.width)
            assertEquals(cover.name, SOURCE_SIZE, drawable.bitmap.height)
            assertEquals(cover.name, SOURCE_SIZE, drawable.intrinsicWidth)
            assertEquals(cover.name, SOURCE_SIZE, drawable.intrinsicHeight)
        }
        report("native 1080px bitmap and intrinsic size at density ${resources.displayMetrics.densityDpi}", covers.size)
    }

    @Test fun metropolisResourcesReplaceRetiredRanges() {
        for (variant in listOf("light", "dark")) {
            assertNotEquals(0, resources.getIdentifier("placeholder_metropolis_$variant", "drawable", "org.open2352.player"))
            assertEquals(0, resources.getIdentifier("placeholder_ranges_$variant", "drawable", "org.open2352.player"))
        }
    }

    @Test fun excludedPyramidResourcesAreAbsent() {
        for (theme in listOf("light", "dark")) {
            assertEquals(0, resources.getIdentifier("placeholder_pyramid_$theme", "drawable", "org.open2352.player"))
        }
    }

    // GraphicsShadowPicker.minApi=26: these are genuine native pixel assertions on 28/37 only.
    @Test @Config(sdk = [28, 37])
    fun nativePixelsCoverTheEntireArtboardWithOpaqueGrayscale() {
        for (cover in covers) {
            withRendered(cover) { bitmap ->
                val pixels = pixels(bitmap)
                for ((index, color) in pixels.withIndex()) {
                    if (Color.alpha(color) != 255 || Color.red(color) != Color.green(color) || Color.red(color) != Color.blue(color)) {
                        fail("${cover.name}: non-opaque/grayscale pixel at ${index % SIZE},${index / SIZE}: ${Integer.toHexString(color)}")
                    }
                }
                exportIfRequested(cover, bitmap)
            }
        }
        report("native opaque grayscale pixels across entire 256px artboard", covers.size)
    }

    // No equivalent pixel claim is made for the legacy API 21-24 graphics shadows.
    @Test @Config(sdk = [28, 37])
    fun nativeLightAndDarkCornersAndMeanBrightnessMatchTheirThemes() {
        val means = mutableMapOf<String, Double>()
        for (cover in covers) {
            withRendered(cover) { bitmap ->
                for ((x, y) in listOf(2 to 2, SIZE - 3 to 2, 2 to SIZE - 3, SIZE - 3 to SIZE - 3)) {
                    val brightness = Color.red(bitmap.getPixel(x, y)) / 255.0
                    if (cover.light) assertTrue("${cover.name} corner $x,$y brightness=$brightness", brightness > 0.6)
                    else {
                        // Metropolis' bottom-left foreground is intentionally #474747 (0.278), not background.
                        val ceiling = if (cover.design == "metropolis" && x == 2 && y == SIZE - 3) 0.30 else 0.25
                        assertTrue("${cover.name} corner $x,$y brightness=$brightness", brightness < ceiling)
                    }
                }
                val mean = pixels(bitmap).map { Color.red(it) / 255.0 }.average()
                if (cover.light) means[cover.design] = mean
                else assertTrue("${cover.design}: light must be clearly brighter than dark", means.getValue(cover.design) - mean > 0.5)
            }
        }
        report("native light/dark corners and paired mean brightness", covers.size)
    }

    // Deliberately do not clip to drawable bounds: out-of-artboard paths must not paint the margin.
    @Test @Config(sdk = [28, 37])
    fun nativeDrawingPreservesSentinelOutsideBoundsAndCanvasClip() {
        val bounds = Rect(19, 23, 19 + SIZE, 23 + SIZE)
        for (cover in covers) for (explicitClip in listOf(false, true)) {
            val bitmap = Bitmap.createBitmap(SIZE + 46, SIZE + 54, Bitmap.Config.ARGB_8888)
            try {
                bitmap.eraseColor(SENTINEL)
                val canvas = Canvas(bitmap)
                val painted = if (explicitClip) Rect(bounds.left + 31, bounds.top + 37, bounds.right - 29, bounds.bottom - 41) else bounds
                if (explicitClip) canvas.clipRect(painted)
                inflate(cover).apply { this.bounds = bounds }.draw(canvas)
                for ((index, color) in pixels(bitmap).withIndex()) {
                    val x = index % bitmap.width
                    val y = index / bitmap.width
                    if (!painted.contains(x, y)) {
                        if (color != SENTINEL) fail("${cover.name}: painted outside ${if (explicitClip) "Canvas clip" else "artboard bounds"} at $x,$y")
                    } else if (Color.alpha(color) != 255 || Color.red(color) != Color.green(color) || Color.red(color) != Color.blue(color)) {
                        fail("${cover.name}: missing grayscale art inside painted area at $x,$y")
                    }
                }
            } finally {
                bitmap.recycle()
            }
        }
        report("native artboard and Canvas clipping against sentinel margins", covers.size)
    }

    @Test @Config(sdk = [28, 37])
    fun nativeForegroundLandmarksAndInteriorSignaturesDistinguishEveryDesign() {
        val signatures = mutableMapOf<Boolean, MutableSet<List<Int>>>()
        for (cover in covers) {
            withRendered(cover) { bitmap ->
                val landmark = landmarks.getValue(cover.design)
                val expected = if (cover.light) landmark.light else landmark.dark
                val actual = Color.red(bitmap.getPixel(landmark.x / 2, landmark.y / 2))
                assertTrue("${cover.name}: foreground landmark expected $expected, got $actual", abs(expected - actual) <= 2)
                val signature = (16 until SIZE step 16).flatMap { y ->
                    (16 until SIZE step 16).map { x -> Color.red(bitmap.getPixel(x, y)) }
                }
                assertTrue("${cover.name}: foreground must not be a flat background", signature.max() - signature.min() >= 8)
                assertTrue("${cover.name}: duplicate foreground rendering", signatures.getOrPut(cover.light) { mutableSetOf() }.add(signature))
            }
        }
        assertEquals(9, signatures.getValue(true).size)
        assertEquals(9, signatures.getValue(false).size)
        report("native foreground landmarks and distinct interior signatures", covers.size)
    }

    @Test @Config(sdk = [28, 37])
    fun nativeGradientBackgroundsHaveTheExpectedVerticalRamp() {
        val gradientCovers = covers.filter { it.design in gradientDesigns }
        for (cover in gradientCovers) {
            withRendered(cover) { bitmap ->
                // These points are in unobscured sky for all three gradient designs.
                val upper = Color.red(bitmap.getPixel(8, 8))
                val lower = Color.red(bitmap.getPixel(8, 96))
                assertTrue("${cover.name}: expected visible descending gradient, $upper -> $lower", upper - lower >= 2)
                assertTrue("${cover.name}: upper gradient stop", abs(upper - if (cover.light) 244 else 30) <= 2)
                assertTrue("${cover.name}: lower gradient sample", abs(lower - if (cover.light) 238 else 27) <= 2)
            }
        }
        report("native vertical gradient samples", gradientCovers.size)
    }

    private fun inflate(cover: Cover): BitmapDrawable {
        val drawable = resources.getDrawable(cover.id, theme)
        assertTrue("${cover.name}: actual framework BitmapDrawable required, got ${drawable.javaClass.name}", drawable is BitmapDrawable)
        return drawable as BitmapDrawable
    }

    private fun withRendered(cover: Cover, check: (Bitmap) -> Unit) {
        val bitmap = Bitmap.createBitmap(SIZE, SIZE, Bitmap.Config.ARGB_8888)
        try {
            inflate(cover).apply { setBounds(0, 0, SIZE, SIZE) }.draw(Canvas(bitmap))
            check(bitmap)
        } finally {
            bitmap.recycle()
        }
    }

    private fun pixels(bitmap: Bitmap) = IntArray(bitmap.width * bitmap.height).also {
        bitmap.getPixels(it, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
    }

    private fun report(check: String, count: Int) {
        println("PlaceholderCoversResourceTest API ${Build.VERSION.SDK_INT}: $check; resources=$count")
    }

    private fun exportIfRequested(cover: Cover, bitmap: Bitmap) {
        // JAVA_TOOL_OPTIONS=-Dopen2352.placeholderPng=true reaches the test JVM without build config.
        if (System.getProperty("open2352.placeholderPng") != "true") return
        val directory = File("build/placeholder-android/api-${Build.VERSION.SDK_INT}")
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create $directory" }
        File(directory, "${cover.name}.png").outputStream().use {
            assertTrue(cover.name, bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }
    }

    private data class Cover(val design: String, val light: Boolean, val id: Int) {
        val name get() = "placeholder_${design}_${if (light) "light" else "dark"}"
    }

    private data class Landmark(val x: Int, val y: Int, val light: Int, val dark: Int)

    companion object {
        private const val SOURCE_SIZE = 1080
        private const val SIZE = 256
        private val SENTINEL = Color.MAGENTA
        private val gradientDesigns = setOf("peaks", "metropolis", "rising")
        private val landmarks = mapOf(
            "fan" to Landmark(256, 480, 194, 55),
            "mound" to Landmark(358, 480, 194, 55),
            "steps" to Landmark(60, 120, 249, 51),
            "tilt" to Landmark(184, 204, 194, 55),
            // Original SVG shadow at this point: source raster is ~190/53, not the old vector's 194/55.
            "veil" to Landmark(194, 180, 190, 53),
            "wave" to Landmark(256, 480, 194, 55),
            "peaks" to Landmark(300, 350, 253, 76),
            "metropolis" to Landmark(250, 310, 226, 28),
            "rising" to Landmark(256, 304, 207, 72)
        )
        private val covers = listOf(
            Triple("fan", R.drawable.placeholder_fan_light, R.drawable.placeholder_fan_dark),
            Triple("mound", R.drawable.placeholder_mound_light, R.drawable.placeholder_mound_dark),
            Triple("steps", R.drawable.placeholder_steps_light, R.drawable.placeholder_steps_dark),
            Triple("tilt", R.drawable.placeholder_tilt_light, R.drawable.placeholder_tilt_dark),
            Triple("veil", R.drawable.placeholder_veil_light, R.drawable.placeholder_veil_dark),
            Triple("wave", R.drawable.placeholder_wave_light, R.drawable.placeholder_wave_dark),
            Triple("peaks", R.drawable.placeholder_peaks_light, R.drawable.placeholder_peaks_dark),
            Triple("metropolis", R.drawable.placeholder_metropolis_light, R.drawable.placeholder_metropolis_dark),
            Triple("rising", R.drawable.placeholder_rising_light, R.drawable.placeholder_rising_dark)
        ).flatMap { (name, light, dark) -> listOf(Cover(name, true, light), Cover(name, false, dark)) }
    }
}
