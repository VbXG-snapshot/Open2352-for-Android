// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.jobs

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.VerificationJobStore
import java.io.File
import java.util.concurrent.CancellationException

class VerificationQueueTest {
    @get:Rule val temp = TemporaryFolder()
    private val queue get() = VerificationQueue(temp.root)
    private val store get() = VerificationJobStore(temp.root)
    private val active = VerificationCancellation { false }
    private val selection = listOf(VerificationTrack(1, 0, 1, true))

    private fun capture() = store.begin(selection).use {
        it.beginTrack(1)
        it.write(ByteArray(2352) { 42 })
        it.published("private output", "quality")
        it.commit("private metadata")
    }

    @Test fun publicationRetainsRepairLeaseWithoutReprocessing() {
        val id = capture()
        assertFalse(queue.drain(active) { _, _ -> "report" })
        assertTrue(queue.pending().isEmpty())
        store.acquire(id)!!.use { assertEquals(id, it.jobId) }
        assertFalse(queue.drain(active) { _, _ -> throw AssertionError("duplicate") })
        assertTrue(store.delete(id))
        assertEquals(listOf("report"), queue.history())
    }

    @Test fun historyRolloverDoesNotRequeueRetainedJobs() {
        val oldest = capture()
        queue.drain(active) { _, _ -> "oldest" }
        repeat(50) { capture() }
        assertFalse(queue.drain(active) { lease, _ -> lease.jobId })
        assertEquals(50, queue.history().size)
        assertFalse(queue.history().contains("oldest"))
        assertEquals(50, File(temp.root, "verification-reports").list()!!.size)
        assertTrue(oldest in store.restore())
        assertFalse(queue.drain(active) { _, _ -> throw AssertionError("duplicate") })
    }

    @Test fun unavailableCheckpointSurvivesStartupAndDoesNotStarveOtherJobs() {
        val id = capture()
        val checkpoint = File(temp.root, "verification-jobs/$id/checkpoint")
        val saved = File(temp.root, "saved")
        assertTrue(checkpoint.renameTo(saved))
        assertTrue(checkpoint.mkdir())
        val other = capture()
        assertEquals(0L, queue.nextDelay())
        assertTrue(queue.drain(active) { lease, _ -> assertEquals(other, lease.jobId); "ok" })
        assertTrue(checkpoint.delete())
        assertTrue(saved.renameTo(checkpoint))
        assertFalse(queue.drain(active) { lease, _ -> assertEquals(id, lease.jobId); "restored" })
        assertEquals(listOf("restored", "ok"), queue.history())
    }

    @Test fun transientPcmReadFailureRetriesWithoutDiscardingEvidence() {
        val id = capture()
        val pcm = File(temp.root, "verification-jobs/$id/1.pcm")
        val saved = File(temp.root, "saved")
        assertTrue(pcm.renameTo(saved))
        assertTrue(pcm.mkdir()) // Exists but cannot be opened as an input stream.
        assertTrue(queue.drain(active) { _, _ -> throw AssertionError("unverified") })
        assertTrue(pcm.delete())
        assertTrue(saved.renameTo(pcm))
        assertEquals(listOf(id), store.restore())
        assertFalse(queue.drain(active) { _, _ -> "retry" })
        assertEquals(listOf("retry"), queue.history())
    }

    @Test fun restartRestoresOnlyUnreportedJobsAndHistorySurvivesExpiry() {
        val first = capture()
        queue.drain(active) { lease, _ -> assertEquals(first, lease.jobId); "first" }
        val second = capture()
        queue.drain(active) { lease, _ -> assertEquals(second, lease.jobId); "second\n中" }
        store.cleanup(Long.MAX_VALUE)
        queue.drain(active) { _, _ -> error("stale job") }
        assertEquals(listOf("second\n中", "first"), queue.history())
    }

    @Test fun stopDuringProcessingReleasesLeaseWithoutPublishingAndAllowsRetry() {
        val id = capture()
        var stop = false
        assertThrows(CancellationException::class.java) {
            queue.drain(VerificationCancellation { stop }) { _, _ -> stop = true; "discard" }
        }
        assertTrue(queue.history().isEmpty())
        assertEquals(listOf(id), store.restore())
        queue.drain(active) { _, _ -> "retry" }
        assertEquals(listOf("retry"), queue.history())
        assertTrue(store.delete(id))
    }

    @Test fun recoveryDiscardsCorruptionButNotAnActiveCapture() {
        val id = capture()
        val dir = File(temp.root, "verification-jobs/$id")
        File(dir, "1.pcm").writeBytes(ByteArray(2352))
        store.begin(selection).use { pending ->
            queue.drain(active) { _, _ -> error("unverified PCM") }
            assertFalse(dir.exists())
            assertTrue(File(temp.root, "verification-jobs/${pending.jobId}").isDirectory)
        }
        assertTrue(queue.history().isEmpty())
    }

    @Test fun failureDoesNotLeakExceptionOrStarveOtherJobs() {
        val bad = capture()
        capture()
        assertTrue(queue.drain(active) { lease, _ ->
            if (lease.jobId == bad) error("private data")
            "ok"
        })
        assertEquals(listOf("ok"), queue.history())
        assertFalse(queue.drain(active) { lease, _ -> assertEquals(bad, lease.jobId); "retry" })
    }
}
