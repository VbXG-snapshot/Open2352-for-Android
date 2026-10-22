package org.open2352.player.rip

import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import org.open2352.player.rip.WriterFixtureExportTest.Companion.COVER
import org.open2352.player.rip.WriterFixtureExportTest.Companion.SMALL_PCM
import org.open2352.player.rip.WriterFixtureExportTest.Companion.hex
import org.open2352.player.rip.WriterFixtureExportTest.Companion.pcm
import org.open2352.player.rip.WriterFixtureExportTest.Companion.flac
import org.open2352.player.rip.WriterFixtureExportTest.Companion.assertGolden

class FlacWriterTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun allLevelsPreservePcmAcrossBlockSplitAndIncompleteTail() {
        for (pattern in arrayOf("silence", "ramp", "extremes")) {
            val pcm = pcm(pattern, 4115, 3)
            for (level in -1..8) {
                val file = temporary.newFile(); flac(file, pcm, level, true, true)
                val data = Files.readAllBytes(file.toPath()); assertGolden("$pattern-level-$level.flac", data)
                inspect(data, pcm.copyOf(4115 * 4), intArrayOf(4096, 19))
                val single = temporary.newFile(); val writer = FlacWriter(single, "Title", "Artist", "Album", 1)
                writer.setCompressLevel(level); writer.setCover(COVER, 2, 3); writer.setExtra("2026", "Jazz", "Café 音"); writer.write(pcm); writer.close()
                assertArrayEquals("split writes must not alter output", data, Files.readAllBytes(single.toPath()))
            }
        }
    }
    @Test fun exact4096FrameBlockHasNoSpuriousTail() {
        for (pattern in arrayOf("silence", "ramp", "extremes")) {
            val file = temporary.newFile(); val pcm = pcm(pattern, 4096, 0); flac(file, pcm, 5, false, false)
            val data = Files.readAllBytes(file.toPath()); assertGolden("$pattern-block.flac", data); inspect(data, pcm, intArrayOf(4096))
        }
    }
    @Test fun coverAndEmptyAudioMatrixMatchesOriginalBytes() {
        for (cover in booleanArrayOf(false, true)) for (empty in booleanArrayOf(false, true)) {
            val file = temporary.newFile(); val pcm = if (empty) ByteArray(0) else SMALL_PCM
            flac(file, pcm, 5, cover, true); val data = Files.readAllBytes(file.toPath()); assertGolden("cover-$cover-empty-$empty.flac", data)
            inspect(data, pcm, if (empty) IntArray(0) else intArrayOf(2)); assertEquals(if (cover) 3 else 2, metadataCount(data))
            val metadata = String(data, 42, audioOffset(data) - 42, Charsets.UTF_8)
            assertTrue(metadata.contains("TITLE=Title")); assertTrue(metadata.contains("COMMENT=Café 音"))
            if (cover) {
                var position = 42; position += 4 + integer(data, position + 1, 3); assertEquals(0x86, data[position].toInt() and 255)
                val expected = hex("000000030000000a696d6167652f6a70656700000000000000020000000300000018000000000000000affd8ffe000044142ffd9")
                assertArrayEquals(expected, data.copyOfRange(position + 4, audioOffset(data)))
            }
        }
    }
    @Test fun nullAndEmptyMetadataOmitEntriesAndNullCover() {
        val file = temporary.newFile(); val writer = FlacWriter(file, null, "", null, 0)
        writer.setExtra(null, "", null); writer.setCover(null, 2, 3); writer.close(); val data = Files.readAllBytes(file.toPath())
        assertEquals(2, metadataCount(data)); assertEquals(62, data.size)
        assertArrayEquals(hex("080000004f70656e3233353200000000"), data.copyOfRange(46, 62)); inspect(data, ByteArray(0), IntArray(0))
    }
    @Test fun closeIsIdempotentRejectsWritesAndAbortDeletesFile() {
        var file = temporary.newFile(); var writer = FlacWriter(file, null, null, null, 0)
        writer.write(SMALL_PCM); writer.close(); val data = Files.readAllBytes(file.toPath()); writer.close(); assertArrayEquals(data, Files.readAllBytes(file.toPath()))
        try { writer.write(ByteArray(4)); fail("closed write must throw") } catch (_: IOException) { }
        writer.abort(); writer.abort(); assertFalse(file.exists()); writer.close()
        file = temporary.newFile(); writer = FlacWriter(file, null, null, null, 0); writer.write(ByteArray(3)); writer.abort(); assertFalse(file.exists()); writer.close()
    }
    @Test fun coverCannotChangeAfterFirstFrame() {
        val writer = FlacWriter(temporary.newFile(), null, null, null, 0)
        try {
            writer.write(ByteArray(16384)); try { writer.setCover(COVER, 2, 3); fail("metadata is already emitted") } catch (_: IllegalStateException) { }
        } finally { writer.abort() }
    }
    @Test fun closedSliceWriteChecksClosedBeforeDereferencingNull() {
        val writer = FlacWriter(temporary.newFile(), null, null, null, 0); writer.close()
        val error = assertThrows(IOException::class.java) { writer.write(null, 0, 0) }; assertEquals("FlacWriter 已关闭", error.message)
        assertThrows(IOException::class.java) { writer.write(null, -1, -1) }
        // Removed only write(null) on the genuinely non-null one-argument overload.
    }
    @Test fun openSliceWriteStillDereferencesNullEvenForZeroLength() {
        val writer = FlacWriter(temporary.newFile(), null, null, null, 0)
        try {
            assertThrows(NullPointerException::class.java) { writer.write(null, 0, 0) }; assertThrows(NullPointerException::class.java) { writer.write(null, 0, -1) }
            writer.write(SMALL_PCM); writer.close()
        } finally { writer.abort() }
    }
    @Test fun md5NullZeroLengthIsNoopWhenNoBytesAreBuffered() {
        val md5 = FlacWriter.Md5(); md5.update(null, 0, 0); md5.update(null, -1, 0)
        assertArrayEquals(hex("d41d8cd98f00b204e9800998ecf8427e"), md5.digest())
    }
    @Test fun md5NullNegativeLengthChangesTotalLengthWithoutDereferencing() {
        val md5 = FlacWriter.Md5(); md5.update(null, 0, -1)
        val totalLen = FlacWriter.Md5::class.java.getDeclaredField("totalLen"); totalLen.isAccessible = true; assertEquals(-1L, totalLen.getLong(md5))
    }
    @Test fun md5NullBufferedZeroLengthAndPositiveLengthsStillDereference() {
        for (length in intArrayOf(1, 64)) {
            val md5 = FlacWriter.Md5(); assertThrows(NullPointerException::class.java) { md5.update(null, 0, length) }
            val totalLen = FlacWriter.Md5::class.java.getDeclaredField("totalLen"); totalLen.isAccessible = true; assertEquals(length.toLong(), totalLen.getLong(md5))
        }
        val buffered = FlacWriter.Md5(); buffered.update(byteArrayOf(1), 0, 1)
        assertThrows(NullPointerException::class.java) { buffered.update(null, 0, 0) }; assertThrows(NullPointerException::class.java) { buffered.update(null, 0, -1) }
        val totalLen = FlacWriter.Md5::class.java.getDeclaredField("totalLen"); totalLen.isAccessible = true; assertEquals(0L, totalLen.getLong(buffered))
    }
    // crc helpers have a private companion but retain public static JVM entries.
    private fun crc(name: String, data: ByteArray?, off: Int, len: Int): Int {
        val method = FlacWriter::class.java.getDeclaredMethod(name, ByteArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        method.isAccessible = true
        try { return method.invoke(null, data, off, len) as Int } catch (e: java.lang.reflect.InvocationTargetException) { throw e.cause!! }
    }
    @Test fun crc8NullNonpositiveRangesDoNotDereference() {
        for (length in intArrayOf(0, -1)) assertEquals(0, crc("crc8", null, 0, length))
        assertThrows(NullPointerException::class.java) { crc("crc8", null, 0, 1) }
    }
    @Test fun crc16NullNonpositiveRangesDoNotDereference() {
        for (length in intArrayOf(0, -1)) assertEquals(0, crc("crc16", null, 0, length))
        assertThrows(NullPointerException::class.java) { crc("crc16", null, 0, 1) }
    }
    companion object {
        fun integer(data: ByteArray, offset: Int, size: Int): Int { var value = 0; for (i in 0 until size) value = (value shl 8) or (data[offset + i].toInt() and 255); return value }
        fun metadataCount(data: ByteArray): Int {
            var position = 4; var count = 0
            do { count++; val header = data[position].toInt() and 255; position += 4 + integer(data, position + 1, 3); if ((header and 128) != 0) return count } while (position < data.size)
            throw AssertionError("missing last metadata flag")
        }
        fun audioOffset(data: ByteArray): Int {
            var position = 4
            while (true) { val header = data[position].toInt() and 255; position += 4 + integer(data, position + 1, 3); if ((header and 128) != 0) return position }
        }
        /** Independent Rice/verbatim reader; CRC polynomial division is independent of the writer. */
        fun inspect(data: ByteArray, expectedPcm: ByteArray, expectedBlocks: IntArray) {
            assertEquals("fLaC", String(data, 0, 4, Charsets.US_ASCII)); assertEquals(0, data[4].toInt()); assertEquals(34, integer(data, 5, 3))
            var packed = 0L; for (i in 18 until 26) packed = (packed shl 8) or (data[i].toLong() and 255)
            assertEquals(44100L, packed ushr 44); assertEquals(1L, (packed ushr 41) and 7); assertEquals(15L, (packed ushr 36) and 31)
            assertEquals((expectedPcm.size / 4).toLong(), packed and 0xfffffffffL)
            assertArrayEquals(MessageDigest.getInstance("MD5").digest(expectedPcm), data.copyOfRange(26, 42))
            var position = audioOffset(data); var frames = 0; var samples = 0; var minFrame = Int.MAX_VALUE; var maxFrame = 0
            while (position < data.size) {
                val start = position; assertEquals(0xfff97918.toInt(), integer(data, position, 4)); position += 4
                val first = data[position++].toInt() and 255; var following = 0; var sampleNumber: Long
                if (first < 128) sampleNumber = first.toLong() else {
                    var mask = 128; while ((first and mask) != 0) { following++; mask = mask shr 1 }
                    sampleNumber = (first and (mask - 1)).toLong(); following--
                    for (i in 0 until following) { val next = data[position++].toInt() and 255; assertEquals(128, next and 192); sampleNumber = (sampleNumber shl 6) or (next and 63).toLong() }
                }
                assertEquals(samples.toLong(), sampleNumber); val block = integer(data, position, 2) + 1; position += 2
                assertTrue(frames < expectedBlocks.size); assertEquals(expectedBlocks[frames], block)
                assertEquals(0, remainder(data, start, position + 1, 8, 0x107)); position++
                val bits = Bits(data, position * 8); val channels = Array(2) { decodeSubframe(bits, block) }
                while (bits.position % 8 != 0) assertEquals(0, bits.read(1))
                position = bits.position / 8 + 2; assertTrue(position <= data.size); assertEquals(0, remainder(data, start, position, 16, 0x18005))
                for (frame in 0 until block) for (channel in 0 until 2) {
                    val offset = (samples + frame) * 4 + channel * 2
                    val expected = ((expectedPcm[offset].toInt() and 255) or (expectedPcm[offset + 1].toInt() shl 8)).toShort().toInt()
                    assertEquals("decoded sample ${samples + frame} channel $channel", expected, channels[channel][frame])
                }
                minFrame = minOf(minFrame, position - start); maxFrame = maxOf(maxFrame, position - start); samples += block; frames++
            }
            assertEquals(data.size, position); assertEquals(expectedBlocks.size, frames); assertEquals(expectedPcm.size / 4, samples)
            assertEquals(if (frames == 0) 0 else minFrame, integer(data, 12, 3)); assertEquals(maxFrame, integer(data, 15, 3))
            assertEquals(if (samples == 0) 4096 else expectedBlocks[0], integer(data, 8, 2)); assertEquals(if (samples == 0) 4096 else expectedBlocks[0], integer(data, 10, 2))
        }
        fun remainder(data: ByteArray, start: Int, end: Int, width: Int, polynomial: Int): Int {
            var register = 0
            for (offset in start until end) for (bit in 7 downTo 0) { register = (register shl 1) or ((data[offset].toInt() ushr bit) and 1); if ((register and (1 shl width)) != 0) register = register xor polynomial }
            return register
        }
        fun decodeSubframe(bits: Bits, count: Int): IntArray {
            assertEquals(0, bits.read(1)); val type = bits.read(6); assertEquals(0, bits.read(1)); val result = IntArray(count)
            if (type == 1) { for (i in 0 until count) result[i] = bits.read(16).toShort().toInt(); return result }
            assertTrue(type in 8..12); val order = type - 8
            for (i in 0 until order) result[i] = bits.read(16).toShort().toInt()
            assertEquals(0, bits.read(2)); val partitions = 1 shl bits.read(4); var index = order
            for (part in 0 until partitions) {
                val parameter = bits.read(4); assertTrue(parameter < 15); val residuals = count / partitions - if (part == 0) order else 0
                for (i in 0 until residuals) {
                    var unary = 0; while (bits.read(1) == 0) unary++
                    val unsigned = (unary shl parameter) or bits.read(parameter); val residual = (unsigned ushr 1) xor -(unsigned and 1); var prediction = 0
                    if (order > 0) {
                        val differences = result.copyOfRange(index - order, index)
                        for (length in order downTo 1) { prediction += differences[length - 1]; for (j in 0 until length - 1) differences[j] = differences[j + 1] - differences[j] }
                    }
                    result[index++] = prediction + residual
                }
            }
            assertEquals(count, index); return result
        }
    }
    class Bits(val data: ByteArray, var position: Int) {
        fun read(count: Int): Int { var result = 0; for (i in 0 until count) { assertTrue(position < data.size * 8); result = (result shl 1) or ((data[position / 8].toInt() ushr (7 - position % 8)) and 1); position++ }; return result }
    }
}
