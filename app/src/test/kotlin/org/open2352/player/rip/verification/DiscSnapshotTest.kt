// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.VerificationOffset.Known
import org.open2352.player.scsi.Toc

class DiscSnapshotTest {
    private fun disc() = byteArrayOf(0, 26, 1, 2,
        0, 0x11, 1, 0, 0, 0, 0, 10,
        0, 0x10, 2, 0, 0, 0, 0, 20,
        0, 0x10, -86, 0, 0, 0, 0, 30)

    @Test fun descriptorsAndMappingAreDetachedFromSource() {
        val input = disc()
        val snapshot = Toc.parse(input).discSnapshot
        input.fill(0)
        assertEquals(0x11, snapshot.descriptors.first().adrControl)
        assertEquals(listOf(1, 2, 170), snapshot.descriptors.map { it.number })
        assertEquals(listOf(1, 2), snapshot.audioTrackNumbers)
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.descriptors as MutableList<*>).clear() }
        assertThrows(UnsupportedOperationException::class.java) { (snapshot.audioTrackNumbers as MutableList<*>).clear() }
    }

    @Test fun inconsistentHeaderNumberingAndBoundariesFailClosed() {
        for ((index, value) in listOf(2 to 0, 3 to 3, 6 to 2, 14 to 1, 14 to 170,
            8 to -1, 19 to 10, 19 to 9, 27 to 0, 27 to 20, 22 to 3)) {
            assertNull("$index=$value", Toc.parse(disc().also { it[index] = value.toByte() }).discSnapshot.layout)
        }
    }

    @Test fun signedCorrectionsRequireActualContiguousAudioAcrossBoundary() {
        val snapshot = Toc.parse(disc()).discSnapshot
        val left = PcmCoverage(10, 20)
        val right = PcmCoverage(20, 30)
        val both = PcmCoverage(10, 30)
        assertNull(DriveOffsetProfile().sourceFrames(snapshot, 1, both))
        assertEquals(5880L until 11760L, DriveOffsetProfile(Known(0)).sourceFrames(snapshot, 1, left))
        val forward = DriveOffsetProfile(Known(589))
        assertNull(forward.sourceFrames(snapshot, 1, left))
        assertEquals(6469L until 12349L, forward.sourceFrames(snapshot, 1, both))
        assertNull(forward.sourceFrames(snapshot, 2, both))
        val backward = DriveOffsetProfile(Known(-3))
        assertNull(backward.sourceFrames(snapshot, 2, right))
        assertEquals(11757L until 17637L, backward.sourceFrames(snapshot, 2, both))
        assertNull(backward.sourceFrames(snapshot, 1, both))
        assertNull(backward.sourceFrames(snapshot, 2, both.copy(beginFrame = 11758L)))
        val mixed = Toc.parse(disc().also { it[5] = 0x14 }).discSnapshot
        assertNull(backward.sourceFrames(mixed, 2, both))
    }
}
