// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.accuraterip

import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.*
import org.open2352.player.rip.secure.VerificationOffset.Known

class AccurateRipTest {
    private val tracks = (1..3).map { VerificationTrack(it, (it - 1) * 300, it * 300, true) }
    private val layout = VerificationDiscLayout(tracks, 900)
    private val single = VerificationDiscLayout(tracks.take(1), 300)
    private val active = VerificationCancellation { false }
    private fun pcm(vararg values: Pair<Int, Long>): CompletedPcmAccess {
        val buffer = ByteBuffer.allocate(300 * 2352).order(ByteOrder.LITTLE_ENDIAN)
        for ((position, word) in values) buffer.putInt((position - 1) * 4, word.toInt())
        return CompletedPcmAccess { buffer.array().inputStream() }
    }

    @Test fun discIdIncludesLeadOutAndZeroStartWeight() {
        assertEquals("003-00000708-00001771-09000c03", AccurateRip.discId(layout))
    }

    @Test fun invalidOrMixedPhysicalLayoutsAreUnsupported() {
        for (invalid in listOf(VerificationDiscLayout(tracks, 901), VerificationDiscLayout(emptyList(), 0),
            VerificationDiscLayout(tracks.drop(1), 900), VerificationDiscLayout(tracks.reversed(), 900),
            VerificationDiscLayout(listOf(tracks.first().copy(endLbaExclusive = 299)) + tracks.drop(1), 900),
            VerificationDiscLayout(tracks.take(2) + tracks.last().copy(audio = false), 900))) {
            assertNull(AccurateRip.discId(invalid))
            assertNull(AccurateRip.checksum(invalid, 2, mapOf(2 to pcm()), Known(0), active))
        }
    }

    // Sparse unsigned stereo frames derived from Whipper 0.10.0 arithmetic. Independently
    // verified with CUETools 2.2.6 AccurateRipVerify.CRC/CRCV2 on layouts "0 300" and
    // "0 300 600 900" (same 300-sector PCM repeated per track). No upstream database I/O.
    @Test fun referenceChecksumsUseOneBasedPositionsAndPhysicalEdges() {
        val source = pcm(1 to 0x11223344L, 2939 to 0x01020304L, 2940 to 0x80000001L,
            173460 to 0xabcdef01L, 173461 to 0xdeadbeefL, 176400 to 0xffffffffL)
        fun check(disc: VerificationDiscLayout, number: Int, v1: Long, v2: Long) {
            val result = AccurateRip.checksum(disc, number, mapOf(number to source), Known(0), active)
            assertEquals(v1, result?.v1)
            assertEquals(v2, result?.v2)
        }
        check(layout, 1, 0x0127581b, 0x012e2305)
        check(layout, 2, 0xa4622a4b, 0xa468f540)
        check(layout, 3, 0x8f56af40, 0x8f587bc3)
        check(single, 1, 0xec1bdd10, 0xec1da988)
    }

    @Test fun correctionShiftsSourceNotWeightAndNeverInventsCoverage() {
        val sources = mapOf(1 to pcm(176400 to 7L), 2 to pcm(), 3 to pcm(1 to 11L))
        fun read(offset: VerificationOffset, available: Map<Int, CompletedPcmAccess> = sources) =
            AccurateRip.checksum(layout, 2, available, offset, active)
        assertEquals(7L, read(Known(-1))?.v1)
        assertEquals(176400L * 11, read(Known(1))?.v1)
        assertNull(read(Known(1), sources - 3))
        assertNull(read(Known(-1), sources - 1))
        assertNull(read(Known(0), mapOf(2 to CompletedPcmAccess { ByteArray(300 * 2352 - 1).inputStream() })))
        assertNull(read(VerificationOffset.Unknown))
        assertNull(read(Known(Int.MIN_VALUE)))
        assertNull(read(Known(Int.MAX_VALUE)))
        assertNull(AccurateRip.checksum(single, 1, sources, Known(-2940), active))
        assertNull(AccurateRip.checksum(single, 1, sources, Known(2941), active))
    }

    @Test fun cancellationDuringShortReadsClosesStream() {
        var closed = false
        var reads = 0
        val source = CompletedPcmAccess {
            object : ByteArrayInputStream(ByteArray(2352 * 300)) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    reads++
                    return super.read(b, off, minOf(3, len))
                }
                override fun close() { closed = true }
            }
        }
        assertThrows(CancellationException::class.java) {
            AccurateRip.checksum(layout, 2, mapOf(2 to source), Known(0)) { reads >= 2 }
        }
        assertTrue(closed)
        assertEquals(2, reads)
    }

    @Test fun dbarDecodesEveryPressingAndRejectsPartialForeignOrExcessInput() {
        val record = ByteBuffer.allocate(13 + 3 * 9).order(ByteOrder.LITTLE_ENDIAN)
            .put(3).putInt(0x708).putInt(0x1771).putInt(0x09000c03)
            .put(-1).putInt(-2).putInt(Int.MIN_VALUE).array()
        val parsed = AccurateRip.parseDbar(layout, record + record)!!
        assertEquals(2, parsed.size)
        assertEquals(3, parsed.first().size)
        assertEquals(255, parsed.last().first().confidence)
        assertEquals(0xfffffffeL, parsed.first().first().checksum)
        assertEquals(0x80000000L, parsed.first().first().frame450)
        for (length in 0 until record.size) assertNull(AccurateRip.parseDbar(layout, record.copyOf(length)))
        for (index in listOf(0, 1, 5, 9)) {
            assertNull(AccurateRip.parseDbar(layout, record + record.clone().also { it[index] = 0 }))
        }
        assertNull(AccurateRip.parseDbar(layout, ByteArray(record.size * 1025) { record[it % record.size] }))
    }
}
