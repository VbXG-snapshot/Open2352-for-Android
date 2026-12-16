package org.open2352.player.scsi

import org.junit.Test
import org.junit.Assert.*
import java.lang.reflect.Modifier

class TocTest {
    private fun response(declared: Int, vararg descriptors: Int): ByteArray {
        val b = ByteArray(4 + descriptors.size / 3 * 8)
        b[0] = (declared shr 8).toByte(); b[1] = declared.toByte(); b[2] = 129.toByte(); b[3] = 254.toByte()
        for (i in 0 until descriptors.size / 3) {
            val p = 4 + i * 8; val lba = descriptors[i * 3 + 2]
            b[p + 1] = descriptors[i * 3].toByte(); b[p + 2] = descriptors[i * 3 + 1].toByte()
            b[p + 4] = (lba ushr 24).toByte(); b[p + 5] = (lba ushr 16).toByte(); b[p + 6] = (lba ushr 8).toByte(); b[p + 7] = lba.toByte()
        }
        return b
    }
    @Test fun mixedDiscExposesVerificationSnapshotAlongsideLegacyAudioView() {
        val toc = Toc.parse(response(26, 0x14, 1, 0, 0x10, 2, 150, 0x10, 170, 900).apply {
            this[2] = 1; this[3] = 2
        })
        assertEquals(1, toc.trackCount())
        assertEquals(2, toc.getTrack(0).number)
        val snapshot = toc.discSnapshot
        assertEquals(listOf(2), snapshot.audioTrackNumbers)
        val layout = requireNotNull(snapshot.layout)
        assertFalse(layout.tracks.first().audio)
        assertEquals(150, layout.tracks.first().endLbaExclusive)
        toc.tracks.clear(); toc.firstTrack = 7; toc.lastTrack = 8; toc.leadOutLba = 10
        assertSame(layout, toc.discSnapshot.layout)
        assertEquals(1, snapshot.firstTrack); assertEquals(2, snapshot.lastTrack)
        assertEquals(900, layout.leadOutLba)
        assertEquals(listOf(1, 2), layout.tracks.map { it.number })
    }

    @Test fun incompleteResponsesAndInferredLeadOutNeverSupplyLayouts() {
        fun parsed(length: Int) = Toc.parse(response(length, 0x10, 1, 150, 0x10, 170, 900).apply {
            this[2] = 1; this[3] = 1
        })
        val missing = parsed(10)
        assertEquals(150, missing.leadOutLba)
        assertTrue(missing.discSnapshot.responseComplete)
        assertNull(missing.discSnapshot.reportedLeadOutLba)
        assertNull(missing.discSnapshot.layout)
        val truncated = parsed(26).discSnapshot
        assertFalse(truncated.responseComplete)
        assertEquals(900, truncated.reportedLeadOutLba)
        assertNull(truncated.layout)
        assertNull(parsed(17).discSnapshot.layout)
    }
    @Test fun mixedDescriptorsUseNextDataBoundaryAndPreserveInputOrder() {
        val toc = Toc.parse(response(34, 0x10, 3, 300, 4, 4, 450, 0, 8, 150, 0, 170, 900))
        assertEquals(129, toc.firstTrack); assertEquals(254, toc.lastTrack); assertEquals(900, toc.leadOutLba)
        assertEquals(2, toc.trackCount()); assertEquals(3, toc.getTrack(0).number)
        assertEquals(300, toc.getTrack(0).startLba); assertEquals(450, toc.getTrack(0).endLba); assertEquals(2, toc.getTrack(0).durationSeconds())
        assertEquals(8, toc.getTrack(1).number); assertEquals(150, toc.getTrack(1).startLba); assertEquals(900, toc.getTrack(1).endLba)
        assertTrue(toc.getTrack(0).audio)
    }
    @Test fun truncationDeclaredLengthFallbackAndSignedBigEndianArePreserved() {
        val b = response(65535, 0, 1, 0x81234567.toInt(), 0, 2, 0x89abcdef.toInt(), 0, 170, 999)
        val truncated = Toc.parse(b.copyOf(4 + 16 + 7))
        assertEquals(0x89abcdef.toInt(), truncated.leadOutLba); assertEquals(0x81234567.toInt(), truncated.getTrack(0).startLba)
        assertEquals(0x89abcdef.toInt(), truncated.getTrack(0).endLba); assertEquals(0x89abcdef.toInt(), truncated.getTrack(1).endLba)
        val limited = Toc.parse(response(10, 0, 1, 150, 0, 170, 900))
        assertEquals(150, limited.leadOutLba); assertEquals(150, limited.getTrack(0).endLba)
        val zeroLeadout = Toc.parse(response(26, 0, 1, 150, 0, 170, 0, 4, 2, 600))
        assertEquals(600, zeroLeadout.leadOutLba); assertEquals(0, zeroLeadout.getTrack(0).endLba)
    }
    @Test fun invalidResponsesAndMutablePublicListKeepOriginalContracts() {
        for (b in arrayOf(null, ByteArray(3), ByteArray(4), response(9, 0, 1, 150))) {
            try { Toc.parse(b); fail() } catch (expected: IllegalArgumentException) {}
        }
        val toc = Toc.parse(response(10, 4, 1, 150)); assertEquals(0, toc.trackCount())
        val list = toc.tracks; val t = Toc.Track(7, 151, 0, false)
        list.add(t); assertSame(list, toc.tracks); assertSame(t, toc.getTrack(0)); assertEquals(-2, t.durationSeconds())
        toc.firstTrack = -2; toc.lastTrack = -3; toc.leadOutLba = -4
        assertEquals(-2, toc.firstTrack); assertEquals(-3, toc.lastTrack); assertEquals(-4, toc.leadOutLba)
        assertFalse(Modifier.isFinal(Toc::class.java.modifiers)); assertFalse(Modifier.isFinal(Toc.Track::class.java.modifiers))
        assertTrue(Modifier.isStatic(Toc::class.java.getMethod("parse", ByteArray::class.java).modifiers))
    }
}
