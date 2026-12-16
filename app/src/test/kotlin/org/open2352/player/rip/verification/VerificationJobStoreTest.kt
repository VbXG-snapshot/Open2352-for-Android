// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationTrack
import java.io.IOException
import java.util.concurrent.CancellationException

class VerificationJobStoreTest {
    @get:Rule val temp = TemporaryFolder()
    private val one = VerificationTrack(3, 25, 26, true)
    private val two = VerificationTrack(8, 45, 46, true)
    private val bytes = ByteArray(2352)
    private val store get() = VerificationJobStore(temp.root)

    private fun ready() = store.begin(listOf(one, two)).use { job ->
        job.beginTrack(3)
        job.write(bytes)
        job.published("file:/track3", "quality\u0000中")
        job.beginTrack(8)
        job.write(bytes)
        job.discardTrack()
        assertNull(store.acquire(job.jobId))
        job.commit("generation:1;layout;mode;original").also { assertEquals(job.jobId, it) }
    }

    @Test fun restoreOnlyPublishedTracksAndExpireAfterUse() {
        val id = ready()
        assertEquals(listOf(id), store.restore())
        val lease = store.acquire(id)!!
        lease.use {
            assertEquals(listOf(one, two), it.selectedTracks)
            assertEquals("generation:1;layout;mode;original", it.metadata)
            assertEquals("quality\u0000中", it.tracks.single().quality)
            assertEquals("file:/track3", it.tracks.single().output)
            assertFalse(store.delete(id))
            assertTrue(store.cleanup(Long.MAX_VALUE).isEmpty())
            it.tracks.single().pcm.open().close()
        }
        assertThrows(IllegalStateException::class.java) { lease.tracks.single().pcm.open() }
        assertEquals(mapOf(id to true), store.cleanup(Long.MAX_VALUE))
        assertNull(store.acquire(id))
    }

    @Test fun corruptionOfPcmLengthDigestOrManifestInvalidatesCheckpoint() {
        for (mode in 0..2) {
            val id = ready()
            val dir = temp.root.walk().single { it.name == id }
            val file = dir.listFiles()!!.single { (it.extension == "pcm") == (mode != 2) }
            if (mode == 0) file.appendBytes(byteArrayOf(1)) else {
                val contents = file.readBytes()
                contents[contents.lastIndex]++
                file.writeBytes(contents)
            }
            assertNull(store.acquire(id))
            assertTrue(store.restore().isEmpty())
            store.cleanup()
            assertFalse(dir.exists())
        }
    }

    @Test fun unauthorizedIncompleteAndOversizedTracksAreNotReady() {
        assertThrows(IllegalArgumentException::class.java) { store.begin(listOf(one.copy(audio = false))) }
        store.begin(listOf(one)).use { job ->
            assertThrows(IllegalArgumentException::class.java) { job.beginTrack(8) }
            job.beginTrack(3)
            assertThrows(IllegalStateException::class.java) { job.published("file", "") }
            job.discardTrack()
            job.beginTrack(3)
            assertThrows(IllegalArgumentException::class.java) { job.write(ByteArray(4704)) }
            job.discardTrack()
            assertThrows(IllegalStateException::class.java) { job.commit("empty") }
        }
        assertTrue(store.restore().isEmpty())
    }

    @Test fun capacityRecheckedDuringWriteAndAcrossJobs() {
        var free = Long.MAX_VALUE
        val limited = VerificationJobStore(temp.root, maxBytes = 100000, availableBytes = { free })
        assertThrows(IOException::class.java) { limited.begin(listOf(one.copy(endLbaExclusive = 500))) }
        limited.begin(listOf(one)).use { job ->
            job.beginTrack(3)
            free = 0
            assertThrows(IOException::class.java) { job.write(bytes) }
        }
        ready()
        assertThrows(IOException::class.java) { VerificationJobStore(temp.root, maxBytes = 4704).begin(listOf(one)) }
    }

    @Test fun cancelDoesNotTouchOtherJobsOrPublishedOutput() {
        val old = ready()
        val output = temp.newFile("published.wav")
        var stop = false
        store.begin(listOf(one), cancellation = { stop }).use { job ->
            job.beginTrack(3)
            job.write(bytes)
            job.published(output.path, "ok")
            stop = true
            assertThrows(CancellationException::class.java) { job.commit("metadata") }
            assertTrue(store.cleanup().isEmpty())
        }
        assertEquals(listOf(old), store.restore())
        assertTrue(store.delete(old))
        assertTrue(output.exists())
        assertFalse(store.delete("../published.wav"))
    }

    @Test fun overlappingReadersAndIndependentWriterSurviveCleanup() {
        val id = ready()
        val first = store.acquire(id)!!
        val second = store.acquire(id)!!
        first.close()
        first.close()
        store.begin(listOf(two)).use { capture ->
            capture.beginTrack(8)
            capture.write(bytes)
            assertTrue(store.cleanup(Long.MAX_VALUE).isEmpty())
            assertFalse(store.delete(id))
            second.close()
            assertTrue(store.delete(id))
            capture.published("new", "ok")
            assertEquals(listOf(capture.commit("new disc")), store.restore())
        }
    }

    @Test fun overlappingLeaseWritersCannotReplaceAnotherOwnersBinding() {
        val id = ready()
        val first = store.acquire(id)!!
        val second = store.acquire(id)!!
        val start = java.util.concurrent.CountDownLatch(1)
        val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
        try {
            val attempts = listOf(first, second).mapIndexed { i, lease ->
                pool.submit<ByteArray?> {
                    start.await()
                    try { lease.accurateRipBinding(ByteArray(32) { (i + 1).toByte() }) }
                    catch (_: IllegalArgumentException) { null }
                }
            }
            start.countDown()
            val winner = attempts.mapNotNull { it.get(5, java.util.concurrent.TimeUnit.SECONDS) }.single()
            for (lease in listOf(first, second)) {
                assertArrayEquals(winner, lease.accurateRipBinding())
                assertArrayEquals(winner, lease.accurateRipBinding(winner.copyOf()))
                assertThrows(IllegalArgumentException::class.java) { lease.accurateRipBinding(ByteArray(32)) }
            }
            assertTrue(store.cleanup(Long.MAX_VALUE).isEmpty())
            store.acquire(id)!!.use { assertArrayEquals(winner, it.accurateRipBinding()) }
        } finally {
            pool.shutdownNow()
            first.close()
            second.close()
        }
        assertThrows(IllegalStateException::class.java) { first.accurateRipBinding() }
        assertTrue(store.delete(id))
    }

    @Test fun cancellationDuringRestoreReleasesPinWithoutDeletingEvidence() {
        val id = ready()
        var polls = 0
        assertThrows(CancellationException::class.java) { store.restore { ++polls > 1 } }
        assertEquals(listOf(id), store.restore())
        assertTrue(store.delete(id))
    }

    @Test fun changedLengthBeforeCommitDoesNotProduceCheckpoint() {
        store.begin(listOf(one)).use { capture ->
            capture.beginTrack(3)
            capture.write(bytes)
            capture.published("original", "ok")
            temp.root.walk().single { it.extension == "pcm" }.appendBytes(byteArrayOf(1))
            assertThrows(IOException::class.java) { capture.commit("broken") }
        }
        assertTrue(store.restore().isEmpty())
    }

    @Test fun interruptedJobWithoutCheckpointIsReclaimed() {
        val id = ready()
        val dir = temp.root.walk().single { it.name == id }
        dir.listFiles()!!.single { it.extension != "pcm" }.delete()
        assertTrue(store.restore().isEmpty())
        assertEquals(mapOf(id to true), store.cleanup())
    }
}
