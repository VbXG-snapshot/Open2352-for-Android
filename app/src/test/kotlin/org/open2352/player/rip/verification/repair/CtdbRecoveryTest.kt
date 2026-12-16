// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.repair

import java.io.ByteArrayInputStream
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack

/**
 * Black-box oracle: https://cue.tools/wiki/CUETools_Download CUETools_2.2.6.zip
 * SHA256 103b209502935c911f2162a5babfb21550476413aee13d88187e39783a2a2e32.
 * Offline only: CDImageLayout("0 300 601"), AccurateRipVerify, CUEToolsDB.Init,
 * Write one RedBook AudioBuffer, GetSyndrome(8,11760,0), ParityToSyndrome.Syndrome2Bytes.
 * CUEToolsDB.Verify.CRC and VerifyParity(reference, crc, 0) supplied expected outcomes.
 * No CUETools implementation, dependency or database content is included.
 *
 * License evidence: archive License.txt lines 1–20 states GPL-2.0-or-later for CUETools;
 * https://cue.tools/wiki/CUETools_Database describes the sample client as LGPL without
 * specifying a version. No distinct license found in the 2.2.6 source mirror (4ddf769)
 * for CUETools.AccurateRip or CUETools.Parity. Both assemblies credit Grigory Chudov
 * (2008–2024); Parity also credits Masayuki Miyazaki. Do not infer an LGPL grant for
 * these DLLs from the wiki. Only generated numerical measurements are used here.
 */
class CtdbRecoveryTest {
    private val layout = VerificationDiscLayout(listOf(
        VerificationTrack(1, 0, 300, true), VerificationTrack(2, 300, 601, true)
    ), 601)
    private val active = VerificationCancellation { false }
    private val original = ByteArray(601 * 2352).apply {
        word(1, 0, 0x1234); word(4, 0, 0x4567); word(42, 1, 0x8001)
        word(58, 11759, 0xabcd); word(29, 5555, 0x0123)
    }
    private val reference = ByteArray(8 * 23520).apply {
        lane(0, "5753 11EB 1365 7491 A989 00AE 2E8C BEFB")
        lane(1, "8001 1DF4 B5E1 6227 AFB6 0154 09C0 0157")
        lane(5555, "0123 E9A2 5C18 3799 ED83 5BE2 759A 6C58")
        lane(11759, "ABCD ABCD ABCD ABCD ABCD ABCD ABCD ABCD")
    }
    private val target = 0xf6ff7da5L
    private fun ByteArray.word(row: Int, lane: Int, value: Int) {
        val index = row * 23520 + lane * 2
        this[index] = value.toByte()
        this[index + 1] = (value ushr 8).toByte()
    }
    private fun ByteArray.lane(column: Int, hex: String) = hex.split(' ').forEachIndexed { row, value ->
        word(row, column, value.toInt(16))
    }
    private fun ByteArray.damage() = copyOf().apply {
        this[23520] = -1; this[23521] = -1; this[23522] = 41; this[59 * 23520 - 1] = 0
    }
    private fun CtdbRecovery.Patch.applyTo(copy: ByteArray) {
        val at = byteOffset.toInt()
        copy[at] = (copy[at].toInt() xor xorMask).toByte()
        copy[at + 1] = (copy[at + 1].toInt() xor (xorMask ushr 8)).toByte()
    }
    private fun sources(bytes: ByteArray) = mapOf(
        1 to CompletedPcmAccess { ByteArrayInputStream(bytes, 0, 300 * 2352) },
        2 to CompletedPcmAccess { ByteArrayInputStream(bytes, 300 * 2352, bytes.size - 300 * 2352) }
    )
    private fun hash(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }
    private fun crc(bytes: ByteArray) = CRC32().apply { update(bytes, 23520, 58 * 23520) }.value

    @Test fun sparseOracleRepairsBothEndsWithoutMutatingInputs() {
        assertEquals("ec879daf0ae3f71e55499aa34135ef6a3a919ea455f4e4714cb131190faa2090", hash(reference))
        assertArrayEquals(reference, CtdbRecovery.syndrome(layout, sources(original), active))
        val damaged = original.damage()
        assertEquals(0x49bfc377L, crc(damaged))
        val patches = CtdbRecovery.recover(layout, sources(damaged), reference, target, active)!!
        assertEquals(3, patches.size)
        val repaired = damaged.copyOf()
        patches.forEach { it.applyTo(repaired) }
        assertArrayEquals(original, repaired)
        assertEquals(target, crc(repaired))
        assertArrayEquals(original.damage(), damaged)
        assertEquals("ec879daf0ae3f71e55499aa34135ef6a3a919ea455f4e4714cb131190faa2090", hash(reference))
    }

    @Test fun denseOracleValidatesEveryLaneAndSyndromeByte() {
        val dense = ByteArray(original.size) { (it % 251).toByte() }
        val raw = CtdbRecovery.syndrome(layout, sources(dense), active)!!
        assertEquals("211f113fa7306bed47b7cc402016079dbfcf53cd0948fa2666c38ad621aef977", hash(raw))
        val damaged = dense.damage()
        assertEquals(0xea685515L, crc(damaged))
        val patches = CtdbRecovery.recover(layout, sources(damaged), raw, 0xe4271471L, active)!!
        assertEquals(3, patches.size)
        patches.forEach { it.applyTo(damaged) }
        assertArrayEquals(dense, damaged)
    }

    @Test fun fullStrideBurstAcrossTracksMatchesOracle() {
        // Third oracle: TOC 0 303 601, silence, damaged sectors 300..309 inclusive.
        val split = VerificationDiscLayout(listOf(
            VerificationTrack(1, 0, 303, true), VerificationTrack(2, 303, 601, true)
        ), 601)
        val damaged = ByteArray(original.size).apply { fill(-1, 300 * 2352, 310 * 2352) }
        val pcm = mapOf(
            1 to CompletedPcmAccess { ByteArrayInputStream(damaged, 0, 303 * 2352) },
            2 to CompletedPcmAccess { ByteArrayInputStream(damaged, 303 * 2352, 298 * 2352) }
        )
        assertEquals(0xba081c68L, crc(damaged))
        val patches = CtdbRecovery.recover(split, pcm, ByteArray(188160), 0x4d7a5233L, active)!!
        assertEquals(11760, patches.size)
        val repaired = damaged.copyOf()
        patches.forEachIndexed { i, patch ->
            assertEquals(300 * 2352L + 2 * i, patch.byteOffset)
            patch.applyTo(repaired)
        }
        assertArrayEquals(ByteArray(original.size), repaired)
    }

    @Test fun correctsUpToFourHitsPerLaneButRejectsFive() {
        for (count in 0..5) {
            val damaged = original.copyOf()
            for (row in listOf(1, 22, 58, 33, 17).take(count)) {
                val i = row * 23520 + 88
                damaged[i] = (damaged[i].toInt() xor 0xce).toByte()
            }
            val patches = CtdbRecovery.recover(layout, sources(damaged), reference, target, active)
            if (count == 5) assertNull(patches) else {
                assertEquals("errors=$count", count, patches?.size)
                patches!!.forEach { it.applyTo(damaged) }
                assertArrayEquals(original, damaged)
            }
        }
    }

    @Test fun rejectsCorruptReferenceWrongTargetAndInvalidCoverage() {
        val twice = original.damage().apply { word(2, 0, 0xffff) }
        CtdbRecovery.recover(layout, sources(twice), reference, target, active)!!.forEach { it.applyTo(twice) }
        assertArrayEquals(original, twice)
        val pcm = sources(original.damage())
        assertNull(CtdbRecovery.recover(layout, pcm, reference, target xor 1, active))
        assertNull(CtdbRecovery.recover(layout, pcm, reference.copyOf().apply { this[lastIndex] = 1 }, target, active))
        assertNull(CtdbRecovery.recover(layout, pcm, reference.copyOf(32), target, active))
        assertNull(CtdbRecovery.recover(layout, pcm - 2, reference, target, active))
        assertNull(CtdbRecovery.recover(layout, sources(original.copyOf(original.size - 1)), reference, target, active))
    }

    @Test fun excludedBytesAreNeverClaimedAsRepairs() {
        val edges = original.copyOf().apply { this[0] = 1; this[59 * 23520] = 1; this[lastIndex] = 1 }
        assertTrue(CtdbRecovery.recover(layout, sources(edges), reference, target, active)!!.isEmpty())
        assertThrows(CancellationException::class.java) {
            CtdbRecovery.recover(layout, sources(original), reference, target) { true }
        }
    }
}
