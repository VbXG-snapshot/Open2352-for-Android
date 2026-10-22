package org.open2352.player.meta

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream

/** Bounded image import shared by the picker and rip export. Output is always RGB JPEG. */
class CoverImage private constructor(
    @JvmField val jpeg: ByteArray,
    @JvmField val width: Int,
    @JvmField val height: Int
) {
    companion object {
        private const val MAX_INPUT_BYTES = 32 * 1024 * 1024
        private const val MAX_EDGE = 1600

        @JvmStatic
        @Throws(IOException::class)
        fun read(input: InputStream?): CoverImage {
            if (input == null) {
                throw IOException("Image is unavailable")
            }
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val count = input.read(buffer)
                if (count == -1) {
                    break
                }
                if (bytes.size() + count > MAX_INPUT_BYTES) {
                    throw IOException("Image exceeds 32 MiB")
                }
                bytes.write(buffer, 0, count)
            }
            return decode(bytes.toByteArray())
        }

        @JvmStatic
        @Throws(IOException::class)
        fun decode(bytes: ByteArray?): CoverImage {
            if (bytes == null || bytes.isEmpty() || bytes.size > MAX_INPUT_BYTES) {
                throw IOException("Invalid image size")
            }
            val bounds = BitmapFactory.Options()
            bounds.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                throw IOException("Unsupported image")
            }
            val options = BitmapFactory.Options()
            options.inSampleSize = 1
            while (Math.max(bounds.outWidth, bounds.outHeight) / options.inSampleSize > MAX_EDGE) {
                options.inSampleSize *= 2
            }
            options.inPreferredConfig = Bitmap.Config.ARGB_8888
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                ?: throw IOException("Cannot decode image")
            var rgb: Bitmap? = null
            try {
                rgb = Bitmap.createBitmap(decoded.width, decoded.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(rgb)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(decoded, 0f, 0f, null)
                val out = ByteArrayOutputStream()
                if (!rgb.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
                    throw IOException("Cannot encode JPEG")
                }
                return CoverImage(out.toByteArray(), rgb.width, rgb.height)
            } finally {
                decoded.recycle()
                rgb?.recycle()
            }
        }
    }
}
