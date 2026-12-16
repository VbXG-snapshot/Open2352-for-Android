// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.repair

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.VerificationCancellation

class CtdbRsDecoderTest {
    private val active = VerificationCancellation { false }
    private val decoder = CtdbRsDecoder()

    @Test fun oracleSparseLaneZeroAndHighBitSymbols() {
        // CUETools 2.2.6 sparse vector in CtdbRecoveryTest, lane 0.
        val moments = intArrayOf(0x5753, 0x11eb, 0x1365, 0x7491, 0xa989, 0x00ae, 0x2e8c, 0xbefb)
        assertEquals(mapOf(0 to 0x1234, 3 to 0x4567), decoder.decode(moments, 58, active)!!.associate { it.row to it.xorMask })
        assertNull(decoder.decode(moments, 57, active))
        assertNull(decoder.decode(moments, 58, active, maxErrors = 1))
        assertEquals(listOf(CtdbRsDecoder.Error(57, 0xabcd)), decoder.decode(IntArray(8) { 0xabcd }, 58, active))
        assertTrue(decoder.decode(IntArray(8), 58, active)!!.isEmpty())
    }

    @Test fun malformedSequencesAndRepeatedRootsCannotProducePatches() {
        assertNull(decoder.decode(intArrayOf(0, 1, 0, 1, 0, 1, 0, 1), 58, active))
        assertNull(decoder.decode(IntArray(8).apply { this[7] = 1 }, 58, active))
        assertNull(decoder.decode(IntArray(8) { 65536 }, 58, active))
        assertNull(decoder.decode(IntArray(8), 65528, active))
        assertThrows(CancellationException::class.java) { decoder.decode(IntArray(8), 58, VerificationCancellation { true }) }
    }
}
