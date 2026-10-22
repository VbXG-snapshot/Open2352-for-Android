package org.open2352.player.meta

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class CoverImageTest {
    @Test fun nullAndInvalidInputsThrowIoExceptionRatherThanNullPointer() {
        expectIo("Image is unavailable") { CoverImage.read(null) }
        expectIo("Invalid image size") { CoverImage.decode(null) }
        expectIo("Invalid image size") { CoverImage.decode(ByteArray(0)) }
        expectIo("Unsupported image") { CoverImage.decode(byteArrayOf(1, 2, 3, 4)) }
    }

    @Test fun readAcceptsTheExactLimitAndRejectsOneExtraByte() {
        val exact = WatchStream(MAX_INPUT_BYTES.toLong())
        try {
            CoverImage.read(exact)
            fail("non-image bytes at the limit must fail decoding")
        } catch (expected: IOException) {
            assertEquals("Unsupported image", expected.message)
        }
        assertFalse(exact.closed)
        val over = WatchStream(MAX_INPUT_BYTES + 1L)
        try {
            CoverImage.read(over)
            fail("input over 32 MiB must be rejected")
        } catch (expected: IOException) {
            assertEquals("Image exceeds 32 MiB", expected.message)
        }
        assertFalse(over.closed)
    }

    @Test fun readDoesNotCloseTheCallerStreamOnSuccess() {
        val input = WatchStream(png(solid(Color.RED)))
        val image = CoverImage.read(input)
        assertFalse(input.closed)
        assertTrue(image.jpeg.isNotEmpty())
        assertEquals(image.width, decoded(image).width)
        assertEquals(image.height, decoded(image).height)
    }

    @Test fun transparentPixelsAreCompositedOntoWhite() {
        val source = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.TRANSPARENT)
        source.setPixel(0, 0, Color.argb(0, 255, 0, 0))
        val image = CoverImage.decode(png(source))
        val output = decoded(image)
        val pixel = output.getPixel(0, 0)
        assertTrue(Color.red(pixel) >= 245)
        assertTrue(Color.green(pixel) >= 245)
        assertTrue(Color.blue(pixel) >= 245)
        assertEquals(4, image.width)
        assertEquals(4, image.height)
    }

    @Test fun largeImageIsSampledToTheSixteenHundredEdge() {
        val source = Bitmap.createBitmap(3200, 100, Bitmap.Config.ARGB_8888)
        source.eraseColor(Color.BLUE)
        val image = CoverImage.decode(png(source))
        assertEquals(1600, image.width)
        assertEquals(50, image.height)
        val output = decoded(image)
        assertEquals(1600, output.width)
        assertEquals(50, output.height)
        val pixel = output.getPixel(10, 10)
        assertTrue(Color.blue(pixel) > Color.red(pixel))
        assertTrue(Color.blue(pixel) > Color.green(pixel))
    }

    private fun expectIo(message: String, action: ThrowingRead) {
        try {
            action.run()
            fail("expected IOException: $message")
        } catch (npe: NullPointerException) {
            fail("null input must throw IOException, not NullPointerException")
        } catch (expected: IOException) {
            assertEquals(message, expected.message)
        }
    }
    private fun solid(color: Int): Bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).also { it.eraseColor(color) }
    private fun png(bitmap: Bitmap): ByteArray {
        val out = ByteArrayOutputStream()
        if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)) throw AssertionError("PNG compression failed")
        return out.toByteArray()
    }
    private fun decoded(image: CoverImage): Bitmap = BitmapFactory.decodeByteArray(image.jpeg, 0, image.jpeg.size)
        ?: throw AssertionError("JPEG output did not decode")

    private fun interface ThrowingRead { @Throws(IOException::class) fun run() }
    private class WatchStream : InputStream {
        private val delegate: ByteArrayInputStream?
        private var remaining: Long
        private val counted: Boolean
        var closed = false
        constructor(bytes: ByteArray) { delegate = ByteArrayInputStream(bytes); counted = false; remaining = 0 }
        constructor(size: Long) { delegate = null; counted = true; remaining = size }
        override fun read(): Int {
            if (!counted) return delegate!!.read()
            if (remaining == 0L) return -1
            remaining--
            return 0
        }
        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (!counted) return delegate!!.read(buffer, offset, length)
            if (remaining == 0L) return -1
            val count = minOf(length.toLong(), remaining).toInt()
            remaining -= count
            return count
        }
        override fun close() { closed = true; delegate?.close() }
    }
    companion object { private const val MAX_INPUT_BYTES = 32 * 1024 * 1024 }
}
