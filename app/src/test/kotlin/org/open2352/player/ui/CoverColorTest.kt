package org.open2352.player.ui

import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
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
    @Test fun greenMintAndTealCoversUseNeutralPlayFallbackButKeepBlue() {
        for (color in listOf(Color.GREEN, 0xff50d2a7.toInt(), 0xff009688.toInt(), 0xff80cbc4.toInt())) {
            assertNull(CoverColor.pick(solid(color)))
        }
        assertNotNull(CoverColor.pick(solid(Color.BLUE)))
    }
    @Test fun pureRedUsesTheFirstBucketAndExactPlayAndInk() {
        val cover = solid(Color.RED)
        val result = CoverColor.pick(cover)
        assertNotNull(result)
        assertEquals(0xFFE25A5A.toInt(), result!!.play)
        assertEquals(0xFF1C0D06.toInt(), result.ink)
        assertFalse(cover.isRecycled)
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
