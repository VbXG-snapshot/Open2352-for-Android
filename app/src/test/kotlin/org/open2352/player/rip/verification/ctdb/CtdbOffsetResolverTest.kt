// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.verification.repair.CtdbRecovery

class CtdbOffsetResolverTest {
    @Test fun independentDamagedOffsetsCorrectOnBothSidesOfTrackBoundary() = with(CtdbOracle) {
        // CUETools 2.2.6 FindOffset yielded actualOffset=-o, hasErrors=true, and
        // VerifyParity(reference, crc, -o) reported CanRecover with exactly 5 errors.
        for (v in vectors) {
            var opens = 0
            val damaged = v.damaged()
            val sources = pcm(damaged).mapValues { (_, p) -> CompletedPcmAccess { opens++; p.open() } }
            assertEquals(v.offset, CtdbOffsetResolver.resolve(layout, sources, v.locator, active))
            assertEquals(2, opens)
            val ref = CtdbRecovery.syndrome(layout, pcm(image()), v.offset, active)!!
            val patches = CtdbRecovery.recover(layout, sources, ref, v.crc, v.offset, active)!!
            assertEquals(5, patches.size)
            for ((pos, mask) in patches) {
                val i = pos.toInt()
                damaged[i] = (damaged[i].toInt() xor mask).toByte()
                damaged[i + 1] = (damaged[i + 1].toInt() xor (mask ushr 8)).toByte()
            }
            assertArrayEquals(image(), damaged)
        }
    }

    @Test fun shiftedFourErrorBoundaryMatchesPinnedVerifyParity() = with(CtdbOracle) {
        // CUETools 2.2.6 VerifyParity(ref, 369f41ce, -6) independently returned
        // CanRecover = true with 1,2,3,4 errors, then false for the fifth error.
        val v = vectors.first { it.offset == 6 }
        val ref = CtdbRecovery.syndrome(layout, pcm(image()), v.offset, active)!!
        val damaged = image()
        for ((index, row) in listOf(1, 22, 58, 33, 17).withIndex()) {
            val i = row * 23520 + v.offset * 4 + 88
            damaged[i] = (damaged[i].toInt() xor 0xce).toByte()
            val patches = CtdbRecovery.recover(layout, pcm(damaged), ref, v.crc, v.offset, active)
            if (index == 4) assertNull(patches) else assertEquals(index + 1, patches!!.size)
        }
        assertNull(CtdbRecovery.syndrome(layout, pcm(damaged), 5880, active))
        assertNull(CtdbRecovery.syndrome(layout, pcm(damaged), -5880, active))
    }

    @Test fun exactLaneDoesNotDisambiguateOtherCorrectableOffsets() = with(CtdbOracle) {
        // Silence has an all-zero locator. Offset zero sees a clean left lane, but
        // every other offset is also consistent with the same reference and damage.
        val damaged = ByteArray(layout.leadOutLba * 2352)
        for (row in 20..22) {
            for (frame in 1 until CtdbWindow.STRIDE_FRAMES) {
                damaged[row * CtdbWindow.ROW_BYTES + frame * 4] = 42
            }
            assertNull("${row - 19} errors in alternate lanes",
                CtdbOffsetResolver.resolve(layout, pcm(damaged), ByteArray(16), active))
        }
    }

    @Test fun rejectsTiesMissingContextUnsupportedAndFourLocatorErrors() = with(CtdbOracle) {
        val v = vectors.first { it.offset == 6 }
        val damaged = v.damaged().apply { this[33 * 23520 + 24]++ }
        assertNull(CtdbOffsetResolver.resolve(layout, pcm(damaged), v.locator, active))
        assertNull(CtdbOffsetResolver.resolve(layout, pcm(ByteArray(damaged.size)), ByteArray(16), active))
        assertNull(CtdbOffsetResolver.resolve(layout, pcm(damaged) - 1, v.locator, active))
        assertNull(CtdbOffsetResolver.resolve(layout, pcm(damaged), ByteArray(188160), active))
        assertNull(CtdbOffsetResolver.resolve(layout, pcm(damaged), v.locator, active, xmlStride = 11760))
        var checks = 0
        assertThrows(CancellationException::class.java) {
            CtdbOffsetResolver.resolve(layout, pcm(damaged), v.locator, VerificationCancellation { ++checks > 10 })
        }
        Unit
    }
}
