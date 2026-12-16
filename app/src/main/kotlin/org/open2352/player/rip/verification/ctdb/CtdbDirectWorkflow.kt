// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.CaptureManifest
import org.open2352.player.rip.verification.LocalReferences
import org.open2352.player.rip.verification.LocalVerification
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.digestHex
import org.open2352.player.rip.verification.ctdb.CtdbRecoveryDownload.Candidate
import org.open2352.player.rip.verification.ctdb.CtdbVerdict.Phase
import org.open2352.player.rip.verification.ctdb.CtdbVerdict.Status
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.rip.verification.publication.RepairCopyPublisher
import org.open2352.player.rip.verification.publication.RepairCopyResult
import org.open2352.player.rip.verification.publication.RepairFormat

/** Cancellation of one explicit repair never revokes a different job or the shared consent. */
internal class CtdbRepairControl {
    val gate = RipCommitGate()
    @Volatile var transfer: CtdbDirectAccess? = null
    fun cancel() {
        gate.cancel()
        transfer?.revoke()
    }
}

/** Worker-only. The job service, manual retry and repair all run on VerificationJobs.worker. */
internal class CtdbDirectWorkflow(
    private val consent: CtdbDirectConsent,
    private val download: CtdbRecoveryDownload = CtdbRecoveryDownload(),
    private val local: LocalReferences? = null
) {
    private val root = consent.root()
    private val results = CtdbVerdictStore(root)
    private val store = VerificationJobStore(root)
    private val queue = VerificationQueue(root)

    fun read(jobId: String) = results.read(jobId)

    private fun captureDigest(lease: VerificationJobStore.Lease): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(lease.metadata.toByteArray())
        for (artifact in lease.tracks) digest.update(";${artifact.track.number}:${artifact.sha256}".toByteArray())
        return digest.digest().digestHex()
    }

    fun report(lease: VerificationJobStore.Lease, stop: VerificationCancellation): String {
        stop.checkActive()
        val access = consent.accessFor(lease) ?: return LocalVerification.report(lease, stop)
        val previous = read(lease.jobId)
        if (previous != null) {
            // A process can die between committing structured evidence and the text report.
            checkBound(previous, lease, access)
            return LocalVerification.directReport(lease, stop, previous)
        }
        if (results.exists(lease.jobId)) return LocalVerification.report(lease, stop)
        val verdict = compare(lease, access, stop)
        val report = LocalVerification.directReport(lease, stop, verdict)
        stop.checkActive()
        results.save(verdict)
        return report
    }

    private fun checkBound(state: CtdbVerdict, lease: VerificationJobStore.Lease, access: CtdbDirectAccess) {
        check(state.jobId == lease.jobId && state.captureDigest == captureDigest(lease) &&
            state.revision == access.revision && state.expiresAtMillis == lease.expiresAtMillis &&
            state.expiresAtMillis > System.currentTimeMillis())
        access.checkActive()
    }

    /** Detach just this waiter on JobService stop; a playing disc may still need the same flight. */
    private fun lookup(lease: VerificationJobStore.Lease, layout: VerificationDiscLayout,
                       access: CtdbDirectAccess, stop: VerificationCancellation): CtdbDirectLookup {
        val ready = CountDownLatch(1)
        var answer: Result<CtdbDirectLookup>? = null
        stop.checkActive()
        consent.repository.prefetch(layout, access, eligible = { !stop.isCancelled() }, lease = lease) {
            answer = it
            ready.countDown()
        }.use {
            try {
                while (!ready.await(100, TimeUnit.MILLISECONDS)) stop.checkActive()
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw CancellationException()
            }
            stop.checkActive()
            access.checkActive()
            if (System.currentTimeMillis() >= lease.expiresAtMillis) throw CtdbDirectException(CtdbDirectException.Kind.NOT_AUTHORIZED)
            return checkNotNull(answer).getOrThrow()
        }
    }

    private fun compare(lease: VerificationJobStore.Lease, access: CtdbDirectAccess,
                        stop: VerificationCancellation): CtdbVerdict {
        val layout = checkNotNull(CaptureManifest.parse(lease)).layout
        val sources = lease.tracks.associate { it.track.number to it.pcm }
        val base = CtdbVerdict(lease.jobId, access.revision, captureDigest(lease), lease.expiresAtMillis,
            lease.tracks.sumOf { it.length }, Status.INCOMPLETE)
        if (CtdbWindow.create(layout, 0) == null) return base
        return try {
            val refs = lookup(lease, layout, access, stop).entries
            if (refs.isEmpty()) return base.copy(status = Status.NOT_LISTED)
            val active = VerificationCancellation { access.checkActive(); stop.isCancelled() }
            val matches = Ctdb.matchSummaries(layout, sources, active, refs.map { it.entry }) ?: return base
            val locators = mutableMapOf<Long, ByteArray>()
            val notes = mutableListOf<String>()
            for (ref in refs) {
                active.checkActive()
                ref.entry.profileNote?.let { notes.add("记录 ${ref.recordId} · $it") }
                if (matches.isNotEmpty() || ref.entry.confidence < 2 || ref.hasParity == null ||
                    !CtdbParity.supports(ref.xmlStride, ref.npar)) continue
                val locator = ref.locator ?: continue
                // Probe only the local URL/profile policy. Never expose, persist or use
                // this probe as an offset: preview again below with the proven result.
                val probe = Candidate(lease.jobId, layout, ref, 0, RepairFormat.WAV, true, true)
                if (download.preview(probe, access) != null) locators[ref.recordId] = locator
            }
            val batch = CtdbOffsetResolver.resolveBatch(layout, sources, locators, active)
            batch.limitation?.let(notes::add)
            val records = refs.map { ref ->
                active.checkActive()
                val hits = if (ref.entry.checksumSupported) matches[ref.entry.crc32] else null
                var record = CtdbVerdict.Record(ref, hits?.count ?: 0, hits?.uniqueOffset)
                val offset = batch.offsets[ref.recordId]
                if (offset != null) {
                    val candidate = Candidate(lease.jobId, layout, ref, offset, RepairFormat.WAV, true, true)
                    val binding = download.preview(candidate, access)
                    if (binding != null) record = record.copy(repairOffset = offset, downloadBytes = binding.downloadBytes)
                }
                record
            }
            access.checkActive()
            val status = when {
                matches.isNotEmpty() -> Status.MATCHED
                refs.any { it.entry.checksumSupported } -> Status.MISMATCHED
                else -> Status.FAILED
            }
            base.copy(status = status, records = records, details = notes.joinToString("\n"),
                failure = if (status == Status.FAILED) CtdbDirectException.Kind.UNSUPPORTED else null)
        } catch (e: CtdbDirectException) {
            base.copy(status = Status.FAILED, failure = e.kind)
        }
    }

    fun retry(previous: CtdbVerdict, stop: VerificationCancellation): CtdbVerdict {
        val id = previous.jobId
        val state = checkNotNull(read(id))
        check(state.version == previous.version && state.retryable)
        return checkNotNull(store.acquire(id, stop)).use { lease ->
            val access = checkNotNull(consent.accessFor(lease))
            checkBound(state, lease, access)
            val updated = compare(lease, access, stop)
            val report = LocalVerification.directReport(lease, stop, updated)
            stop.checkActive()
            results.save(updated)
            queue.record(id, report, stop)
            updated
        }
    }

    /** An offer comes only from a displayed snapshot. A second click, stale format, changed
     * consent, digest, record or expired checkpoint cannot reuse a previous confirmation. */
    fun repair(offer: CtdbVerdict.Offer, publisher: RepairCopyPublisher,
               control: CtdbRepairControl = CtdbRepairControl(), progress: (Phase) -> Unit = {}): CtdbVerdict {
        val binding = offer.confirmation.binding
        val id = binding.jobId
        val stop = VerificationCancellation(control.gate::isCancelled)
        val state = checkNotNull(read(id))
        check(state.version == offer.version && state.captureDigest == offer.captureDigest)
        val selected = checkNotNull(state.candidates.singleOrNull { it.reference.recordId == binding.recordId })
        check(state.offer(binding.recordId, binding.format).confirmation == offer.confirmation)
        return checkNotNull(store.acquire(id, stop)).use { lease ->
            val access = checkNotNull(consent.accessFor(lease))
            checkBound(state, lease, access)
            val layout = checkNotNull(CaptureManifest.parse(lease)).layout
            val candidate = Candidate(id, layout, selected.reference, selected.repairOffset, binding.format,
                completeAndPublishable = true, allReferencesMismatched = state.records.all { it.matchCount == 0 })
            check(download.preview(candidate, access) == binding)
            val active = state.copy(phase = Phase.DOWNLOADING, selectedId = binding.recordId, format = binding.format,
                failure = null, details = "", version = UUID.randomUUID().toString())
            check(root.usableSpace >= 3L * state.pcmBytes) { "Insufficient repair storage" }
            results.save(active)
            val finished = try {
                access.onRevoke(control::cancel).use {
                    // Capture the independent check once. A headless restart must honor the same binding.
                    val ar = (local ?: LocalReferences(root)).accurateRipFor(lease)
                    progress(Phase.DOWNLOADING)
                    val transfer = CtdbDirectAccess(access.revision) {
                        access.checkActive()
                        !control.gate.isCancelled() && System.currentTimeMillis() < state.expiresAtMillis
                    }
                    control.transfer = transfer
                    val matrix = try {
                        download.download(candidate, transfer) {
                            offer.confirmation.takeIf { !control.gate.isCancelled() && consent.access() === access &&
                                System.currentTimeMillis() < state.expiresAtMillis }
                        }
                    } finally { control.transfer = null }
                    stop.checkActive()
                    check(matrix.recordId == binding.recordId && matrix.npar == binding.npar &&
                        matrix.laneCount == 2 * binding.xmlStride && consent.accessFor(lease) === access)
                    checkBound(active, lease, access)
                    // Fence any uncertain public side effects before allocating even one output.
                    results.save(active.copy(phase = Phase.REPAIRING))
                    progress(Phase.REPAIRING)
                    val result = publisher.recoverAndPublish(lease, layout, candidate.record.entry, matrix.bytes, true,
                        root, binding.format, control.gate, ar, binding.offsetFrames, binding.recordId,
                        binding.xmlStride, binding.npar, candidate.record.locator, binding.trackCrcs)
                    outcome(active, result, layout.tracks.size, ar != null)
                }
            } catch (_: CancellationException) {
                active.copy(phase = Phase.CANCELLED)
            } catch (e: CtdbDirectException) {
                active.copy(phase = if (control.gate.isCancelled()) Phase.CANCELLED else Phase.FAILED, failure = e.kind)
            } catch (_: IOException) {
                active.copy(phase = Phase.FAILED, details = "请检查存储权限、临时空间和音频完整性。")
            } catch (e: org.open2352.player.rip.verification.AccurateRipEvidenceException) {
                active.copy(phase = Phase.FAILED, details = e.message)
            } catch (_: IllegalArgumentException) {
                active.copy(phase = Phase.FAILED, details = "恢复证据或复验未通过。")
            }
            results.save(finished)
            queue.record(id, "CTDB 修复副本 · $id\n${finished.describe()}\n原文件未改动，未提交。") { false }
            finished
        }
    }

    private fun outcome(state: CtdbVerdict, result: RepairCopyResult, tracks: Int, ar: Boolean): CtdbVerdict {
        val locations = state.outputs + result.outputs.mapValues { (_, output) -> (output.uri ?: output.legacyFile).toString() }
        val phase = when {
            result.outputs.size == tracks && result.failure == null -> Phase.PUBLISHED
            locations.isNotEmpty() -> Phase.PARTIAL
            result.cancelled -> Phase.CANCELLED
            else -> Phase.FAILED
        }
        val details = buildString {
            result.verification?.let { checked ->
                appendLine("CRC ${checked.beforeCrc.hexCrc()} → ${checked.afterCrc.hexCrc()} · stride ${checked.xmlStride} · npar ${checked.npar}")
                appendLine("纠错 ${checked.patches.size} 处，字节位置：${checked.patches.joinToString { it.byteOffset.toString() }}")
                if (checked.trackCrcs == null) appendLine("未提供轨级 CRC")
                else checked.trackCrcs.forEachIndexed { i, crc -> appendLine("轨 ${i + 1} CRC ${crc.hexCrc()} 复验通过") }
                if (ar) appendLine("AccurateRip 离线复验匹配")
            }
            if (result.cancelled) appendLine("已取消")
            if (result.failure != null) appendLine(result.publicationHint ?: "复验或写入失败，请核对副本和可用空间。")
        }.trimEnd()
        return state.copy(phase = phase, details = details, outputs = locations)
    }
}
