// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.ByteArrayInputStream
import kotlin.io.encoding.Base64
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.digestHex
import org.open2352.player.rip.verification.repair.CtdbRecovery
import java.security.MessageDigest

/** Offline measurements from the CUETools 2.2.6 archive pinned in CtdbRecoveryTest.
 * CDImageLayout.FromString("0:303:601"), one RedBook buffer of the bytes below, then
 * CTDBCRC(o), GetTrackCRCs(o), Syndrome2Bytes(GetSyndrome(8, 1 or 11760, o)).
 * SHA-256 covers every byte of each independent 188160-byte matrix. */
internal object CtdbOracle {
    val layout = VerificationDiscLayout(listOf(
        VerificationTrack(1, 0, 303, true), VerificationTrack(2, 303, 601, true)
    ), 601)
    val active = VerificationCancellation { false }
    fun image() = ByteArray(601 * 2352) { ((it * 37) xor (it ushr 8) xor (it ushr 16)).toByte() }
    fun pcm(bytes: ByteArray) = mapOf(
        1 to CompletedPcmAccess { ByteArrayInputStream(bytes, 0, 303 * 2352) },
        2 to CompletedPcmAccess { ByteArrayInputStream(bytes, 303 * 2352, bytes.size - 303 * 2352) }
    )
    data class Vector(val offset: Int, val crc: Long, val track1: Long, val track2: Long, val base64: String, val sha: String) {
        val locator get() = Base64.decode(base64)
        val tracks get() = listOf(track1, track2)
        fun damaged() = image().apply {
            for (row in listOf(1, 22, 58)) {
                val i = row * 23520 + offset * 4
                this[i] = (this[i].toInt() xor 0xce).toByte()
            }
            for (i in listOf(303 * 2352 - 2, 303 * 2352, 303 * 2352 + 1)) this[i] = (this[i].toInt() xor 0x99).toByte()
        }
    }
    val vectors = listOf(
        Vector(0, 0xd08971a7, 0x40b2c7fe, 0xa9e13654, "QYEGER4c0/ZzmGrms/iYaQ==", "0b7de2047fa0f7fe3095d21552bd9c4b25bf248a2c5379d239ab9d7775a071ae"),
        Vector(6, 0x369f41ce, 0xc68d85ab, 0x7f53afa3, "AUHZDh1NVs2MMfji5R36zw==", "8c44febd0ade0dfd92350601cbe5128302e7e88833b3a53ddbcb4dac9004c2ba"),
        Vector(-6, 0x7f8540f1, 0xea73eac0, 0x006f4349, "RoayUcsqw2qpy0IsdafKRg==", "0d47838c7551c0cfc58b8ca737271146ae2d24853a62d70ab3d37092a0a54390"),
        Vector(5879, 0x941edaca, 0x117b3f83, 0x0c2d5353, "JGTyz/Mzn0tRVM9OE6BJlg==", "6537639f5fee0cd3b4b05e0f23c5607bb7cf70153d319e484a88a2d0725de19d"),
        Vector(-5879, 0xf1b877ad, 0xa22d30a0, 0xb814f7ab, "RYUmMAuLvGpUXblwpky3Yg==", "b376230d643ed8ab7689ce174d3e087a3218873d758454c7ef33c74ac74647b2"),
        Vector(173, 0xda7d8710, 0xfb8b4204, 0x4c59b887, "ywuIctMI35j2g7h/9FKaXw==", "f8dd3836dfb43c5f841e4a2abb4b856e14196d6d70ff5e2e93c517806c094331")
    )
}

class CtdbWindowTest {
    @Test fun signedCrcTrackSplitsAndFullMatricesMatchIndependentMeasurements() = with(CtdbOracle) {
        val pcm = pcm(image())
        for (v in vectors) {
            val window = CtdbWindow.create(layout, v.offset)!!
            assertEquals(23520L + v.offset * 4, window.start)
            assertEquals(59L * 23520 + v.offset * 4, window.endExclusive)
            assertEquals(58, window.rows)
            assertEquals(v.crc, Ctdb.checksum(layout, pcm, v.offset, active))
            assertEquals(v.tracks, Ctdb.trackCrcs(layout, pcm, v.offset, active))
            val matrix = CtdbRecovery.syndrome(layout, pcm, v.offset, active)!!
            assertEquals(v.sha, MessageDigest.getInstance("SHA-256").digest(matrix).digestHex())
        }
    }

    @Test fun invalidOffsetsDimensionsOrIncompleteEdgesFailClosed() = with(CtdbOracle) {
        for (bad in listOf(Int.MIN_VALUE, -5881, 5881, Int.MAX_VALUE)) assertNull(CtdbWindow.create(layout, bad))
        val short = VerificationDiscLayout(listOf(VerificationTrack(1, 0, 29, true)), 29)
        assertNull(CtdbWindow.create(short, 0))
        assertNull(Ctdb.trackCrcs(layout, pcm(image().copyOf(601 * 2352 - 1)), -6, active))
        assertNull(Ctdb.trackCrcs(layout, pcm(image()) - 2, 6, active))
    }
}
