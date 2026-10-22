package org.open2352.player.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.ui.editor.CoverImporter
import org.robolectric.*
import org.robolectric.annotation.*
import java.io.*
import java.util.concurrent.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class CoverImporterTest {
    // Returning raw PNG bytes, losing identity or leaking streams must fail.
    @Test fun successConvertsPngToJpegAndClosesBeforeDelivery() {
        val bytes = ByteArrayOutputStream()
        Bitmap.createBitmap(2, 3, Bitmap.Config.ARGB_8888)
            .compress(Bitmap.CompressFormat.PNG, 100, bytes)
        val png = bytes.toByteArray()
        assertEquals(0x89, png[0].toInt() and 0xff)
        val closed = CountDownLatch(1)
        val stream = closingStream(png, closed)
        runImport({ stream }, closed) { jpeg ->
            assertNotNull(jpeg)
            assertFalse(png.contentEquals(jpeg))
            assertEquals(0xff, jpeg!![0].toInt() and 0xff)
            assertEquals(0xd8, jpeg[1].toInt() and 0xff)
            assertEquals(0xff, jpeg[jpeg.size - 2].toInt() and 0xff)
            assertEquals(0xd9, jpeg.last().toInt() and 0xff)
            val bitmap = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
            assertEquals(2, bitmap.width)
            assertEquals(3, bitmap.height)
        }
    }

    @Test fun invalidImageClosesStreamAndDeliversNull() {
        val closed = CountDownLatch(1)
        val stream = closingStream(byteArrayOf(1, 2), closed)
        runImport({ stream }, closed) { assertNull(it) }
    }

    @Test fun readFailureClosesStreamAndDeliversNull() {
        val closed = CountDownLatch(1)
        val stream = object : InputStream() {
            override fun read(): Int = throw IOException("read denied")
            override fun close() {
                closed.countDown()
            }
        }
        runImport({ stream }, closed) { assertNull(it) }
    }

    @Test fun nullStreamDeliversNull() {
        runImport({ null }) { assertNull(it) }
    }

    @Test fun openerSecurityExceptionDeliversNull() {
        runImport({ throw SecurityException("provider denied read") }) { assertNull(it) }
    }

    @Test fun openerRuntimeExceptionDeliversNull() {
        runImport({ throw IllegalStateException("provider failed") }) { assertNull(it) }
    }

    @Test fun closeFailureRetainsAlreadyDecodedJpegAsBeforeExtraction() {
        val bytes = ByteArrayOutputStream()
        Bitmap.createBitmap(2, 3, Bitmap.Config.ARGB_8888)
            .compress(Bitmap.CompressFormat.PNG, 100, bytes)
        val closed = CountDownLatch(1)
        val stream = object : ByteArrayInputStream(bytes.toByteArray()) {
            override fun close() {
                closed.countDown()
                throw IOException("close failed")
            }
        }
        runImport({ stream }, closed) { jpeg ->
            assertNotNull(jpeg)
            assertEquals(0xd8, jpeg!![1].toInt() and 0xff)
        }
    }

    private fun closingStream(bytes: ByteArray, closed: CountDownLatch) =
        object : ByteArrayInputStream(bytes) {
            override fun close() {
                super.close()
                closed.countDown()
            }
        }

    private fun runImport(
        open: () -> InputStream?,
        closed: CountDownLatch? = null,
        assertion: (ByteArray?) -> Unit
    ) {
        val identity = MainActivityFixture.disc()
        var delivered = false
        val worker = CoverImporter(open, Handler(Looper.getMainLooper()))
            .import(17, identity) { session, toc, jpeg ->
                assertEquals(17, session)
                assertSame(identity, toc)
                if (closed != null) assertEquals(0L, closed.count)
                assertion(jpeg)
                delivered = true
            }
        worker.join(5000)
        assertFalse(worker.isAlive)
        if (closed != null) assertTrue(closed.await(5, TimeUnit.SECONDS))
        assertFalse(delivered)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(delivered)
    }
}
