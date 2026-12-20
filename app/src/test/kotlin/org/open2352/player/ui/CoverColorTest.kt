package org.open2352.player.ui

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.open2352.player.ui.appearance.AccentColors
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CoverColorTest {
    @Test fun resultPropertiesRemainWritable() {
        val result = CoverColor.Result()
        result.play = 0x112233
        result.ink = 0x445566
        assertEquals(0x112233, result.play)
        assertEquals(0x445566, result.ink)
    }
    @Test fun nullTransparentGrayAndExtremeLuminanceHaveNoColor() {
        assertNull(CoverColor.pick(null))
        assertNull(CoverColor.pick(solid(Color.TRANSPARENT)))
        assertNull(CoverColor.pick(solid(Color.rgb(128, 128, 128))))
        assertNull(CoverColor.pick(solid(Color.rgb(8, 0, 0))))
        assertNull(CoverColor.pick(solid(Color.rgb(250, 250, 250))))
    }
    @Test fun greenMintAndTealCoversKeepTheirHueJustLikeBlue() {
        for (color in listOf(Color.GREEN, 0xff50d2a7.toInt(), 0xff009688.toInt(), 0xff80cbc4.toInt(), Color.BLUE)) {
            val picked = CoverColor.pick(solid(color))
            assertNotNull(picked)
            assertEquals(hue(color), hue(picked!!.play), 1f)
        }
    }

    @Test fun greenAndRedCompeteByScoreWithoutChangingTheCover() {
        for (count in listOf(36 * 48, 12 * 48)) {
            val cover = split(count, Color.GREEN, Color.RED)
            val before = cover.copy(Bitmap.Config.ARGB_8888, false)
            val picked = CoverColor.pick(cover)
            assertNotNull(picked)
            assertEquals(if (count > 24 * 48) 120f else 0f, hue(picked!!.play), 1f)
            assertFalse(cover.isRecycled)
            assertTrue(cover.sameAs(before))
        }
    }

    @Test fun onePercentCountsBlackWhiteAndGrayButNotTransparentPixels() {
        for (background in listOf(Color.BLACK, Color.WHITE, Color.GRAY)) {
            assertNull(CoverColor.pick(split(1, Color.GREEN, background)))
            assertNull(CoverColor.pick(split(23, Color.BLUE, background)))
            assertNotNull(CoverColor.pick(split(24, Color.GREEN, background)))
        }
        assertNull(CoverColor.pick(split(7, Color.RED, Color.TRANSPARENT)))
        assertNotNull(CoverColor.pick(split(8, Color.RED, Color.TRANSPARENT)))
        assertNull(CoverColor.pick(solid(Color.argb(199, 255, 0, 0))))
        assertNotNull(CoverColor.pick(solid(Color.argb(200, 255, 0, 0))))
    }

    @Test fun weightedSaturationThresholdAppliesBeforeRanking() {
        val below = Color.rgb(149, 90, 90)
        assertNull(CoverColor.pick(solid(below)))
        // (max - min) / (max + min) is exactly 0.25 for both, even before 8-bit normalization.
        assertNotNull(CoverColor.pick(solid(Color.rgb(150, 90, 90))))
        assertNotNull(CoverColor.pick(solid(Color.rgb(120, 72, 72))))
        val title = CoverColor.pick(split(24, Color.BLUE, below))
        assertNotNull(title)
        assertEquals(240f, hue(title!!.play), 1f)
    }

    @Test fun mixedBucketAcceptsExactlyQuarterSaturationInEitherOrder() {
        val low = Color.rgb(121, 79, 79)
        val high = Color.rgb(128, 72, 72)
        fun pick(lowCount: Int, reverse: Boolean): CoverColor.Result? {
            val pixels = IntArray(48 * 48) { Color.GRAY }
            for (i in 0 until 24) {
                pixels[if (reverse) 23 - i else i] = if (i < lowCount) low else high
            }
            return CoverColor.pick(Bitmap.createBitmap(pixels, 48, 48, Bitmap.Config.ARGB_8888))
        }
        for (reverse in listOf(false, true)) {
            assertNull(pick(13, reverse))
            assertNotNull(pick(11, reverse))
            // Equal counts: (0.21² + 0.28²) / (0.21 + 0.28) = 0.25 exactly.
            assertNotNull("12 of each, reverse=$reverse", pick(12, reverse))
        }
    }

    private fun hue(color: Int): Float = FloatArray(3).also { Color.colorToHSV(color, it) }[0]

    private fun split(count: Int, foreground: Int, background: Int): Bitmap = Bitmap.createBitmap(
        IntArray(48 * 48) { if (it < count) foreground else background }, 48, 48, Bitmap.Config.ARGB_8888
    )
    @Test fun pureRedUsesTheFirstBucketAndExactPlayAndInk() {
        val cover = solid(Color.RED)
        val result = CoverColor.pick(cover)
        assertNotNull(result)
        assertEquals(0xFFE25A5A.toInt(), result!!.play)
        assertEquals(0xFF1C0D06.toInt(), result.ink)
        assertFalse(cover.isRecycled)
    }
    @Test fun inkUsesTheActualSrgbColorsRatherThanEstimatedLuminance() {
        val picked = checkNotNull(CoverColor.pick(solid(Color.rgb(128, 0, 255))))
        assertEquals(0xff1c0d06.toInt(), picked.ink)
    }

    @Test fun contrastChecksFinalRgbWithoutRoundingTextOrTrackRatios() {
        val cover = solid(Color.BLUE)
        val original = checkNotNull(CoverColor.pick(cover)).play
        // Against #5A5AE2: 4.500053 / 4.499929 for text, 3.000005 / 2.999943 for the track.
        val goodText = Color.rgb(232, 238, 245)
        val badText = Color.rgb(231, 239, 238)
        val goodTrack = Color.rgb(198, 195, 194)
        val badTrack = Color.rgb(188, 198, 193)
        fun pick(card: Int, track: Int) = CoverColor.Palette(true, Color.WHITE, card, Color.WHITE,
            track, Color.BLACK).colorsFor(cover).accent
        assertEquals(original, pick(goodText, goodTrack))
        for (corrected in listOf(pick(badText, goodTrack), pick(goodText, badTrack))) {
            assertNotEquals(original, corrected)
            assertEquals(240f, hue(corrected), 1f)
            assertTrue(Color.luminance(corrected) < Color.luminance(original))
        }
    }

    @Test fun closestPassingRgbStaysNearTheOriginalOrUsesTheFullPermittedRange() {
        val light = CoverColor.Palette(true, 0xfff5f7fa.toInt(), Color.WHITE, Color.WHITE, Color.WHITE, Color.BLACK)
        assertEquals(Color.rgb(23, 131, 23), light.colorsFor(solid(Color.GREEN)).accent)
        assertEquals(Color.rgb(117, 117, 21), light.colorsFor(solid(Color.YELLOW)).accent)
        val dark = CoverColor.Palette(false, Color.BLACK, Color.BLACK, 0xff424242.toInt(), Color.BLACK, Color.WHITE)
        assertEquals(Color.rgb(167, 167, 239), dark.colorsFor(solid(Color.BLUE)).accent)
    }

    @Test fun inkContrastCanBeStricterThanTheScreenAndTrack() {
        val light = CoverColor.Palette(true, Color.WHITE, Color.WHITE, Color.WHITE, Color.WHITE, Color.BLACK)
        val dark = CoverColor.Palette(false, Color.BLACK, Color.BLACK, Color.BLACK, Color.BLACK, Color.WHITE)
        assertEquals(AccentColors(Color.rgb(23, 132, 23), 0xfff8f7f4.toInt()), light.colorsFor(solid(Color.GREEN)))
        assertEquals(AccentColors(Color.rgb(110, 110, 229), 0xff1c0d06.toInt()), dark.colorsFor(solid(Color.BLUE)))
    }

    @Test fun lightPaletteRetriesTheNextRankedHueAndFallsBackIfAllAreTooBright() {
        // At L=0.27 green and yellow still fail on this card. Red can be corrected.
        val palette = CoverColor.Palette(true, Color.WHITE, 0xffdbdbdb.toInt(), Color.WHITE, Color.WHITE, Color.BLACK)
        val red = palette.colorsFor(solid(Color.RED))
        assertEquals(Color.rgb(187, 33, 33), red.accent)
        assertEquals(red, palette.colorsFor(split(36 * 48, Color.GREEN, Color.RED)))
        assertEquals(AccentColors(Color.BLACK, 0xfff8f7f4.toInt()),
            palette.colorsFor(split(36 * 48, Color.GREEN, Color.YELLOW)))
    }

    @Test fun darkPaletteStopsAtUpperBoundAndChoosesInkFromTheActualFallback() {
        val palette = CoverColor.Palette(false, Color.BLACK, Color.BLACK, 0xff484848.toInt(), Color.BLACK, Color.WHITE)
        assertEquals(Color.rgb(239, 162, 162), palette.colorsFor(split(36 * 48, Color.BLUE, Color.RED)).accent)
        assertEquals(AccentColors(Color.WHITE, 0xff1c0d06.toInt()), palette.colorsFor(solid(Color.BLUE)))
        val custom = CoverColor.Palette(false, Color.BLACK, Color.BLACK, Color.BLACK, Color.BLACK, Color.BLACK)
        assertEquals(AccentColors(Color.BLACK, 0xfff8f7f4.toInt()), custom.colorsFor(null))
    }

    @Test fun lowSaturationJustInsideTheUsableRangeKeepsAColor() {
        val muted = solid(Color.rgb(180, 120, 120))
        val result = CoverColor.pick(muted)
        assertNotNull(result)
        assertEquals(0xFFCB7272.toInt(), result!!.play)
        assertEquals(0xFF1C0D06.toInt(), result.ink)
        assertFalse(muted.isRecycled)
    }
    @Test fun equalBucketScoresKeepTheEarlierHue() {
        val split = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        for (y in 0 until 48) for (x in 0 until 48) split.setPixel(x, y, if (x < 24) Color.RED else Color.rgb(0, 255, 0))
        val result = CoverColor.pick(split)
        val red = CoverColor.pick(solid(Color.RED))
        assertNotNull(result); assertNotNull(red)
        assertEquals(red!!.play, result!!.play)
        assertEquals(red.ink, result.ink)
        assertFalse(split.isRecycled)
    }
    private fun solid(color: Int): Bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).also { it.eraseColor(color) }
}
