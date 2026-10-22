package org.open2352.player.rip

import org.junit.Rule
import org.junit.Test
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import java.io.IOException
import java.nio.file.Files
import org.open2352.player.rip.WriterFixtureExportTest.Companion.SMALL_PCM
import org.open2352.player.rip.WriterFixtureExportTest.Companion.wav
import org.open2352.player.rip.WriterFixtureExportTest.Companion.hex
import org.open2352.player.rip.WriterFixtureExportTest.Companion.assertGolden

class WavWriterTest {
    @get:Rule val temporary = TemporaryFolder()
    @Test fun exact44ByteHeaderAndSplitPcmWithNoMetadata() {
        val file = temporary.newFile(); wav(file, SMALL_PCM, false, false)
        val data = Files.readAllBytes(file.toPath())
        assertArrayEquals(hex("524946462c00000057415645666d7420100000000100020044ac000010b10200040010006461746108000000"), data.copyOf(44))
        assertEquals(52, data.size); assertArrayEquals(SMALL_PCM, chunks(data)["data"])
    }
    @Test fun oddPcmAndLatin1InfoAreNulTerminatedAndEvenPadded() {
        val file = temporary.newFile(); val writer = WavWriter(file, "Café", "AB", "", 7)
        writer.setExtra("2026", "音", null); writer.write(byteArrayOf(1, 2, 3)); writer.close()
        val data = Files.readAllBytes(file.toPath()); assertEquals(3, le(data, 40)); assertEquals(0, data[47].toInt())
        val chunks = chunks(data); assertArrayEquals(byteArrayOf(1, 2, 3), chunks["data"])
        assertArrayEquals(hex("494e464f494e414d05000000436166e900004941525403000000414200004954524b020000003700494352440500000032303236000049474e52020000003f00"), chunks["LIST"])
        assertFalse(chunks.containsKey("id3 "))
    }
    @Test fun coverAndEmptyAudioMatrixMatchesOriginalApicBytes() {
        for (cover in booleanArrayOf(false, true)) for (empty in booleanArrayOf(false, true)) {
            val file = temporary.newFile(); val pcm = if (empty) ByteArray(0) else SMALL_PCM
            wav(file, pcm, cover, true); val data = Files.readAllBytes(file.toPath()); assertGolden("cover-$cover-empty-$empty.wav", data)
            val chunks = chunks(data); assertArrayEquals(pcm, chunks["data"]); assertTrue(chunks.containsKey("LIST")); assertEquals(cover, chunks.containsKey("id3 "))
            if (cover) assertArrayEquals(hex("494433030000000000224150494300000018000000696d6167652f6a706567000300ffd8ffe000044142ffd9"), chunks["id3 "])
        }
    }
    @Test fun nullEmptyTagsAndNullOrEmptyCoverOmitOptionalChunks() {
        for (cover in arrayOf<ByteArray?>(null, ByteArray(0))) {
            val file = temporary.newFile(); val writer = WavWriter(file, null, "", null, 0)
            writer.setExtra(null, "", null); writer.setCover(cover, 2, 3); writer.close()
            val data = Files.readAllBytes(file.toPath()); assertEquals(44, data.size); assertEquals(2, chunks(data).size); assertArrayEquals(ByteArray(0), chunks(data)["data"])
        }
    }
    @Test fun oddCoverChunkPadsAfterApicPayloadNotInsideIt() {
        val file = temporary.newFile(); val writer = WavWriter(file, null, null, null, 0)
        writer.setCover(byteArrayOf(1), 0, 0); writer.close(); val data = Files.readAllBytes(file.toPath())
        assertEquals(35, le(data, 48)); assertEquals(88, data.size); assertEquals(0, data[87].toInt()); assertEquals(1, chunks(data)["id3 "]!![34].toInt())
    }
    @Test fun closeIsIdempotentRejectsWritesAndAbortDeletesFile() {
        var file = temporary.newFile(); var writer = WavWriter(file, null, null, null, 0)
        writer.write(SMALL_PCM); writer.close(); val data = Files.readAllBytes(file.toPath())
        writer.close(); assertArrayEquals(data, Files.readAllBytes(file.toPath()))
        try { writer.write(ByteArray(4)); fail("closed write must throw") } catch (_: IOException) { }
        writer.abort(); writer.abort(); assertFalse(file.exists()); writer.close()
        file = temporary.newFile(); writer = WavWriter(file, null, null, null, 0); writer.write(byteArrayOf(1)); writer.abort(); assertFalse(file.exists()); writer.close()
    }
    // Removed nullWritesDereferenceBeforeAndAfterClose: both write APIs are genuinely non-null Kotlin APIs.
    companion object {
        fun le(data: ByteArray, position: Int): Int = (data[position].toInt() and 255) or ((data[position + 1].toInt() and 255) shl 8) or ((data[position + 2].toInt() and 255) shl 16) or ((data[position + 3].toInt() and 255) shl 24)
        fun chunks(data: ByteArray): Map<String, ByteArray> {
            assertEquals("RIFF", String(data, 0, 4, Charsets.US_ASCII)); assertEquals(data.size - 8, le(data, 4)); assertEquals("WAVE", String(data, 8, 4, Charsets.US_ASCII))
            val result = linkedMapOf<String, ByteArray>(); var position = 12
            while (position < data.size) {
                assertTrue(position + 8 <= data.size); val id = String(data, position, 4, Charsets.US_ASCII); val size = le(data, position + 4)
                assertTrue(size >= 0 && position + 8 + size <= data.size); assertNull(result.put(id, data.copyOfRange(position + 8, position + 8 + size)))
                position += 8 + size; if ((size and 1) != 0) assertEquals(0, data[position++].toInt())
            }
            assertEquals(data.size, position); return result
        }
    }
}
