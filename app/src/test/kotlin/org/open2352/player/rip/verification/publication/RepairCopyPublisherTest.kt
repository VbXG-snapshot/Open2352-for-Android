// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.publication

import android.net.Uri
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.rip.*
import org.open2352.player.rip.secure.*
import org.open2352.player.rip.verification.bindHistoricalCheckpoint
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.ctdb.CtdbOracle
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.repair.CtdbRecovery
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.junit.rules.TemporaryFolder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class RepairCopyPublisherTest {
    @get:Rule val temp = TemporaryFolder()
    private val layout = VerificationDiscLayout(listOf(
        VerificationTrack(1, 0, 20, true), VerificationTrack(2, 20, 40, true)), 40)
    private val bytes = ByteArray(40 * 2352) { (it * 37).toByte() }
    private val files by lazy { (1..2).associateWith { n -> temp.newFile().apply {
        writeBytes(bytes.copyOfRange((n - 1) * 20 * 2352, n * 20 * 2352))
    } } }
    private val candidate = Ctdb.Entry(Ctdb.tocId(layout)!!, CRC32().apply {
        update(bytes, 10 * 2352, 20 * 2352)
    }.value, 2)
    private val request by lazy { RepairCopyRequest(layout, files, setOf(1, 2), candidate,
        eligibleCandidate = true, confirmed = true, format = RepairFormat.WAV) }
    private val gate = RipCommitGate()
    private val sourceLease = lazy { damagedLease() }
    @org.junit.After fun releaseLease() { if (sourceLease.isInitialized()) sourceLease.value.close() }
    private val directory by lazy { temp.newFolder() }
    private fun legacy() = RipOutputJob("Repaired", directory, directory, null)

    @Test fun recoveryStagesSeparateFilesAndPublishesOnlyAfterRecheck() {
        val clean = files.mapValues { (_, f) -> CompletedPcmAccess { f.inputStream() } }
        val syndrome = org.open2352.player.rip.verification.repair.CtdbRecovery.syndrome(layout, clean) { false }!!
        val first = files.getValue(1)
        val damaged = first.readBytes().apply { this[23520] = (this[23520].toInt() xor 42).toByte() }
        first.writeBytes(damaged)
        val scratch = temp.newFolder()
        val publisher = RepairCopyPublisher { legacy() }
        val store = org.open2352.player.rip.verification.VerificationJobStore(temp.newFolder())
        val id = store.begin(layout.tracks).use { capture ->
            for (track in layout.tracks) {
                capture.beginTrack(track.number)
                capture.write(files.getValue(track.number).readBytes())
                capture.published("original", "ok")
            }
            capture.commit(metadata)
        }
        store.acquire(id)!!.use { lease ->
            assertThrows(IllegalArgumentException::class.java) {
                publisher.recoverAndPublish(lease, layout, candidate, syndrome, false, scratch, RepairFormat.WAV, gate)
            }
            val result = publisher.recoverAndPublish(lease, layout, candidate, syndrome, true, scratch, RepairFormat.WAV, gate)
            assertNull(result.failure)
            assertEquals(2, result.outputs.size)
            assertArrayEquals(bytes.copyOfRange(0, damaged.size), result.outputs.getValue(1).legacyFile!!.readBytes().copyOfRange(44, 44 + damaged.size))
            assertArrayEquals(damaged, lease.tracks.first().pcm.open().use { it.readBytes() })
        }
        assertTrue(scratch.list()!!.isEmpty())
    }

    private val metadata = "v=1;generation=7;ar=false;ctdb=true;offset=unknown;mode=SafeLocalConsistency;" +
        "policy=AllowLocalConsistency;source=original;failed=0;layout=1:16:0|2:16:20|170:16:40"
    private val syndrome by lazy {
        CtdbRecovery.syndrome(layout, files.mapValues { (_, f) -> CompletedPcmAccess { f.inputStream() } }) { false }!!
    }
    private val scratch by lazy { temp.newFolder() }
    private val root by lazy { temp.newFolder() }

    private fun damagedLease(manifest: String = metadata): VerificationJobStore.Lease {
        val store = VerificationJobStore(root)
        val id = store.begin(layout.tracks).use { capture ->
            for ((number, file) in files) {
                capture.beginTrack(number)
                val pcm = file.readBytes()
                if (number == 1) pcm[23520] = (pcm[23520].toInt() xor 42).toByte()
                capture.write(pcm)
                capture.published(file.absolutePath, "ok")
            }
            capture.commit(manifest)
        }
        return store.acquire(id)!!
    }

    private fun oracleLease(v: CtdbOracle.Vector): VerificationJobStore.Lease {
        val store = VerificationJobStore(root)
        val image = v.damaged()
        val id = store.begin(CtdbOracle.layout.tracks).use { capture ->
            for (track in CtdbOracle.layout.tracks) {
                capture.beginTrack(track.number)
                capture.write(image.copyOfRange(track.beginLba * 2352, track.endLbaExclusive * 2352))
                capture.published("original-${track.number}", "ok")
            }
            capture.commit(metadata.substringBefore("layout=") + "layout=1:16:0|2:16:303|170:16:601")
        }
        return store.acquire(id)!!
    }

    @Config(sdk = [21, 22, 23, 24, 25, 29, 37])
    @Test fun legacyShiftedRepairsPublishReverifiedWavAndFlacAndPreserveEdges() {
        for ((offset, format) in listOf(6 to RepairFormat.WAV, -6 to RepairFormat.FLAC)) {
            val v = CtdbOracle.vectors.single { it.offset == offset }
            val disc = CtdbOracle.layout
            val reference = CtdbRecovery.syndrome(disc, CtdbOracle.pcm(CtdbOracle.image()), offset) { false }!!
            val entry = Ctdb.Entry(Ctdb.tocId(disc)!!, v.crc, 68, 72)
            val destination = temp.newFolder()
            val publisher = RepairCopyPublisher { RipOutputJob(it, destination, destination, null) }
            oracleLease(v).use { lease ->
                val result = publisher.recoverAndPublish(lease, disc, entry, reference, true, scratch, format, gate,
                    offsetFrames = offset, recordId = 72, xmlStride = 5880, npar = 8, locator = v.locator, trackCrcs = v.tracks)
                assertNull(result.failure)
                assertEquals(2, result.outputs.size)
                val checked = result.verification!!
                assertEquals(5, checked.patches.size)
                assertEquals(v.tracks, checked.trackCrcs)
                assertEquals(offset, checked.offsetFrames)
                assertEquals(v.crc, checked.afterCrc)
                assertNotEquals(v.crc, checked.beforeCrc)
                assertEquals(23520L + offset * 4, checked.startByte)
                assertEquals(59L * 23520 + offset * 4, checked.endExclusive)
                for (track in disc.tracks) {
                    val n = track.number
                    val out = result.outputs.getValue(n).legacyFile!!.readBytes()
                    val pcm = CtdbOracle.image().copyOfRange(track.beginLba * 2352, track.endLbaExclusive * 2352)
                    if (format == RepairFormat.WAV) assertArrayEquals(pcm, out.copyOfRange(44, 44 + pcm.size))
                    else assertArrayEquals(MessageDigest.getInstance("MD5").digest(pcm), out.copyOfRange(26, 42))
                    assertArrayEquals(CtdbOracle.pcm(v.damaged()).getValue(n).open().use { it.readBytes() },
                        lease.tracks[n - 1].pcm.open().use { it.readBytes() })
                }
            }
            assertTrue(scratch.list()!!.isEmpty())
        }
    }

    @Config(sdk = [21, 22])
    @Test fun legacyAmbiguousRenameReconcilesFirstTrackAndPublishesOnlyTheRemainder() {
        val id = damagedLease().use { it.jobId }
        val job = File(root, "verification-jobs/$id")
        fun retry(allocate: (String) -> RipOutputJob) = VerificationJobStore(root).acquire(id)!!.use { lease ->
            RepairCopyPublisher(allocate).recoverAndPublish(lease, layout, candidate, syndrome, true,
                root, RepairFormat.WAV, RipCommitGate())
        }
        val unrelated = File(directory, "02-repaired.wav").apply { writeText("not ours") }
        val first = retry { legacy() }
        assertNotNull(first.failure)
        assertEquals(setOf(1), first.outputs.keys)
        val track = first.outputs.getValue(1).legacyFile!!
        val bytes = track.readBytes()
        // Recreate death after the first public rename, before recording its receipt.
        val receipt = File(job, "repair-1.done")
        val intent = File(job, "repair-1.intent")
        assertTrue(receipt.renameTo(intent))
        RepairPublicationJournal.sweep(root)
        val unavailable = File(directory, "unavailable.wav")
        assertTrue(track.renameTo(unavailable))
        val refused = retry { throw AssertionError("unresolved rename must not allocate") }
        assertNotNull(refused.failure)
        assertTrue(refused.outputs.isEmpty())
        assertTrue(intent.isFile)
        assertTrue(unavailable.renameTo(track))

        val remaining = temp.newFolder()
        val resumed = retry { RipOutputJob(it, remaining, remaining, null) }
        assertNull(resumed.failure)
        assertEquals(first.outputs[1], resumed.outputs[1])
        assertEquals(File(remaining, "02-repaired.wav"), resumed.outputs.getValue(2).legacyFile)
        assertEquals(listOf("02-repaired.wav"), remaining.list()!!.toList())
        assertArrayEquals(bytes, track.readBytes())
        assertEquals("not ours", unrelated.readText())
        assertTrue(receipt.isFile)
        assertFalse(intent.exists())
        assertFalse(File(job, "repair-pcm").exists())
        assertEquals(resumed.outputs, retry { throw AssertionError("already published") }.outputs)
    }

    @Test fun rejectedOffsetIdentityAndTrackEvidenceCannotAllocate() {
        val v = CtdbOracle.vectors.single { it.offset == 6 }
        val disc = CtdbOracle.layout
        val reference = CtdbRecovery.syndrome(disc, CtdbOracle.pcm(CtdbOracle.image()), v.offset) { false }!!
        val entry = Ctdb.Entry(Ctdb.tocId(disc)!!, v.crc, 68, 72)
        var allocations = 0
        val publisher = RepairCopyPublisher { allocations++; legacy() }
        oracleLease(v).use { lease ->
            fun attempt(id: Long = 72, offset: Int = 6, tracks: List<Long>? = v.tracks,
                        locator: ByteArray? = v.locator, stride: Int = 5880) = publisher.recoverAndPublish(
                lease, disc, entry, reference, true, scratch, RepairFormat.WAV, gate,
                offsetFrames = offset, recordId = id, xmlStride = stride, locator = locator, trackCrcs = tracks)
            assertThrows(IllegalArgumentException::class.java) { attempt(id = 73) }
            assertThrows(IllegalArgumentException::class.java) { attempt(stride = 11760) }
            assertThrows(IllegalArgumentException::class.java) { attempt(offset = -6) }
            assertThrows(IllegalArgumentException::class.java) { attempt(locator = null) }
            assertThrows(IllegalArgumentException::class.java) { attempt(locator = v.locator.apply { this[11]++ }) }
            assertThrows(IllegalArgumentException::class.java) { attempt(tracks = v.tracks.take(1)) }
            assertThrows(IllegalArgumentException::class.java) { attempt(tracks = listOf(-1, v.track2)) }
            assertNotNull(attempt(tracks = listOf(v.track1, v.track2 xor 1)).failure)
            assertEquals(0, allocations)
            val absent = attempt(tracks = null)
            assertNull(absent.failure)
            assertNull(absent.verification!!.trackCrcs)
            assertEquals(1, allocations)
        }
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test fun closedCopyMustStillMatchOriginalOutsidePatchesAndFullTargetSyndrome() {
        val originals = files.mapValues { (_, file) -> MessageDigest.getInstance("SHA-256").digest(file.readBytes()) }
        val target = syndrome
        val closed = files.mapValues { (_, file) -> CompletedPcmAccess { file.inputStream() } }
        fun check(reference: ByteArray) = verifyClosedRepair(layout, closed, 0, reference, null, originals,
            emptyList(), VerificationCancellation { false })
        check(target)
        assertThrows(IllegalArgumentException::class.java) { check(target.copyOf().apply { this[35]++ }) }
        files.getValue(1).apply { writeBytes(readBytes().apply { this[0]++ }) }
        assertThrows(IllegalArgumentException::class.java) { check(target) }
    }

    @Test fun changedUnprotectedEdgeAfterAcquisitionRejectsWholeDiscBeforeAllocation() {
        var allocated = false
        val publisher = RepairCopyPublisher { allocated = true; legacy() }
        damagedLease().use { lease ->
            val last = File(root, "verification-jobs/${lease.jobId}/2.pcm")
            val changed = last.readBytes().apply { this[lastIndex] = (last().toInt() xor 1).toByte() }
            last.writeBytes(changed)
            assertThrows(IOException::class.java) {
                publisher.recoverAndPublish(lease, layout, candidate, syndrome, true, scratch, RepairFormat.WAV, gate)
            }
            assertArrayEquals(changed, last.readBytes())
        }
        assertFalse(allocated)
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test fun recoveryRequiresOriginalCompleteJobWithCapturedLayoutAndPermission() {
        val publisher = RepairCopyPublisher { error("Unauthorized allocation") }
        for (invalid in listOf("original", metadata.replace("source=original", "source=derived"),
            metadata.replace("ctdb=true", "ctdb=false"), metadata.replace("failed=0", "failed=1"),
            metadata.replace("170:16:40", "170:16:41"), metadata.replace("2:16:20", "2:20:20"),
            metadata.replace("2:16:20", "2:16:21"), "$metadata;ctdb=true")) {
            damagedLease(invalid).use { lease ->
                assertThrows(IllegalArgumentException::class.java) {
                    publisher.recoverAndPublish(lease, layout, candidate, syndrome, true, scratch, RepairFormat.WAV, gate)
                }
            }
        }
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Config(sdk = [21, 22, 23, 24, 25, 29, 37])
    @Test fun legacyBindingCannotBeBypassedUsingAnEarlierLeaseOrByLosingTheEvidence() {
        val before = files.mapValues { it.value.readBytes() }
        damagedLease().use { lease ->
            val checkpoint = File(root, "verification-jobs/${lease.jobId}/checkpoint")
            val original = checkpoint.readBytes()
            checkpoint.bindHistoricalCheckpoint()
            val bound = checkpoint.readBytes()
            fun reject(current: VerificationJobStore.Lease) {
                val failure = assertThrows(IllegalArgumentException::class.java) {
                    RepairCopyPublisher { legacy() }.recoverAndPublish(current, layout, candidate, syndrome, true,
                        scratch, RepairFormat.WAV, gate)
                }
                assertTrue(failure.message, failure.message.orEmpty().contains("旧任务"))
            }
            reject(lease)
            VerificationJobStore(root).acquire(lease.jobId)!!.use { current ->
                reject(current)
                assertArrayEquals(bound, checkpoint.readBytes())
                checkpoint.writeBytes(original)
                reject(current)
            }
        }
        files.forEach { (n, file) -> assertArrayEquals(before[n], file.readBytes()) }
        assertTrue(directory.list()!!.isEmpty() && scratch.list()!!.isEmpty())
    }

    @Config(sdk = [21, 22, 23, 24, 25, 29, 37])
    @Test fun legacyBindingAppearingAtAllocationVetoesTheFinalPublication() {
        damagedLease().use { lease ->
            val veto = File(root, "verification-jobs/${lease.jobId}/ar-required")
            val publisher = RepairCopyPublisher { veto.writeBytes(ByteArray(32)); legacy() }
            val result = publisher.recoverAndPublish(lease, layout, candidate, syndrome, true, scratch, RepairFormat.WAV, gate)
            assertTrue(result.failure?.message.orEmpty().contains("旧任务"))
            assertTrue(result.outputs.isEmpty())
            assertTrue(directory.list()!!.isEmpty())
        }
    }

    @Test fun recoveryPublishesFlacOfCorrectedPcmWithoutChangingOriginals() {
        damagedLease().use { lease ->
            val before = lease.tracks.map { it.pcm.open().use { input -> input.readBytes() } }
            val result = RepairCopyPublisher { legacy() }.recoverAndPublish(
                lease, layout, candidate, syndrome, true, scratch, RepairFormat.FLAC, gate)
            assertNull(result.failure)
            assertFalse(result.cancelled)
            assertEquals(files.keys, result.outputs.keys)
            for ((n, output) in result.outputs) {
                val flac = output.legacyFile!!.readBytes()
                assertEquals("fLaC", String(flac, 0, 4))
                assertArrayEquals(MessageDigest.getInstance("MD5").digest(files.getValue(n).readBytes()),
                    flac.copyOfRange(26, 42))
                assertArrayEquals(before[n - 1], lease.tracks[n - 1].pcm.open().use { it.readBytes() })
            }
        }
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test fun cancellationBeforeRecoveryAndAtAllocationNeverPublishes() {
        damagedLease().use { lease ->
            val cancelled = RipCommitGate().apply { cancel() }
            val publisher = RepairCopyPublisher { gate.cancel(); legacy() }
            assertThrows(CancellationException::class.java) {
                publisher.recoverAndPublish(lease, layout, candidate, syndrome, true, scratch, RepairFormat.WAV, cancelled)
            }
            assertFalse(gate.isCancelled())
            val result = publisher.recoverAndPublish(lease, layout, candidate, syndrome, true, scratch, RepairFormat.WAV, gate)
            assertTrue(result.cancelled)
            assertNull(result.failure)
            assertTrue(result.outputs.isEmpty())
        }
        assertTrue(directory.list()!!.isEmpty())
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test fun rejectsBeforeAllocation() {
        var allocated = false
        val publisher = RepairCopyPublisher { allocated = true; legacy() }
        for (invalid in listOf(request.copy(confirmed = false), request.copy(eligibleCandidate = false),
            request.copy(allowedTracks = setOf(1)), request.copy(repaired = files - 2),
            request.copy(repaired = files + (3 to files.getValue(1))),
            request.copy(candidate = Ctdb.Entry("other", candidate.crc32, 1)),
            request.copy(candidate = Ctdb.Entry(candidate.tocId, candidate.crc32 xor 1, 2)))) {
            assertNotNull(publisher.publish(invalid, gate, sourceLease.value).failure)
        }
        files.getValue(2).appendBytes(byteArrayOf(0))
        assertNotNull(publisher.publish(request, gate, sourceLease.value).failure)
        gate.cancel()
        assertTrue(publisher.publish(request, gate, sourceLease.value).cancelled)
        assertFalse(allocated)
    }

    @Config(sdk = [21, 22, 23, 24, 25, 29, 37])
    @Test fun legacyWavAndCtdbPreserveInputs() {
        val result = RepairCopyPublisher { legacy() }.publish(request, gate, sourceLease.value)
        assertNull(result.failure)
        assertEquals(files.keys, result.outputs.keys)
        result.outputs.forEach { (n, output) ->
            val wav = output.legacyFile!!.readBytes()
            assertEquals("RIFF", String(wav, 0, 4))
            assertArrayEquals(files.getValue(n).readBytes(), wav.copyOfRange(44, 44 + 20 * 2352))
        }
        assertEquals(2, directory.list()!!.size)
    }

    @Config(sdk = [21, 22, 23, 24, 25, 29, 37])
    @Test fun legacyCollisionAndChangedInputNeverReplaceOriginal() {
        val original = File(directory, "01-repaired.wav").apply { writeText("original") }
        assertNotNull(RepairCopyPublisher { legacy() }.publish(request, gate, sourceLease.value).failure)
        assertEquals("original", original.readText())
        assertEquals(1, directory.list()!!.size)
        original.delete()
        val changed = RepairCopyPublisher {
            files.getValue(1).writeBytes(ByteArray(20 * 2352)); legacy()
        }.publish(request, gate, sourceLease.value)
        assertNotNull(changed.failure)
        assertTrue(directory.list()!!.isEmpty())
    }

    @Test fun modernFlacCopyCancellationAndFailureCleanOnlyPendingTrack() {
        for (cancel in listOf(true, false)) {
            val localGate = RipCommitGate()
            val staging = temp.newFolder()
            val committed = mutableListOf<Uri>()
            val deleted = mutableListOf<Uri>()
            var number = 0
            val store = object : AudioPublication {
                override fun insert(name: String, mime: String, relativePath: String): Uri {
                    assertEquals("audio/flac", mime)
                    return Uri.parse("content://media/${++number}")
                }
                override fun copy(source: File, uri: Uri, cancelled: () -> Boolean) {
                    val data = source.readBytes()
                    assertEquals("fLaC", String(data, 0, 4))
                    assertArrayEquals(MessageDigest.getInstance("MD5").digest(files.getValue(number).readBytes()),
                        data.copyOfRange(26, 42))
                    if (number == 2) {
                        if (cancel) localGate.cancel() else throw IOException("copy")
                    }
                }
                override fun commit(uri: Uri) { committed.add(uri) }
                override fun delete(uri: Uri) { deleted.add(uri) }
            }
            val result = RepairCopyPublisher { RipOutputJob("Repaired", staging, null, store) }
                .publish(request.copy(format = RepairFormat.FLAC), localGate, sourceLease.value)
            assertEquals(cancel, result.cancelled)
            assertEquals(!cancel, result.failure != null)
            assertEquals(setOf(1), result.outputs.keys)
            assertEquals(listOf(Uri.parse("content://media/1")), committed)
            assertEquals(listOf(Uri.parse("content://media/2")), deleted)
            assertFalse(staging.exists())
        }
    }
}
