// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.secure.WriterPcmBatches
import java.security.MessageDigest

class PcmArtifactTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun peakUsesLongPerVolumeAndRejectsOverflow() {
        val pcm = PcmArtifact.bytesForSectors(80 * 60 * 75L)
        assertEquals(846720000L, pcm)
        assertEquals(2540160000L, PcmArtifact.peakBytes(pcm, pcm, pcm, 0))
        assertThrows(IllegalArgumentException::class.java) { PcmArtifact.bytesForSectors(Long.MAX_VALUE) }
        assertThrows(IllegalArgumentException::class.java) { PcmArtifact.peakBytes(Long.MAX_VALUE, 1, 0, 0) }
    }

    @Test fun acceptedBatchAndTailPreservePhysicalCoverageAndBytes() {
        val track = VerificationTrack(7, 540, 559, true)
        val data = ByteArray(19 * 2352) { it.toByte() }
        val store = VerificationJobStore(temp.root)
        val id = store.begin(listOf(track)).use { capture ->
            capture.beginTrack(7)
            WriterPcmBatches(540, 559, capture::write).apply { append(540, data); finish() }
            capture.published("content://output", "quality")
            capture.commit("layout")
        }
        store.acquire(id)!!.use { lease ->
            val artifact = lease.tracks.single()
            assertEquals(track, artifact.track)
            assertEquals(data.size.toLong(), artifact.length)
            assertEquals(MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }, artifact.sha256)
            assertArrayEquals(data, artifact.pcm.open().use { it.readBytes() })
        }
    }
}
