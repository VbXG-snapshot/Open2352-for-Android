// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executor
import kotlin.io.encoding.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.RipOutputJob
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationOffset
import org.open2352.player.rip.verification.accuraterip.AccurateRip
import org.open2352.player.rip.verification.ctdb.*
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.rip.verification.publication.RepairCopyPublisher
import org.open2352.player.rip.verification.publication.RepairFormat
import org.open2352.player.rip.verification.repair.CtdbRecovery

/** Synthetic references and a recording in-memory transport, including for direct retries. */
class AccurateRipEvidenceTest {
    @get:Rule val temp = TemporaryFolder()
    private val root get() = temp.root
    private val store get() = VerificationJobStore(root)
    private val layout = "1:16:0|2:16:300|170:16:601"
    private val original = java.util.Random(2352).let { rng -> directDisc.tracks.associate { track ->
        track.number to ByteArray((track.endLbaExclusive - track.beginLba) * 2352).also(rng::nextBytes)
    } }
    private val sources = original.mapValues { (_, bytes) -> CompletedPcmAccess { bytes.inputStream() } }
    private val matrix by lazy { CtdbRecovery.syndrome(directDisc, sources, 6) { false }!! }
    private val xml by lazy {
        val crc = Ctdb.checksum(directDisc, sources, 6) { false }!!.toString(16).padStart(8, '0')
        val locator = Base64.encode(ByteArray(16) { matrix[it / 2 * 23520 + it % 2] })
        directXml(directRecord(17, 68, """stride="5880" npar="8" syndrome="$locator" hasparity="/parity/17.bin""""))
            .replace("e4271471", crc)
    }
    private val sent = mutableListOf<String>()
    private val client = offlineClient(recovery = true, now = System::currentTimeMillis) { url ->
        sent += url.path
        when (url.path) {
            "/lookup2.php" -> OfflineHttps(url, bytes = xml.toByteArray())
            "/parity/17.bin" -> OfflineHttps(url, bytes = matrix, headers = mapOf("Content-Length" to matrix.size.toString()))
            else -> error("Unexpected request: $url")
        }
    }
    private val inline = Executor { it.run() }
    private val consent = CtdbDirectConsent({ root }, true, true, CtdbLookupRepository(client, inline), inline, { true })
    private fun workflow(refs: LocalReferences? = null) = CtdbDirectWorkflow(consent, CtdbRecoveryDownload(client), refs)
    private var allocations = 0
    private val publisher = RepairCopyPublisher {
        allocations++
        val out = temp.newFolder()
        RipOutputJob("copy", out, out, null)
    }

    private fun capture(offset: String = "-3", ar: Boolean = true, full: Boolean = true): String {
        val selection = if (full) directDisc.tracks else directDisc.tracks.take(1)
        return store.begin(selection).use { sink ->
            for (track in selection) {
                sink.beginTrack(track.number)
                sink.write(original.getValue(track.number).copyOf().also { it[it.size / 2]++ })
                sink.published("original-${track.number}.wav", "local")
            }
            consent.access()?.let { CtdbDirectStateV1.bind(root, sink, layout, it.revision, CtdbQueryStatus.PENDING) }
            sink.commit("v=1;source=original;mode=SafeLocalConsistency;offset=$offset;ar=$ar;ctdb=true;failed=0;layout=$layout")
        }
    }

    private fun dbar(matches: Boolean = false) = ByteBuffer.allocate(31).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(2).putInt(901).putInt(2404).putInt(0x08000802)
        for (n in 1..2) {
            val crc = if (matches) AccurateRip.checksum(directDisc, n, sources, VerificationOffset.Known(-3)) { false }!!.v2 else 0L
            put(5).putInt(crc.toInt()).putInt(0x73737373)
        }
    }.array()

    private fun LocalReferences.import(id: String, data: ByteArray = dbar()) =
        compare(id, VerificationDatabase.ACCURATE_RIP, data.inputStream()) { false }
    private fun LocalReferences.manual(id: String): String {
        val candidate = compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }.candidates.single()
        return repair(id, candidate, matrix.inputStream(), true, RepairFormat.WAV, publisher, RipCommitGate())
    }

    private fun directCapture(): String {
        consent.commit(CtdbDirectChoice.confirmed(CtdbLocalChoices(true, true, true)))!!
        val id = capture()
        assertFalse(VerificationQueue(root).drainDirect({ false }, workflow()))
        assertEquals(listOf("/lookup2.php"), sent)
        sent.clear()
        return id
    }

    private fun blockedBeforeDownload(offer: CtdbVerdict.Offer, reason: String, refs: LocalReferences? = null) {
        val progress = mutableListOf<CtdbVerdict.Phase>()
        val failed = workflow(refs).repair(offer, publisher, progress = progress::add)
        assertEquals(CtdbVerdict.Phase.FAILED, failed.phase)
        assertTrue(progress.isEmpty())
        assertTrue(sent.isEmpty())
        assertEquals(0, allocations)
        assertTrue(failed.outputs.isEmpty())
        assertTrue(failed.details, failed.details.contains("AccurateRip") && failed.details.contains(reason))
        val saved = workflow().read(failed.jobId)!!
        assertEquals(failed.describe(), saved.describe())
        val history = VerificationQueue(root).entries().first()
        assertEquals(failed.jobId, history.id)
        assertTrue(history.text.contains(saved.describe()))
        assertFalse(history.text.contains(root.path) || history.text.contains("ar-binding") || history.text.contains("/parity/"))
    }

    @Test fun headlessRestartRequiresOriginalDbarAndFreshConfirmationBeforeDownload() {
        val id = directCapture()
        val records = dbar() + dbar(matches = true)
        LocalReferences(root).import(id, records)
        val stale = workflow().read(id)!!.offer(17, RepairFormat.WAV)
        blockedBeforeDownload(stale, "重新导入")
        val refs = LocalReferences(root)
        refs.import(id, records)
        assertThrows(IllegalStateException::class.java) { workflow(refs).repair(stale, publisher) }
        assertTrue(sent.isEmpty())
        val retry = workflow(refs).read(id)!!.offer(17, RepairFormat.WAV)
        val repaired = workflow(refs).repair(retry, publisher)
        assertEquals(CtdbVerdict.Phase.PUBLISHED, repaired.phase)
        assertTrue(repaired.details.contains("AccurateRip 离线复验匹配"))
        assertEquals(listOf("/parity/17.bin"), sent)
        assertEquals(1, allocations)
    }

    @Test fun missingAndCorruptMarkersBlockHeadlessAndCachedRepairsBeforeDownload() {
        val id = directCapture()
        val refs = LocalReferences(root)
        refs.import(id, dbar(matches = true))
        val marker = File(folder(id), "ar-binding")
        marker.writeText("invalid")
        blockedBeforeDownload(workflow().read(id)!!.offer(17, RepairFormat.WAV), "损坏")
        assertTrue(marker.delete())
        blockedBeforeDownload(workflow().read(id)!!.offer(17, RepairFormat.WAV), "损坏", refs)
        val reason = workflow().read(id)!!.details
        assertTrue(refs.manual(id).contains(reason))
        assertEquals(0, allocations)
        assertTrue(sent.isEmpty())
    }

    @Test fun losingBothSidecarsAfterAnIndependentRejectionCannotAuthorizeAHeadlessRetry() {
        val id = directCapture()
        val refs = LocalReferences(root)
        refs.import(id)
        val initial = workflow(refs).repair(workflow().read(id)!!.offer(17, RepairFormat.WAV), publisher)
        assertEquals(CtdbVerdict.Phase.FAILED, initial.phase)
        assertEquals(listOf("/parity/17.bin"), sent)
        assertEquals(0, allocations)
        sent.clear()
        for (name in listOf("ar-required", "ar-binding")) assertTrue(File(folder(id), name).delete())
        assertEquals(listOf(id), store.restore())
        blockedBeforeDownload(initial.offer(17, RepairFormat.WAV), "损坏")
        val restarted = LocalReferences(root)
        assertTrue(restarted.manual(id).contains("损坏"))
        assertTrue(restarted.import(id, dbar(matches = true)).text.contains("损坏"))
        blockedBeforeDownload(workflow().read(id)!!.offer(17, RepairFormat.WAV), "损坏", restarted)
    }

    @Test fun intactCheckpointAllowsOnlyExactReimportAndFreshConfirmationAfterBothFilesAreLost() {
        val id = directCapture()
        val originalFile = dbar(matches = true)
        LocalReferences(root).import(id, originalFile)
        sidecars(id).forEach { assertTrue(it.delete()) }
        val stale = workflow().read(id)!!.offer(17, RepairFormat.WAV)
        blockedBeforeDownload(stale, "损坏")
        val restarted = LocalReferences(root)
        restarted.import(id, originalFile)
        assertThrows(IllegalStateException::class.java) { workflow(restarted).repair(stale, publisher) }
        assertTrue(sent.isEmpty())
        val result = workflow(restarted).repair(workflow().read(id)!!.offer(17, RepairFormat.WAV), publisher)
        assertEquals(CtdbVerdict.Phase.PUBLISHED, result.phase)
        assertTrue(result.details.contains("AccurateRip 离线复验匹配"))
        assertEquals(listOf("/parity/17.bin"), sent)
        assertEquals(1, allocations)
    }

    @Test fun olderLeaseAndMigratedV1CheckpointCannotMissTheRequirement() {
        val id = capture()
        val file = File(folder(id), "checkpoint")
        val v1 = file.readBytes()
        assertEquals(1, ByteBuffer.wrap(v1).int)
        val refs = LocalReferences(root)
        store.acquire(id)!!.use { before ->
            refs.import(id)
            val upgraded = file.readBytes()
            assertEquals(2, ByteBuffer.wrap(upgraded).int)
            assertEquals(v1.size + 32, upgraded.size)
            assertArrayEquals(v1.copyOfRange(4, v1.size - 32), upgraded.copyOfRange(4, upgraded.size - 64))
            val reopened = store.acquire(id)!!
            reopened.use {
                assertEquals(before.metadata, it.metadata)
                assertEquals(before.tracks.map { t -> t.sha256 }, it.tracks.map { t -> t.sha256 })
            }
            // Simulate a capture created before checkpoint anchoring, with the old valid pair.
            file.writeBytes(v1)
            assertThrows(AccurateRipEvidenceException::class.java) { LocalReferences(root).accurateRipFor(id) }
            assertArrayEquals(upgraded, file.readBytes())
            sidecars(id).forEach { assertTrue(it.delete()) }
            assertThrows(AccurateRipEvidenceException::class.java) { LocalReferences(root).accurateRipFor(before) }
            assertTrue(store.cleanup(Long.MAX_VALUE).isEmpty())
            assertFalse(store.delete(id))
        }
        assertEquals(listOf(id), store.restore())
    }

    @Test fun validPairForAnotherFileOnTheSameCaptureCannotOverrideTheRetainedCheckpoint() {
        val id = capture()
        val checkpoint = File(folder(id), "checkpoint")
        val original = checkpoint.readBytes()
        LocalReferences(root).import(id)
        val anchored = checkpoint.readBytes()
        // Produce independently valid markers for the exact same job, offset and PCM, then
        // restore the real bound checkpoint. The markers alone would accept this other dBAR.
        sidecars(id).forEach { assertTrue(it.delete()) }
        checkpoint.writeBytes(original)
        val other = LocalReferences(root)
        other.import(id, dbar(matches = true))
        checkpoint.writeBytes(anchored)
        assertTrue(other.manual(id).contains("损坏"))
        assertTrue(LocalReferences(root).import(id, dbar(matches = true)).text.contains("损坏"))
        assertEquals(0, allocations)
        assertArrayEquals(anchored, checkpoint.readBytes())
    }

    @Test fun failedUpgradeLeavesOriginalCheckpointAndPublishedTracksReadable() {
        val id = capture()
        val file = File(folder(id), "checkpoint")
        val old = file.readBytes()
        val limited = VerificationJobStore(root, availableBytes = { 0L })
        limited.acquire(id)!!.use { lease ->
            assertThrows(java.io.IOException::class.java) { AccurateRipEvidenceStore(root).remember(lease, dbar(), true) }
            assertArrayEquals(old, file.readBytes())
            assertTrue(sidecars(id).isEmpty())
        }
        assertEquals(listOf(id), store.restore())
        val refs = LocalReferences(root)
        refs.import(id)
        assertNotNull(refs.accurateRipFor(id))
    }

    @Test fun interruptedStagingKeepsTheOriginalCheckpointButVetoesRepair() {
        val id = directCapture()
        val file = File(folder(id), "checkpoint")
        val old = file.readBytes()
        val part = File(folder(id), "ar-checkpoint.part")
        // Model a previous writer interrupted between reserving space and replacing the file.
        val interrupted = VerificationJobStore(root, availableBytes = {
            part.writeBytes(old.copyOf(9))
            Long.MAX_VALUE
        })
        interrupted.acquire(id)!!.use { lease ->
            assertThrows(java.io.IOException::class.java) { AccurateRipEvidenceStore(root).remember(lease, dbar(), true) }
        }
        assertArrayEquals(old, file.readBytes())
        assertArrayEquals(old.copyOf(9), part.readBytes())
        assertEquals(listOf(id), store.restore())
        blockedBeforeDownload(workflow().read(id)!!.offer(17, RepairFormat.WAV), "损坏")
        assertEquals(true, store.cleanup(Long.MAX_VALUE)[id])
        assertFalse(folder(id).exists())
    }

    @Test fun truncatedOrCorruptBoundCheckpointCannotFallBackToAnOptionalCheck() {
        val id = capture()
        val file = File(folder(id), "checkpoint")
        val v1 = file.readBytes()
        LocalReferences(root).import(id)
        val bound = file.readBytes()
        assertFalse(v1.contentEquals(bound))
        val payload = bound.copyOf(bound.size - 64)
        val incomplete = payload + java.security.MessageDigest.getInstance("SHA-256").digest(payload)
        for (broken in listOf(bound.copyOf().also { it[it.size - 33]++ }, incomplete)) {
            file.writeBytes(broken)
            assertNull(store.acquire(id))
        }
        file.writeBytes(bound)
        assertEquals(listOf(id), store.restore())
    }

    @Test fun headlessRepairWithoutAnImportedReferenceDoesNotRequireOne() {
        val id = directCapture()
        val result = workflow().repair(workflow().read(id)!!.offer(17, RepairFormat.WAV), publisher)
        assertEquals(CtdbVerdict.Phase.PUBLISHED, result.phase)
        assertFalse(result.details.contains("AccurateRip"))
        assertEquals(listOf("/parity/17.bin"), sent)
        assertEquals(1, allocations)
    }

    @Test fun repairUsesTheCheckObtainedBeforeTheDownloadEvenAfterCacheEviction() {
        val id = directCapture()
        val refs = LocalReferences(root)
        refs.import(id, dbar(matches = true))
        val offer = workflow().read(id)!!.offer(17, RepairFormat.WAV)
        val result = workflow(refs).repair(offer, publisher) { phase ->
            if (phase == CtdbVerdict.Phase.DOWNLOADING) repeat(2) { refs.import(capture()) }
        }
        assertThrows(AccurateRipEvidenceException::class.java) { refs.accurateRipFor(id) }
        assertEquals(CtdbVerdict.Phase.PUBLISHED, result.phase)
        assertTrue(result.details.contains("AccurateRip 离线复验匹配"))
    }

    @Test fun directRetryAfterRecreationCannotPublishPreviouslyRejectedCopy() {
        val id = directCapture()
        val refs = LocalReferences(root)
        fun retry(local: LocalReferences): CtdbVerdict = workflow(local).run {
            repair(read(id)!!.offer(17, RepairFormat.WAV), publisher)
        }
        refs.import(id)
        assertEquals(CtdbVerdict.Phase.FAILED, retry(refs).phase)
        assertEquals(listOf("/parity/17.bin"), sent)
        sent.clear()
        val restarted = LocalReferences(root)
        blockedBeforeDownload(workflow().read(id)!!.offer(17, RepairFormat.WAV), "重新导入", restarted)
        restarted.import(id)
        assertEquals(CtdbVerdict.Phase.FAILED, retry(restarted).phase)
        assertEquals(0, allocations)
        assertEquals(listOf("/parity/17.bin"), sent)
    }

    @Test fun secondJobNeverReplacesOrBorrowsTheFirstJobsPressings() {
        val a = capture()
        val b = capture()
        val refs = LocalReferences(root)
        refs.import(a)
        assertNull(refs.accurateRipFor(b))
        refs.import(b, dbar() + dbar(matches = true))
        assertFalse(refs.manual(a).contains("已发布 WAV"))
        assertEquals(0, allocations)
        assertTrue(refs.manual(b).contains("AccurateRip 复验匹配"))
        assertEquals(1, allocations)
        assertTrue(sent.isEmpty())
    }

    @Test fun manualRetryRequiresOriginalFileAfterRecreationAndRechecksIt() {
        val id = capture()
        val records = dbar() + dbar(matches = true)
        LocalReferences(root).import(id, records)
        val restarted = LocalReferences(root)
        val missing = restarted.manual(id)
        assertTrue(missing, missing.contains("AccurateRip") && missing.contains("重新导入"))
        assertEquals(0, allocations)
        restarted.import(id, records)
        val result = restarted.manual(id)
        assertTrue(result, result.contains("AccurateRip 复验匹配") && result.contains("已发布 WAV"))
        assertEquals(1, allocations)
        assertTrue(sent.isEmpty())
    }

    private fun folder(id: String) = File(root, "verification-jobs/$id")
    private fun sidecars(id: String) = folder(id).listFiles()!!.filter { it.name.startsWith("ar-") }

    @Test fun missingCorruptOversizeOrSubstitutedEvidenceBlocksEvenTheCachedCheck() {
        val refs = LocalReferences(root)
        val other = capture()
        refs.import(other)
        for (name in listOf("ar-required", "ar-binding")) {
            val id = capture()
            refs.import(id)
            val file = File(folder(id), name)
            assertTrue(file.isFile)
            val good = file.readBytes()
            for (bad in listOf(null, good.copyOf().apply { this[0]++ }, ByteArray(1025), File(folder(other), name).readBytes())) {
                if (bad == null) assertTrue(file.delete()) else file.writeBytes(bad)
                for (local in listOf(refs, LocalReferences(root))) {
                    val blocked = assertThrows(IllegalArgumentException::class.java) { local.accurateRipFor(id) }
                    assertTrue(blocked.message, blocked.message!!.contains("AccurateRip"))
                }
                file.writeBytes(good)
            }
            assertTrue(file.delete())
            val message = LocalReferences(root).manual(id)
            assertTrue(message, message.contains("AccurateRip") && message.contains("损坏"))
            assertEquals(0, allocations)
        }
    }

    @Test fun replacingBothMarkersOrChangingTheCapturedOffsetCannotRebindTheFile() {
        val id = capture()
        val other = capture()
        val refs = LocalReferences(root)
        refs.import(id)
        refs.import(other)
        for (file in sidecars(id)) file.copyTo(File(folder(other), file.name), overwrite = true)
        assertTrue(LocalReferences(root).import(other).text.contains("损坏"))
        assertThrows(AccurateRipEvidenceException::class.java) { refs.accurateRipFor(other) }

        // Keep a valid checkpoint checksum to exercise the independent binding, not the store's decoder.
        val checkpoint = File(folder(id), "checkpoint")
        val data = checkpoint.readBytes().let { it.copyOf(it.size - 32) }
        val start = data.toString(Charsets.ISO_8859_1).indexOf("offset=-3")
        assertTrue(start > 0)
        data[start + 7] = '+'.code.toByte()
        checkpoint.writeBytes(data + java.security.MessageDigest.getInstance("SHA-256").digest(data))
        store.acquire(id)!!.use { lease ->
            assertTrue(lease.metadata.contains("offset=+3"))
            assertThrows(AccurateRipEvidenceException::class.java) { refs.accurateRipFor(lease) }
        }
    }

    @Test fun evictingImportsDoesNotEvictTheRequirement() {
        val refs = LocalReferences(root)
        val first = capture()
        refs.import(first)
        repeat(2) { refs.import(capture()) }
        val blocked = assertThrows(AccurateRipEvidenceException::class.java) { refs.accurateRipFor(first) }
        assertTrue(blocked.message.contains("重新导入"))
        refs.import(first)
        assertEquals(2, refs.accurateRipFor(first)!!.pressing.size)
    }

    @Test fun unknownOrTornBindingIsNotAnUnboundCapture() {
        val id = capture()
        val part = File(folder(id), "ar-binding.part")
        assertTrue(part.createNewFile())
        val refs = LocalReferences(root)
        assertTrue(refs.import(id).text.contains("损坏"))
        assertThrows(AccurateRipEvidenceException::class.java) { refs.accurateRipFor(id) }
    }

    @Test fun leasePinDoesNotExtendTheLifetimeOfIndependentEvidence() {
        val id = capture()
        store.acquire(id)!!.use { lease ->
            var now = lease.expiresAtMillis - 1
            val evidence = AccurateRipEvidenceStore(root) { now }
            evidence.remember(lease, dbar(), true)
            assertNotNull(evidence.check(lease))
            now++
            assertTrue(store.cleanup(now).isEmpty())
            val expired = assertThrows(AccurateRipEvidenceException::class.java) { evidence.check(lease) }
            assertTrue(expired.message.contains("过期"))
            assertThrows(AccurateRipEvidenceException::class.java) { evidence.remember(lease, dbar(), true) }
        }
    }

    @Test fun onlyDigestsLiveUnderTheCaptureAndExpiryReclaimsThem() {
        val refs = LocalReferences(root)
        val id = capture()
        val bytes = dbar() + dbar(true)
        refs.import(id, bytes)
        val files = sidecars(id)
        assertEquals(2, files.size)
        assertTrue(files.all { it.isFile && it.length() == 32L })
        assertFalse(files.any { it.readBytes().toList().windowed(31).contains(dbar().toList()) })
        assertEquals(true, store.cleanup(Long.MAX_VALUE)[id])
        assertFalse(folder(id).exists())
        assertThrows(IllegalArgumentException::class.java) { refs.accurateRipFor(id) }
        assertThrows(IllegalStateException::class.java) { refs.import(id, bytes) }
        assertFalse(folder(id).exists())
    }

    @Test fun unusableOrUnconsentedInputsDoNotCreateARequirementForTheFirstRepair() {
        val refs = LocalReferences(root)
        val unapproved = capture(ar = false)
        assertThrows(IllegalArgumentException::class.java) { refs.import(unapproved) }
        val unknown = capture(offset = "unknown")
        val partial = capture(full = false)
        refs.import(unknown)
        refs.import(partial)
        val absent = capture()
        for (id in listOf(unapproved, unknown, partial, absent)) {
            assertTrue(sidecars(id).isEmpty())
            assertNull(refs.accurateRipFor(id))
        }
        assertTrue(LocalReferences(root).manual(absent).contains("已发布 WAV"))
        assertEquals(1, allocations)
        assertTrue(sent.isEmpty())
    }

    @Test fun reportFailureAndCancellationDoNotRemoveTheRequiredCheck() {
        val refs = LocalReferences(root)
        val id = capture()
        val reports = File(root, "verification-reports")
        assertTrue(reports.createNewFile())
        assertThrows(java.io.IOException::class.java) { refs.import(id) }
        assertTrue(reports.delete())
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            refs.compare(id, VerificationDatabase.ACCURATE_RIP, dbar(true).inputStream()) { true }
        }
        val restarted = LocalReferences(root)
        assertTrue(restarted.manual(id).contains("重新导入"))
        assertEquals(0, allocations)
    }

    @Test fun malformedPartialOrDifferentImportsCannotWeakenAnExistingBinding() {
        val id = capture()
        val refs = LocalReferences(root)
        refs.import(id)
        val expected = refs.accurateRipFor(id)!!
        assertEquals(-3, expected.offset.sampleFrames)
        assertThrows(IllegalArgumentException::class.java) { refs.import(id, dbar().copyOf(30)) }
        for (replacement in listOf(dbar(true).also { it[22] = 0 }, dbar(true), dbar() + dbar(true))) {
            val report = refs.import(id, replacement)
            assertEquals(expected, refs.accurateRipFor(id))
            assertTrue(report.text, report.text.contains("未替换"))
        }
        val recreated = LocalReferences(root)
        recreated.import(id, dbar(true))
        assertTrue(recreated.manual(id).contains("重新导入"))
        assertEquals(0, allocations)
    }
}
