// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.verification.repair.CtdbRecovery

class CtdbParityTest {
    @Test fun matrixIsNotLegacyParityAndMustBelongToThisRecord() = with(CtdbOracle) {
        val v = vectors.first()
        val bytes = CtdbRecovery.syndrome(layout, pcm(image()), active)!!
        fun parse(raw: ByteArray = bytes, id: Long = 11, stride: Int = 5880, npar: Int = 8,
                  source: CtdbParity.Source = CtdbParity.Source.HASPARITY_SYNDROME_V3) =
            CtdbParity.toSyndrome(11, id, stride, npar, v.locator, raw, source)
        val matrix = parse()!!
        assertEquals(11L, matrix.recordId)
        assertEquals(11760, matrix.laneCount)
        assertEquals(8, matrix.npar)
        assertEquals(ByteOrder.LITTLE_ENDIAN, matrix.byteOrder)
        assertArrayEquals(bytes, matrix.bytes)
        assertNull(parse(id = 12))
        assertNull(parse(stride = Int.MAX_VALUE))
        assertNull(parse(npar = Int.MAX_VALUE))
        assertNull(parse(stride = 11760, npar = 4))
        assertNull(parse(bytes.copyOf(bytes.size - 1)))
        assertNull(parse(bytes.copyOf(bytes.size + 1)))
        assertNull(parse(v.locator))
        assertNull(parse(source = CtdbParity.Source.LEGACY_PARITY))
        assertNull(parse(source = CtdbParity.Source.XML_LOCATOR))
        assertNull(parse(bytes.copyOf().apply { this[7 * 23520]++ }))
        assertNull(parse(ByteArray(bytes.size) { bytes[it xor 1] }))
        assertNull(parse(ByteArray(bytes.size) { bytes[((it / 2 % 8) * 11760 + it / 16) * 2 + it % 2] }))
        bytes[0]++
        assertNotEquals(bytes[0], matrix.bytes[0])
    }
}
