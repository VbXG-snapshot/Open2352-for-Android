package org.open2352.player.rip

import org.junit.Test
import org.junit.Assert.*
import java.io.File
import java.security.MessageDigest
import java.util.Properties

/** Test-only export boundary: never invokes Python or updates golden expectations. */
class WriterFixtureExportTest {
    @Test fun exportFixturesWhenRequested() {
        val destination = System.getProperty("open2352.writerFixtures") ?: return
        val directory = File(destination)
        assertTrue("Export requires a new, unique directory", directory.mkdir())
        export(directory)
        assertEquals(41, directory.list()!!.size)
    }
    companion object {
        @JvmField val COVER = hex("ffd8ffe000044142ffd9")
        @JvmField val SMALL_PCM = hex("0102030405060708")
        @JvmStatic fun export(directory: File) {
            for (cover in booleanArrayOf(false, true)) for (empty in booleanArrayOf(false, true)) {
                val name = "cover-$cover-empty-$empty"
                val pcm = if (empty) ByteArray(0) else SMALL_PCM
                wav(File(directory, "$name.wav"), pcm, cover, true)
                flac(File(directory, "$name.flac"), pcm, 5, cover, true)
            }
            for (pattern in arrayOf("silence", "ramp", "extremes")) {
                for (level in -1..8) flac(File(directory, "$pattern-level-$level.flac"), pcm(pattern, 4115, 3), level, true, true)
                flac(File(directory, "$pattern-block.flac"), pcm(pattern, 4096, 0), 5, false, false)
            }
        }
        @JvmStatic fun pcm(pattern: String, frames: Int, trailing: Int): ByteArray {
            val data = ByteArray(frames * 4 + trailing)
            for (frame in 0 until frames) {
                val left = when (pattern) { "silence" -> 0; "ramp" -> frame - 2048; else -> if (frame % 2 == 0) -32768 else 32767 }
                val right = when (pattern) { "silence" -> 0; "ramp" -> 2048 - frame; else -> if (frame % 2 == 0) 32767 else -32768 }
                data[4 * frame] = left.toByte(); data[4 * frame + 1] = (left ushr 8).toByte()
                data[4 * frame + 2] = right.toByte(); data[4 * frame + 3] = (right ushr 8).toByte()
            }
            for (i in frames * 4 until data.size) data[i] = 0xa5.toByte()
            return data
        }
        @JvmStatic fun wav(file: File, pcm: ByteArray, cover: Boolean, metadata: Boolean) {
            val writer = WavWriter(file, if (metadata) "Title" else null, if (metadata) "Artist" else null, if (metadata) "Album" else null, if (metadata) 1 else 0)
            if (cover) writer.setCover(COVER, 2, 3)
            writer.write(pcm, 0, minOf(3, pcm.size)); writer.write(pcm, minOf(3, pcm.size), maxOf(0, pcm.size - 3))
            writer.close(); writer.close()
        }
        @JvmStatic fun flac(file: File, pcm: ByteArray, level: Int, cover: Boolean, metadata: Boolean) {
            val writer = FlacWriter(file, if (metadata) "Title" else null, if (metadata) "Artist" else null, if (metadata) "Album" else null, if (metadata) 1 else 0)
            writer.setCompressLevel(level); writer.setTotalSamples(999999)
            if (metadata) writer.setExtra("2026", "Jazz", "Café 音")
            if (cover) writer.setCover(COVER, 2, 3)
            var offset = 0
            for (size in intArrayOf(1, 2, 16380, 7)) { val count = minOf(size, pcm.size - offset); writer.write(pcm, offset, count); offset += count }
            writer.write(pcm, offset, pcm.size - offset); writer.close(); writer.close()
        }
        @JvmStatic fun assertGolden(name: String, actual: ByteArray) {
            val expected = Properties()
            WriterFixtureExportTest::class.java.getResourceAsStream("/rip/writer-sha256.properties").use { input ->
                assertNotNull("Immutable baseline writer hashes must be present", input); expected.load(input)
            }
            assertNotNull("Missing golden: $name", expected.getProperty(name))
            assertEquals(name, expected.getProperty(name), hex(MessageDigest.getInstance("SHA-256").digest(actual)))
        }
        @JvmStatic fun hex(data: ByteArray): String = data.joinToString("") { "%02x".format(it.toInt() and 255) }
        @JvmStatic fun hex(text: String): ByteArray = ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}
