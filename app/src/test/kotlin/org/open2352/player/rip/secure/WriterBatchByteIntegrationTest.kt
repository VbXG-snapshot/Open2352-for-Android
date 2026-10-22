package org.open2352.player.rip.secure

import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.open2352.player.rip.WavWriter
import org.open2352.player.rip.FlacWriter
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Independent real-encoder byte comparison; never rewrites protected goldens. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class WriterBatchByteIntegrationTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun wavNativeCallbackFragmentsMatchLegacySixteenSectorBytes() = compare(false)
    @Test fun flacNativeCallbackFragmentsMatchLegacySixteenSectorBytes() = compare(true)
    private fun compare(flac: Boolean) {
        val pcm = ByteArray(35 * 2352) { i -> ((i * 37) xor (i ushr 9)).toByte() }
        val legacy = temporary.newFile("legacy")
        val native = temporary.newFile("native")
        fun encode(file: File, fragmented: Boolean) {
            val writer: java.io.Closeable
            val write: (ByteArray) -> Unit
            if (flac) {
                val encoder = FlacWriter(file, "track", "artist", "album", 1)
                encoder.setTotalSamples(35 * 588L)
                encoder.setCompressLevel(5)
                writer = encoder
                write = encoder::write
            } else {
                val encoder = WavWriter(file, "track", "artist", "album", 1)
                writer = encoder
                write = encoder::write
            }
            writer.use {
                if (fragmented) {
                    val batches = WriterPcmBatches(100, 135, write)
                    var sector = 0
                    for (count in intArrayOf(1, 4, 7, 1, 16, 6)) {
                        batches.append(100 + sector, pcm.copyOfRange(sector * 2352, (sector + count) * 2352))
                        sector += count
                    }
                    batches.finish()
                } else {
                    write(pcm.copyOfRange(0, 16 * 2352))
                    write(pcm.copyOfRange(16 * 2352, 32 * 2352))
                    write(pcm.copyOfRange(32 * 2352, 35 * 2352))
                }
            }
        }
        encode(legacy, false)
        encode(native, true)
        assertTrue(legacy.length() > 0)
        assertArrayEquals(legacy.readBytes(), native.readBytes())
    }
}
