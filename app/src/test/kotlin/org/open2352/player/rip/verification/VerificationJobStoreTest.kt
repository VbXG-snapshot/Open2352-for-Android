// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationTrack
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.AclEntry
import java.nio.file.attribute.AclEntryPermission
import java.nio.file.attribute.AclEntryType
import java.nio.file.attribute.AclFileAttributeView
import java.util.concurrent.CancellationException

/** Create the old envelope independently of the production codec. No retired algorithm is needed. */
internal fun java.io.File.bindHistoricalCheckpoint(expired: Boolean = false) {
    val body = readBytes().let { it.copyOf(it.size - 32) } + ByteArray(32) { 7 }
    java.nio.ByteBuffer.wrap(body).apply {
        putInt(2)
        val length = int
        position(position() + length)
        if (expired) putLong(1L)
    }
    writeBytes(body + java.security.MessageDigest.getInstance("SHA-256").digest(body))
}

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

    @Test fun retiredEnvelopeCannotBeUpgradedOrSilentlyRewrittenByOverlappingReaders() {
        val id = ready()
        val file = temp.root.resolve("verification-jobs/$id/checkpoint")
        assertEquals(1, java.nio.ByteBuffer.wrap(file.readBytes()).int)
        file.bindHistoricalCheckpoint()
        val original = file.readBytes()
        store.acquire(id)!!.use { first ->
            store.acquire(id)!!.use { second ->
                assertFalse(first.javaClass.declaredMethods.any { it.name.startsWith("accurateRipBinding") })
                assertTrue(store.cleanup(Long.MAX_VALUE).isEmpty())
                assertEquals(first.metadata, second.metadata)
                assertArrayEquals(original, file.readBytes())
            }
        }
        assertTrue(store.delete(id))
    }

    @Test fun damagedAndExpiredHistoricalCheckpointsNeverRestoreOrRemovePublishedAudio() {
        val output = temp.newFile("published.wav").apply { writeBytes(bytes) }
        for (expired in listOf(false, true)) {
            val id = store.begin(listOf(one)).use {
                it.beginTrack(one.number); it.write(bytes); it.published(output.path, "local"); it.commit("old")
            }
            val file = temp.root.resolve("verification-jobs/$id/checkpoint")
            file.bindHistoricalCheckpoint(expired)
            if (!expired) file.writeBytes(file.readBytes().apply { this[size - 33]++ })
            assertNull(store.acquire(id))
            assertTrue(store.restore().isEmpty())
            assertEquals(mapOf(id to true), store.cleanup())
            assertArrayEquals(bytes, output.readBytes())
        }
    }

    @Test fun failedVetoCreationBlocksLiveJobsButCannotPreventExpiry() {
        // A directory ACL can forbid creation without also forbidding deletion (unlike chmod).
        org.junit.Assume.assumeTrue(Files.getFileStore(temp.root.toPath()).supportsFileAttributeView(AclFileAttributeView::class.java))
        for (v2 in listOf(true, false)) {
            val id = ready()
            val dir = temp.root.resolve("verification-jobs/$id")
            val checkpoint = dir.resolve("checkpoint")
            val expiry = store.acquire(id)!!.use { lease ->
                if (v2) checkpoint.bindHistoricalCheckpoint() else dir.resolve("ar-binding").writeText("torn")
                val acl = Files.getFileAttributeView(dir.toPath(), AclFileAttributeView::class.java)
                val denyCreate = AclEntry.newBuilder().setType(AclEntryType.DENY).setPrincipal(acl.owner)
                    .setPermissions(AclEntryPermission.ADD_FILE).build()
                acl.acl = listOf(denyCreate) + acl.acl
                assertTrue(store.cleanup(lease.expiresAtMillis, verifyPcm = false).isEmpty())
                assertFalse(lease.canProcessIndependently())
                lease.expiresAtMillis
            }
            val original = checkpoint.readBytes()
            assertThrows(IOException::class.java) { store.acquire(id)?.close() }
            assertEquals(mapOf(id to false), store.cleanup(expiry - 1, verifyPcm = false))
            assertFalse(dir.resolve("independent-verification-required").exists())
            assertArrayEquals(original, checkpoint.readBytes())
            assertArrayEquals(bytes, dir.resolve("3.pcm").readBytes())
            assertEquals(mapOf(id to true), store.cleanup(expiry, verifyPcm = false))
            assertFalse(dir.exists())
        }
    }

    @Test fun anotherJobsExpiredCheckpointCannotAuthorizeDeletion() {
        val other = ready()
        val id = ready()
        val dir = temp.root.resolve("verification-jobs/$id")
        val checkpoint = dir.resolve("checkpoint")
        temp.root.resolve("verification-jobs/$other/checkpoint").copyTo(checkpoint, overwrite = true)
        checkpoint.bindHistoricalCheckpoint(expired = true)
        assertEquals(mapOf(id to false), store.cleanup(verifyPcm = false))
        assertFalse(dir.resolve("independent-verification-required").exists())
        assertArrayEquals(bytes, dir.resolve("3.pcm").readBytes())
        store.acquire(other)!!.close()
    }

    @Test fun expiredBindingNeedsNoVetoEvenWhenPublicationBlocksDeletion() {
        val id = ready()
        val dir = temp.root.resolve("verification-jobs/$id")
        dir.resolve("checkpoint").bindHistoricalCheckpoint(expired = true)
        val stage = dir.resolve("repair-pcm").apply { mkdir() }
        val reservation = stage.resolve("legacy").apply { writeText("unresolved") }
        val report = temp.newFolder("verification-reports").resolve("1_$id.txt").apply { writeText("original") }
        assertNull(store.acquire(id))
        assertEquals(mapOf(id to false), store.cleanup())
        assertFalse(dir.resolve("independent-verification-required").exists())
        assertArrayEquals(bytes, dir.resolve("3.pcm").readBytes())
        assertTrue(reservation.delete())
        assertEquals(mapOf(id to true), store.cleanup())
        assertEquals("original", report.readText())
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
