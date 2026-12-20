// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import android.app.Activity
import android.content.DialogInterface
import android.content.Intent
import android.net.Uri
import android.view.View
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.rip.RipOutputJob
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.bindHistoricalCheckpoint
import org.open2352.player.rip.verification.jobs.VerificationJobs
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.rip.verification.publication.RepairFormat
import org.open2352.player.rip.verification.repair.CtdbRecovery
import org.open2352.player.ui.MainActivity
import org.open2352.player.ui.MainActivityFixture
import org.open2352.player.ui.ripping.VerificationHistory
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.shadows.ShadowToast
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Synthetic PCM, XML and injected HTTPS connections only; no URL can reach a socket. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 22, 23, 24, 25, 29, 37])
class CtdbDirectLifecycleTest {
    private val root get() = RuntimeEnvironment.getApplication().noBackupFilesDir
    private val queue get() = VerificationQueue(root)
    private val store get() = VerificationJobStore(root)
    private val raw = "1:16:0|2:16:300|170:16:601"
    private val pcm = java.util.Random(2352).let { rng -> directDisc.tracks.associate { track ->
        track.number to ByteArray((track.endLbaExclusive - track.beginLba) * 2352).also(rng::nextBytes)
    } }
    private val sources = pcm.mapValues { (_, bytes) -> CompletedPcmAccess { bytes.inputStream() } }
    private val sent = mutableListOf<OfflineHttps>()
    private var lookup = directXml()
    private var payload = byteArrayOf()
    private var onDownload: () -> Unit = {}
    private val client = offlineClient(recovery = true, cacheMillis = 60_000, now = System::currentTimeMillis) { url ->
        when (url.path) {
            "/lookup2.php" -> OfflineHttps(url, bytes = lookup.toByteArray(), headers = mapOf("Cache-Control" to "max-age=60"))
            "/parity/17.bin" -> OfflineHttps(url, bytes = payload, headers = mapOf("Content-Length" to payload.size.toString()))
                .apply { onSend = { onDownload() } }
            else -> error("Unexpected request: $url")
        }.also(sent::add)
    }
    private fun owner(download: Boolean = true) = CtdbDirectConsent({ root }, true, download,
        CtdbLookupRepository(client, Executor { it.run() }), Executor { it.run() }, { true })
    private val consent = owner()
    private fun enable(owner: CtdbDirectConsent = consent) =
        owner.commit(fixtureChoice(CtdbLocalChoices(true, true)))!!
    private fun capture(damaged: Boolean = false, bound: Boolean = true, ar: Boolean = false,
                        owner: CtdbDirectConsent = consent) = store.begin(directDisc.tracks).use { sink ->
        for ((number, bytes) in pcm) {
            sink.beginTrack(number)
            sink.write(if (damaged) bytes.copyOf().also { it[bytes.size / 2]++ } else bytes)
            sink.published("original-$number.wav", "local")
        }
        if (bound) CtdbDirectStateV2.bind(root, sink, raw, owner.access()!!, CtdbQueryStatus.PENDING)
        sink.commit("v=1;generation=3;mode=SafeLocalConsistency;policy=AllowLocalConsistency;source=original;" +
            "offset=${if (ar) "0" else "unknown"};ar=$ar;ctdb=true;failed=0;layout=$raw")
    }
    private fun Long.hex() = toString(16).padStart(8, '0')
    private fun reference(offset: Int, repair: Boolean = false) {
        val crc = Ctdb.checksum(directDisc, sources, offset) { false }!!.hex()
        val extra = if (repair) {
            payload = CtdbRecovery.syndrome(directDisc, sources, offset) { false }!!
            val locator = Base64.encode(ByteArray(16) { payload[it / 2 * 23520 + it % 2] })
            val tracks = Ctdb.trackCrcs(directDisc, sources, offset) { false }!!.joinToString(" ") { it.hex() }
            """stride="5880" npar="8" syndrome="$locator" hasparity="/parity/17.bin" trackcrcs="$tracks""""
        } else ""
        val a = directRecord(17, 68, extra)
        lookup = directXml(a + directRecord(18, 8) + a).replace("e4271471", crc)
    }

    private fun workflow(owner: CtdbDirectConsent = consent) = CtdbDirectWorkflow(owner, CtdbRecoveryDownload(client))
    private val copies = mutableListOf<File>()
    private val publisher = org.open2352.player.rip.verification.publication.RepairCopyPublisher {
        val dir = File(root, "copy-${copies.size}")
        check(dir.mkdir())
        copies.add(dir)
        RipOutputJob(dir.name, dir, dir, null)
    }

    @Test fun candidateTasksWithBadLegacyOrCrossServiceBindingsStayOfflineAtRestart() {
        val owner = mirrorOwner(root) { error("invalid sidecar") }
        owner.commit(mirrorDraft())!!
        for (change in listOf("legacy", "operator", "protocol", "damaged", "missing", "revision")) {
            val id = capture(owner = owner)
            val file = File(root, "verification-jobs/$id/ctdb-direct")
            val fields = file.readDirectRecord()!!.toMutableList()
            assertTrue(file.delete())
            when (change) {
                "legacy" -> file.writeDirectRecord((listOf("1") + fields.subList(1, 6)).joinToString(";"))
                "operator" -> file.writeDirectRecord(fields.apply { this[6] = mirrorDraft("其他运营方").service.id }.joinToString(";"))
                "protocol" -> file.writeDirectRecord(fields.apply { this[7] = "1" }.joinToString(";"))
                "damaged" -> file.writeText("corrupt")
                "revision" -> file.writeDirectRecord(fields.apply { this[4] = "1" }.joinToString(";"))
            }
            val restored = mirrorOwner(root) { error("$change must not send") }
            assertFalse(queue.drainDirect({ false }, workflow(restored)))
            assertNull(workflow(restored).read(id))
            val report = queue.entries().first().text
            assertTrue(report, report.contains("未与 CTDB 比对") && report.contains("CTDBID="))
        }
    }

    @Test fun candidateSnapshotAndIdSpecificTrackChecksSurviveRestartAndUtf8Export() {
        reference(6, repair = true)
        val owner = mirrorOwner(root) { OfflineHttps(it, bytes = lookup.toByteArray(), headers = mirrorHeaders).also(sent::add) }
        owner.commit(mirrorDraft())!!
        val id = capture(owner = owner)
        assertFalse(queue.drainDirect({ false }, workflow(owner)))
        val saved = queue.entries().single().text
        for (part in listOf(mirrorOperator, fixtureService.host, "协议 2", "demo-1", "镜像完整", "68/76", "8/76",
            "匹配偏移 +6", "轨 1 CRC", "轨 2 CRC")) assertTrue(saved, saved.contains(part))
        assertEquals(2, saved.lines().count { it.contains("CRC") && it.contains("轨 ") && it.contains("一致") })
        val restored = mirrorOwner(root) { error("restore must not requery") }
        assertNotNull(restored.restore())
        val state = workflow(restored).read(id)!!
        assertTrue(saved.contains(state.describe()))
        assertTrue(state.candidates.isEmpty())
        with(History(restored)) {
            openEntry()
            assertTrue(message(), message().contains("demo-1"))
            requestExport(id)
            val output = outputStream()
            ui.exportResult(Activity.RESULT_OK, destination); waitWorker()
            assertArrayEquals(saved.toByteArray(Charsets.UTF_8), output.toByteArray())
            ui.close()
        }
        assertEquals(mirrorUrl, sent.single().url.toString())
    }

    @Test fun incompleteCandidateCannotClaimDenominatorOrWholeDiscMismatch() {
        reference(-6, repair = true)
        var headers = mirrorHeaders + ("X-Open2352-Complete" to "false")
        val owner = mirrorOwner(root) { OfflineHttps(it, bytes = lookup.toByteArray(), headers = headers).also(sent::add) }
        owner.commit(mirrorDraft())!!
        fun compare(damaged: Boolean): String {
            val id = capture(damaged, owner = owner)
            assertFalse(queue.drainDirect({ false }, workflow(owner)))
            val state = CtdbVerdictStore(root).read(id)!!
            assertTrue(state.candidates.isEmpty())
            val text = queue.entries().first().text
            assertTrue(text, text.contains(state.describe()))
            for (claim in listOf("/76", "整盘不匹配", "未收录", "可尝试修复")) assertFalse(text, text.contains(claim))
            return text
        }
        val hit = compare(false)
        assertTrue(hit, hit.contains("镜像不完整") && hit.contains("匹配偏移 -6"))
        val miss = compare(true)
        assertTrue(miss, miss.contains("镜像不完整") && miss.contains("不匹配"))
        lookup = directXml()
        assertTrue(compare(false).contains("镜像不完整"))
        headers = mirrorHeaders
        assertTrue(compare(false).contains("本镜像无对应参考"))
        assertEquals(List(4) { mirrorUrl }, sent.map { it.url.toString() })
    }

    @Test fun candidateProtocolFailureIsNotEmptyAndRetryCannotBorrowAnotherOperatorsConsent() {
        var headers = mirrorHeaders - "X-Open2352-Complete"
        val owner = mirrorOwner(root) { OfflineHttps(it, bytes = lookup.toByteArray(), headers = headers).also(sent::add) }
        owner.commit(mirrorDraft())!!
        val id = capture(owner = owner)
        assertFalse(queue.drainDirect({ false }, workflow(owner)))
        val previous = queue.entries().single().text
        assertTrue(previous, previous.contains(mirrorOperator) && previous.contains("协议错误"))
        assertFalse(previous.contains("未收录") || previous.contains("本镜像无对应参考"))
        val failed = workflow(owner).read(id)!!
        assertTrue(failed.retryable)
        val other = mirrorOwner(root, "另一个服务") { error("wrong service") }
        assertThrows(IllegalStateException::class.java) { workflow(other).retry(failed) { false } }
        assertEquals(1, sent.size)
        headers = mirrorHeaders + ("X-Open2352-Snapshot" to "demo-2")
        reference(0, repair = true)
        lookup = lookup.replace(Regex("trackcrcs=\"[^\"]+\""), "trackcrcs=\"01020304 ffffffff\"")
        val next = workflow(owner).retryReport(failed) { false }.entry.text
        assertTrue(next, next.contains("demo-2") && next.contains("轨 1 CRC") && next.contains("不一致"))
        assertEquals(previous, queue.entries().last().text)
        assertEquals(2, sent.size)
        assertTrue(sent.all { it.url.toString() == mirrorUrl && !it.doOutput && it.getRequestProperty("Range") == null })
    }

    @Test fun oldBindingWithMissingEvidenceBlocksEvenAnAlreadyOfferedRepairBeforeAnyDownload() {
        enable()
        reference(6, true)
        val id = capture(damaged = true, ar = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val offer = workflow().read(id)!!.offer(17, RepairFormat.WAV)
        val checkpoint = File(root, "verification-jobs/$id/checkpoint")
        checkpoint.bindHistoricalCheckpoint()
        val result = workflow().repair(offer, publisher)
        assertEquals(CtdbVerdict.Phase.FAILED, result.phase)
        assertTrue(result.details, result.details.contains("旧任务"))
        val restored = workflow().read(id)!!
        assertNotEquals(offer.version, restored.version)
        assertTrue(restored.details.contains("旧任务") && restored.candidates.isEmpty() && !restored.retryable)
        assertThrows(IllegalStateException::class.java) { workflow().repair(offer, publisher) }
        assertTrue(copies.isEmpty())
        assertOnlyLookups(1)
    }

    @Test fun oldBindingBlocksSavedRetryAcrossRestartWithoutChangingTheOldReport() {
        val owner = lookupOnlyOwner()
        val offer = retryableLookup(owner)
        val old = queue.entries().single()
        val marker = File(root, "verification-jobs/${offer.jobId}/ar-required")
        marker.writeBytes(ByteArray(32))
        val result = workflow(owner).retry(offer) { false }
        assertTrue(result.details.contains("旧任务"))
        assertTrue(marker.delete())
        val restored = workflow(owner).read(offer.jobId)!!
        assertFalse(restored.retryable)
        assertNotEquals(offer.version, restored.version)
        assertEquals(old, queue.entries().last())
        assertThrows(IllegalStateException::class.java) { workflow(owner).retry(offer) { false } }
        assertOnlyLookups(1)
    }

    @Test fun lookupOnlyTokenCannotAuthorizeRecoveryInTheSameServiceTransport() {
        val owner = lookupOnlyOwner()
        enable(owner)
        reference(6, repair = true)
        val access = owner.access()!!
        val entry = parseCtdbDirectXml(lookup, directDisc).entries.first()
        val candidate = CtdbRecoveryDownload.Candidate("synthetic", directDisc, entry, 6, RepairFormat.WAV, true, true)
        val download = CtdbRecoveryDownload(client)
        val confirmation = CtdbRecoveryDownload.Confirmation(candidate.binding(access.revision), Long.MAX_VALUE)
        for (token in listOf(access, access.lookupFlight { true }, access.recoveryTransfer { true })) {
            assertNull(download.preview(candidate, token))
            failure(CtdbDirectException.Kind.NOT_AUTHORIZED) { download.download(candidate, token) { confirmation } }
        }
        assertTrue(sent.isEmpty())
    }

    @Test fun oldBoundJobNeverLooksUpAndRetainsItsOriginalReport() {
        enable()
        val id = capture(ar = true)
        File(root, "verification-jobs/$id/checkpoint").bindHistoricalCheckpoint()
        assertFalse(queue.drainDirect({ false }, workflow()))
        assertTrue(sent.isEmpty())
        val text = queue.history().single()
        assertTrue(text, text.contains("旧任务") && text.contains("原文件") && text.contains("original-1.wav"))
        assertFalse(text.contains("AccurateRip"))
    }

    @Test fun modernLocalXmlWithWitnessUsesSignedWindowWithoutAnyLookup() {
        reference(-6, true)
        val id = capture(damaged = true, bound = false)
        val local = org.open2352.player.rip.verification.LocalReferences(root)
        val result = local.compare(id, org.open2352.player.rip.verification.VerificationDatabase.CTDB,
            lookup.byteInputStream()) { false }
        assertEquals(listOf(17L), result.candidates.map { it.recordId })
        val report = local.repair(id, result.candidates.single(), payload.inputStream(), true, RepairFormat.WAV,
            publisher, org.open2352.player.rip.RipCommitGate())
        assertTrue(report, report.contains("偏移 -6") && report.contains("已发布 WAV"))
        assertTrue(sent.isEmpty())
    }

    @Test fun corruptOrSubstitutedSnapshotCannotAuthorizeADownload() {
        enable()
        reference(6, true)
        val a = capture(damaged = true)
        val b = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val first = workflow().read(a)!!
        val second = workflow().read(b)!!
        fun result(id: String) = File(root, "verification-jobs/$id").listFiles()!!.single { it.name.startsWith("ctdb-result-") }
        val before = sent.size
        result(b).writeBytes(result(a).readBytes())
        assertNull(workflow().read(b))
        assertThrows(IllegalStateException::class.java) { workflow().repair(second.offer(17, RepairFormat.WAV), publisher) }
        result(a).writeBytes(result(a).readBytes().apply { this[32]++ })
        assertThrows(IllegalStateException::class.java) { workflow().repair(first.offer(17, RepairFormat.WAV), publisher) }
        assertEquals(before, sent.size)
        assertTrue(copies.isEmpty())
    }

    // Keep the injected HTTPS transport recovery-capable: the owner's read-only policy must suffice.
    private fun lookupOnlyOwner() = owner(download = false).also { assertTrue("Lookup must be enabled", it.enabled) }

    private fun assertOnlyLookups(count: Int) {
        assertEquals(List(count) { lookupUrl }, sent.map { it.url.toString() })
        assertTrue(sent.all { it.sends == 1 && it.requestMethod == "GET" && !it.doOutput && it.getRequestProperty("Range") == null })
        assertTrue(copies.isEmpty())
    }

    @Test fun lookupOnlyPrefetchMatchesAndMismatchesWithoutRecovery() {
        val owner = lookupOnlyOwner()
        enable(owner)
        reference(6, repair = true)
        owner.repository.prefetch(directDisc, owner.access()!!) { assertEquals(76L, it.getOrThrow().totalConfidence) }
        assertOnlyLookups(1)
        assertTrue(queue.entries().isEmpty())
        val clean = capture(owner = owner)
        val damaged = capture(damaged = true, owner = owner)
        val direct = workflow(owner)
        assertFalse(queue.drainDirect({ false }, direct))
        val match = direct.read(clean)!!
        assertEquals(CtdbVerdict.Status.MATCHED, match.status)
        assertEquals(6, match.records.first().matchOffset)
        assertTrue(match.candidates.isEmpty())
        assertTrue(match.records.all { it.repairOffset == null })
        val mismatch = CtdbVerdictStore(root).read(damaged)!! // Inspect persisted bytes before the read-only UI filter.
        assertEquals(CtdbVerdict.Status.MISMATCHED, mismatch.status)
        assertTrue(mismatch.candidates.isEmpty())
        assertEquals(listOf(6, null), mismatch.records.map { it.repairOffset })
        assertTrue(mismatch.records.all { it.matchOffset == null && it.downloadBytes == 0 })
        assertThrows(IllegalArgumentException::class.java) { mismatch.offer(17, RepairFormat.WAV) }
        val text = queue.entries().single { it.id == damaged }.text
        assertTrue(text, text.contains("整盘不匹配") && text.contains("68/76"))
        assertTrue(text, text.contains("不匹配 · 定位偏移 +6 样本帧"))
        assertFalse(text.contains("可尝试修复") || text.contains("匹配偏移"))
        assertOnlyLookups(1)
    }

    @Test fun lookupOnlyLocalizesWithoutRecoveryUrlOrWithHttpAndRejectsWeakEvidence() {
        val owner = lookupOnlyOwner()
        enable(owner)
        reference(-6, repair = true)
        val record = Regex("<entry id=\"17\"[^>]+/>").find(lookup)!!.value
        val missing = record.replace("hasparity=\"/parity/17.bin\"", "")
        val http = record.replace("id=\"17\"", "id=\"18\"").replace("/parity/17.bin", "http://example.invalid/parity/18.bin")
        val weak = missing.replace("id=\"17\"", "id=\"19\"").replace("confidence=\"68\"", "confidence=\"1\"")
        val unsupported = missing.replace("id=\"17\"", "id=\"20\"").replace("stride=\"5880\"", "stride=\"11760\"")
        lookup = directXml(missing + http + weak + unsupported)
        val id = capture(damaged = true, owner = owner)
        assertFalse(queue.drainDirect({ false }, workflow(owner)))
        val state = CtdbVerdictStore(root).read(id)!!
        assertEquals(CtdbVerdict.Status.MISMATCHED, state.status)
        assertEquals(mapOf(17L to -6, 18L to -6, 19L to null, 20L to null),
            state.records.associate { it.reference.recordId to it.repairOffset })
        assertTrue(state.records.all { it.matchOffset == null && it.downloadBytes == 0 })
        assertTrue(state.candidates.isEmpty())
        assertTrue(queue.entries().single().text.contains("定位偏移 -6 样本帧"))
        assertOnlyLookups(1)
    }

    @Test fun lookupOnlyNeverAssumesAnOffsetForAmbiguousSilence() {
        val owner = lookupOnlyOwner()
        enable(owner)
        pcm.values.forEach { it.fill(0) }
        reference(0, repair = true)
        val id = capture(damaged = true, owner = owner)
        assertFalse(queue.drainDirect({ false }, workflow(owner)))
        val state = CtdbVerdictStore(root).read(id)!!
        assertEquals(CtdbVerdict.Status.MISMATCHED, state.status)
        assertTrue(state.records.all { it.repairOffset == null && it.downloadBytes == 0 })
        assertFalse(queue.entries().single().text.contains("定位偏移"))
        assertOnlyLookups(1)
    }

    @Test fun lookupOnlyHistoryCanRetryFailedQueryButNeverOffersRepair() {
        val owner = lookupOnlyOwner()
        enable(owner)
        lookup = directXml(directRecord(17) + directRecord(17, 5))
        val id = capture(damaged = true, owner = owner)
        val direct = workflow(owner)
        assertFalse(queue.drainDirect({ false }, direct))
        val failed = direct.read(id)!!
        assertEquals(CtdbDirectException.Kind.PROTOCOL, failed.failure)
        reference(-6, repair = true)
        with(History(owner)) {
            openEntry()
            assertEquals("重试查询", latest().getButton(positive).text.toString())
            click(positive); waitWorker()
            assertTrue(message(), message().contains("整盘不匹配"))
            assertTrue(message(), message().contains("仅查询") && message().contains("不下载恢复数据"))
            assertNotEquals("选择修复参考", latest().getButton(positive).text.toString())
            assertEquals("高级离线导入", latest().getButton(DialogInterface.BUTTON_NEUTRAL).text.toString())
            ui.close()
        }
        assertTrue(direct.read(id)!!.candidates.isEmpty())
        assertThrows(IllegalStateException::class.java) { direct.retry(failed) { false } }
        assertOnlyLookups(2)
    }

    private fun retryableLookup(owner: CtdbDirectConsent): CtdbVerdict {
        enable(owner)
        lookup = directXml(directRecord(17) + directRecord(17, 5))
        val id = capture(owner = owner)
        val direct = workflow(owner)
        assertFalse(queue.drainDirect({ false }, direct))
        val failed = direct.read(id)!!
        assertTrue(failed.retryable)
        reference(6)
        return failed
    }

    @Test fun lookupOnlyRetrySurvivesReportWriteFailureAndCancellation() {
        val owner = lookupOnlyOwner()
        val failed = retryableLookup(owner)
        val before = queue.entries()
        val part = File(root, "verification-reports/${failed.jobId}.part")
        assertTrue(part.mkdir())
        assertThrows(java.io.IOException::class.java) { workflow(owner).retryReport(failed) { false } }
        assertEquals(before, queue.entries())
        assertEquals(failed.version, workflow(owner).read(failed.jobId)!!.version)
        assertFalse(part.exists())
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            workflow(owner).retryReport(failed) { part.isFile }
        }
        assertEquals(before, queue.entries())
        val restored = workflow(owner).read(failed.jobId)!!
        assertTrue(restored.retryable)
        assertEquals(failed.version, restored.version)
        val saved = workflow(owner).retryReport(restored) { false }
        assertEquals(CtdbVerdict.Status.MATCHED, saved.verdict.status)
        assertEquals(saved.entry, queue.entries().first())
        assertTrue(saved.entry.text.contains("整盘校验通过"))
        assertOnlyLookups(2) // The successful response is still cached during local retries.
    }

    @Test fun lookupOnlyRetryPreservesCompleteReportWhenVerdictWriteFails() {
        val owner = lookupOnlyOwner()
        val failed = retryableLookup(owner)
        val part = File(root, "verification-jobs/${failed.jobId}/ctdb-result.part")
        assertTrue(part.mkdir())
        assertThrows(java.io.IOException::class.java) { workflow(owner).retryReport(failed) { false } }
        assertEquals(failed.version, CtdbVerdictStore(root).read(failed.jobId)!!.version)
        val reports = queue.entries()
        assertEquals(2, reports.size)
        val latest = reports.first()
        assertEquals(failed.jobId, latest.id)
        assertTrue(latest.text, latest.text.contains("整盘校验通过") && latest.text.contains("original-2.wav"))
        val restarted = lookupOnlyOwner()
        assertNotNull(restarted.restore())
        with(History(restarted)) {
            openEntry()
            assertTrue(message(), message().contains("整盘校验通过"))
            assertFalse(message(), message().contains("最新状态") || message().contains("协议错误"))
            assertTrue(message(), message().contains("仅供查看"))
            assertEquals("CTDB XML", latest().getButton(positive).text.toString())
            requestExport(failed.jobId)
            val output = outputStream()
            ui.exportResult(Activity.RESULT_OK, destination); waitWorker()
            assertArrayEquals(latest.text.toByteArray(Charsets.UTF_8), output.toByteArray())
            openEntry(1)
            assertTrue(message(), message().contains("协议错误"))
            assertEquals("CTDB XML", latest().getButton(positive).text.toString())
            ui.close()
        }
        assertEquals(reports, queue.entries())
        assertOnlyLookups(2)
    }

    @Test fun retryReportPublishedBeforeProcessExitFencesTheOldActionAfterRestart() {
        val owner = lookupOnlyOwner()
        val failed = retryableLookup(owner)
        val job = File(root, "verification-jobs/${failed.jobId}")
        fun snapshot() = job.listFiles()!!.single { it.name.startsWith("ctdb-result-") }
        val original = snapshot()
        val bytes = original.readBytes()
        val saved = workflow(owner).retryReport(failed) { false }
        // Recreate a process exit just after TXT rename: only the pre-retry verdict is on disk.
        assertTrue(snapshot().delete())
        original.writeBytes(bytes)
        val restarted = lookupOnlyOwner()
        assertNotNull(restarted.restore())
        val direct = workflow(restarted)
        assertFalse(queue.drainDirect({ false }, direct))
        assertEquals(saved.entry, queue.entries().first())
        assertThrows(IllegalStateException::class.java) { direct.retry(failed) { false } }
        assertNull(direct.read(failed.jobId))
        assertEquals(2, queue.entries().size)
        assertOnlyLookups(2)
    }

    @Test fun identicalFailedReportsForTheSameJobOnlyAllowRetryOnTheCurrentVersion() {
        val owner = lookupOnlyOwner()
        val failed = retryableLookup(owner)
        lookup = directXml(directRecord(17) + directRecord(17, 5))
        val next = workflow(owner).retryReport(failed) { false }
        assertNotEquals(failed.version, next.verdict.version)
        val reports = queue.entries()
        assertEquals(reports.first().text, reports.last().text)
        val restarted = lookupOnlyOwner()
        assertNotNull(restarted.restore())
        with(History(restarted)) {
            openEntry(1)
            assertEquals("CTDB XML", latest().getButton(positive).text.toString())
            openEntry()
            assertEquals("重试查询", latest().getButton(positive).text.toString())
            reference(6)
            click(positive); waitWorker()
            assertTrue(message(), message().contains("整盘校验通过"))
            openEntry(1)
            assertTrue(message(), message().contains("协议错误"))
            assertFalse(message(), message().contains("整盘校验通过"))
            ui.close()
        }
        assertEquals(reports, queue.entries().drop(1))
        assertOnlyLookups(3)
    }

    @Test fun newerReportWithoutMatchingEvidenceCannotReplayARepairConfirmation() {
        enable()
        reference(-6, repair = true)
        val id = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val state = workflow().read(id)!!
        val offer = state.offer(17, RepairFormat.WAV)
        val entry = queue.entries().single()
        queue.record(entry.copy(verdictVersion = java.util.UUID.randomUUID().toString())) { false }
        val restarted = owner()
        assertNotNull(restarted.restore())
        with(History(restarted)) {
            openEntry()
            assertEquals("CTDB XML", latest().getButton(positive).text.toString())
            openEntry(1)
            assertEquals("CTDB XML", latest().getButton(positive).text.toString())
            ui.close()
        }
        assertThrows(IllegalStateException::class.java) { workflow(restarted).repair(offer, publisher) }
        assertOnlyLookups(1)
    }

    @Test fun lookupOnlyHidesAndRejectsPreviouslySavedRecoveryOffer() {
        val choice = enable()
        reference(-6, repair = true)
        val id = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val old = workflow().read(id)!!
        val offer = old.offer(17, RepairFormat.WAV)
        val entry = queue.entries().single()
        assertTrue(entry.text.contains("可尝试修复"))
        val readOnly = owner(download = false)
        assertEquals(choice, readOnly.restore())
        val direct = workflow(readOnly)
        assertThrows(IllegalStateException::class.java) { direct.repair(offer, publisher) }
        val restored = direct.read(id)!!
        assertTrue(restored.candidates.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { restored.offer(17, RepairFormat.WAV) }
        with(History(readOnly)) {
            fun assertReadOnly() {
                assertNotEquals("选择修复参考", latest().getButton(positive).text.toString())
                assertFalse(message(), message().contains("可尝试修复"))
                assertTrue(message(), message().contains("仅查询") && message().contains("整盘不匹配"))
            }
            ui.visible(true); ui.current(entry, old)
            assertReadOnly()
            openEntry(); assertReadOnly()
            requestExport(id)
            val output = outputStream()
            ui.exportResult(Activity.RESULT_OK, destination); waitWorker()
            assertEquals(entry.text, output.toString("UTF-8"))
            ui.close()
        }
        val path = "音乐/可尝试修复，需逐次确认.wav"
        queue.record(id, "$path\n下载中断，需重新确认") { false }
        with(History(readOnly)) {
            openEntry()
            assertTrue(message(), message().contains(path))
            assertFalse(message(), message().contains("需重新确认"))
            ui.close()
        }
        assertEquals(old.version, workflow().read(id)!!.version)
        assertOnlyLookups(1)
    }

    @Test fun lookupOnlyNoGrantOldJobsAndRevokedRevisionStayOffline() {
        val owner = owner(download = false)
        val direct = workflow(owner)
        val offline = capture(bound = false)
        assertFalse(queue.drainDirect({ false }, direct))
        val text = queue.entries().single().text
        assertTrue(text, text.contains("CTDBID=") && text.contains("未与 CTDB 比对") && text.contains("未获准"))
        assertFalse(text.contains("未收录") || text.contains("匹配") || text.contains("整盘校验通过"))
        assertOnlyLookups(0)
        enable(owner)
        val old = capture(bound = false)
        val revoked = capture(owner = owner)
        owner.commit(null)
        enable(owner)
        assertFalse(queue.drainDirect({ false }, direct))
        for (id in listOf(offline, old, revoked)) assertNull(direct.read(id))
        assertTrue(queue.entries().all { it.text.contains("未与 CTDB 比对") })
        assertFalse(File(root, "verification-jobs/$old/ctdb-direct").exists())
        assertOnlyLookups(0)
    }

    @Test fun noPriorPermissionOrOldRevisionNeverSends() {
        val offline = capture(bound = false)
        enable()
        val revoked = capture()
        consent.commit(null)
        enable()
        assertFalse(queue.drainDirect({ false }, workflow()))
        assertNull(workflow().read(offline))
        assertNull(workflow().read(revoked))
        assertTrue(queue.entries().all { it.text.contains("未获准") })
        assertTrue(sent.isEmpty())
    }

    @Test fun protocolFailureIsNotAnEmptyLookupAndRetryStaysOnThisJob() {
        enable()
        lookup = directXml(directRecord(17) + directRecord(17, 5))
        val id = capture()
        assertFalse(queue.drainDirect({ false }, workflow()))
        val error = workflow().read(id)!!
        assertEquals(CtdbDirectException.Kind.PROTOCOL, error.failure)
        assertEquals(CtdbVerdict.Status.FAILED, error.status)
        lookup = directXml()
        assertEquals(CtdbVerdict.Status.NOT_LISTED, workflow().retry(error) { false }.status)
        assertThrows(IllegalStateException::class.java) { workflow().retry(error) { false } }
        assertTrue(queue.entries().all { it.id == id })
        assertEquals(2, sent.size)
    }

    @Test fun matchingZeroAndBothSignedOffsetsNeverRequestRecovery() {
        enable()
        for (offset in listOf(-6, 0, 6)) {
            reference(offset, true)
            val id = capture()
            assertFalse(queue.drainDirect({ false }, workflow(owner())))
            val result = workflow().read(id)!!
            assertEquals(CtdbVerdict.Status.MATCHED, result.status)
            assertEquals(offset, result.records.first().matchOffset)
            assertTrue(result.candidates.isEmpty())
        }
        assertEquals(3, sent.size)
        assertTrue(sent.all { it.url.path == "/lookup2.php" })
    }

    @Test fun oneExplicitSelectionRepairsBothSignsAndDoesNotReplayAfterRestart() {
        enable()
        for (offset in listOf(-6, 0, 6)) {
            reference(offset, true)
            val id = capture(damaged = true)
            val before = sent.size
            assertFalse(queue.drainDirect({ false }, workflow(owner())))
            assertEquals(before + 1, sent.size)
            val result = workflow().read(id)!!
            val candidate = result.candidates.single()
            assertEquals(17L, candidate.reference.recordId)
            assertEquals(offset, candidate.repairOffset)
            assertEquals(188160, candidate.downloadBytes)
            val offer = result.offer(17L, RepairFormat.WAV)
            assertThrows(IllegalArgumentException::class.java) { result.offer(18L, RepairFormat.WAV) }
            val stages = mutableListOf<CtdbVerdict.Phase>()
            val repaired = workflow(owner()).repair(offer, publisher, progress = stages::add)
            assertEquals(CtdbVerdict.Phase.PUBLISHED, repaired.phase)
            assertEquals(listOf(CtdbVerdict.Phase.DOWNLOADING, CtdbVerdict.Phase.REPAIRING), stages)
            assertEquals(before + 2, sent.size)
            assertEquals("/parity/17.bin", sent.last().url.path)
            assertTrue(sent.none { it.doOutput || it.requestMethod != "GET" || it.getRequestProperty("Authorization") != null })
            assertEquals(2, repaired.outputs.size)
            assertEquals(CtdbVerdict.Phase.PUBLISHED, workflow(owner()).read(id)!!.phase)
            for ((n, bytes) in pcm) {
                val wav = File(copies.last(), "0$n-repaired.wav").readBytes()
                assertArrayEquals(bytes, wav.copyOfRange(44, 44 + bytes.size))
                val source = File(root, "verification-jobs/$id/$n.pcm").readBytes()
                assertArrayEquals(bytes.copyOf().also { it[bytes.size / 2]++ }, source)
            }
            assertThrows(IllegalStateException::class.java) { workflow().repair(offer, publisher) }
            assertEquals(before + 2, sent.size)
        }
        assertEquals(3, copies.size)
    }

    @Test fun failedDownloadNeedsNewApprovalAndNeverSwitchesToAnotherCandidate() {
        enable()
        reference(-6, true)
        lookup = lookup.replace(Regex("<entry id=\"18\"[^>]+/>"),
            Regex("<entry id=\"17\"[^>]+/>").find(lookup)!!.value.replace("id=\"17\"", "id=\"19\"")
                .replace("17.bin", "19.bin"))
        val id = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val state = workflow().read(id)!!
        assertEquals(listOf(17L, 19L), state.candidates.map { it.reference.recordId })
        val offer = state.offer(17, RepairFormat.WAV)
        val good = payload
        payload = byteArrayOf(1, 2)
        val failed = workflow().repair(offer, publisher)
        assertEquals(CtdbVerdict.Phase.FAILED, failed.phase)
        assertEquals(CtdbDirectException.Kind.PROTOCOL, failed.failure)
        assertEquals(2, sent.size)
        assertThrows(IllegalStateException::class.java) { workflow().repair(offer, publisher) }
        assertTrue(copies.isEmpty())
        payload = good
        val retry = workflow(owner()).read(id)!!.offer(17, RepairFormat.WAV)
        assertEquals(CtdbVerdict.Phase.PUBLISHED, workflow().repair(retry, publisher).phase)
        assertEquals(3, sent.size)
    }

    @Config(sdk = [21, 22, 23, 28])
    @Test fun legacyLinkVerdictsExplainStorageAndPermissionFailuresWithoutClaimingSuccess() {
        enable()
        reference(6, true)
        val id = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val local = org.open2352.player.rip.verification.LocalReferences(root)
        val manual = capture(damaged = true, bound = false)
        val candidate = local.compare(manual, org.open2352.player.rip.verification.VerificationDatabase.CTDB,
            lookup.byteInputStream()) { false }.candidates.single()
        for ((code, expected) in listOf(android.system.OsConstants.EOPNOTSUPP to "不支持硬链接",
                android.system.OsConstants.EACCES to "存储权限")) {
            val denied = org.open2352.player.rip.verification.publication.RepairCopyPublisher({ name ->
                val out = File(root, java.util.UUID.randomUUID().toString()).apply { check(mkdir()) }
                RipOutputJob(name, out, out, null)
            }, { _, _ -> throw android.system.ErrnoException("link", code) })
            val result = workflow().repair(workflow().read(id)!!.offer(17, RepairFormat.WAV), denied)
            assertEquals(CtdbVerdict.Phase.FAILED, result.phase)
            assertTrue(result.outputs.isEmpty())
            assertTrue(result.describe(), result.describe().contains(expected))
            val report = local.repair(manual, candidate, payload.inputStream(), true, RepairFormat.WAV,
                denied, org.open2352.player.rip.RipCommitGate())
            assertTrue(report, report.contains(expected))
            assertFalse(report.contains("已发布 WAV"))
        }
        val retry = workflow().repair(workflow().read(id)!!.offer(17, RepairFormat.WAV), publisher)
        assertEquals(CtdbVerdict.Phase.PUBLISHED, retry.phase)
    }

    @Test fun interruptedRepairResumesOnlyTheSelectedFormatWithoutRepublishingAnyTrack() {
        enable()
        reference(6, true)
        val id = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val offer = workflow().read(id)!!.offer(17, RepairFormat.WAV)
        val out = File(root, "collision").apply { mkdir() }
        File(out, "02-repaired.wav").writeText("occupied")
        val first = workflow().repair(offer, org.open2352.player.rip.verification.publication.RepairCopyPublisher {
            RipOutputJob(out.name, out, out, null)
        })
        assertEquals(CtdbVerdict.Phase.PARTIAL, first.phase)
        assertEquals(setOf(1), first.outputs.keys)
        assertEquals("occupied", File(out, "02-repaired.wav").readText())
        val restored = workflow(owner()).read(id)!!
        assertThrows(IllegalArgumentException::class.java) { restored.offer(17, RepairFormat.FLAC) }
        val resumed = workflow().repair(restored.offer(17, RepairFormat.WAV), publisher)
        assertEquals(CtdbVerdict.Phase.PUBLISHED, resumed.phase)
        assertEquals(first.outputs[1], resumed.outputs[1])
        assertEquals(listOf("02-repaired.wav"), copies.single().list()!!.toList())
    }

    @Test fun cancellationRevocationAndPcmTamperingBlockRepair() {
        enable()
        reference(-6, true)
        fun candidate(): CtdbVerdict {
            val id = capture(damaged = true)
            assertFalse(queue.drainDirect({ false }, workflow()))
            return workflow().read(id)!!
        }
        val a = candidate()
        val control = CtdbRepairControl()
        onDownload = control::cancel
        val offer = a.offer(17, RepairFormat.WAV)
        assertEquals(CtdbVerdict.Phase.CANCELLED, workflow().repair(offer, publisher, control).phase)
        assertThrows(IllegalStateException::class.java) { workflow().repair(offer, publisher) }
        val b = candidate()
        val before = sent.size
        File(root, "verification-jobs/${b.jobId}/1.pcm").writeBytes(pcm.getValue(1))
        assertThrows(IllegalStateException::class.java) { workflow().repair(b.offer(17, RepairFormat.WAV), publisher) }
        assertEquals(before, sent.size)
        val c = candidate()
        onDownload = { consent.commit(null) }
        assertNotEquals(CtdbVerdict.Phase.PUBLISHED, workflow().repair(c.offer(17, RepairFormat.WAV), publisher).phase)
        enable()
        assertThrows(IllegalStateException::class.java) { workflow().repair(c.offer(17, RepairFormat.WAV), publisher) }
        assertTrue(copies.isEmpty())
    }

    @Test fun schedulerWorkerDeliversOnlyLatestForegroundHandoffAndKeepsOlderResults() {
        enable()
        reference(6, true)
        val older = capture(damaged = true)
        val current = capture(damaged = true)
        val jobs = org.open2352.player.rip.verification.jobs.VerificationJobs
        val received = mutableListOf<CtdbVerdict>()
        jobs.observe { entry, state ->
            assertEquals(entry.id, state.jobId)
            received += state
        }.use {
            val app = RuntimeEnvironment.getApplication()
            jobs.enqueue(app, older)
            jobs.enqueue(app, current)
            assertFalse(jobs.worker.submit<Boolean> {
                jobs.drain(consent, { false }, CtdbRecoveryDownload(client))
            }.get(10, java.util.concurrent.TimeUnit.SECONDS))
            org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        }
        assertEquals(listOf(current), received.map { it.jobId })
        assertEquals(setOf(older, current), queue.entries().map { it.id }.toSet())
        assertEquals(listOf(17L), received.single().candidates.map { it.reference.recordId })
        assertEquals(1, sent.size)
    }

    @Test fun ambiguousWitnessAndSilenceNeverInferARepairOffset() {
        enable()
        pcm.values.forEach { it.fill(0) }
        reference(0, true)
        val clean = capture()
        val damaged = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val match = workflow().read(clean)!!
        assertEquals(CtdbVerdict.Status.MATCHED, match.status)
        assertTrue(match.records.all { it.matchCount > 1 && it.matchOffset == null })
        val mismatch = workflow().read(damaged)!!
        assertEquals(CtdbVerdict.Status.MISMATCHED, mismatch.status)
        assertTrue(mismatch.candidates.isEmpty())
        assertTrue(mismatch.records.all { it.repairOffset == null })
        assertEquals(1, sent.size)
    }

    private inner class History(
        owner: CtdbDirectConsent = consent,
        recovery: CtdbRecoveryDownload = CtdbRecoveryDownload(client),
        val activity: Activity = org.robolectric.Robolectric.buildActivity(Activity::class.java).setup().get()
    ) {
        val output = org.open2352.player.ui.ripping.RipOutputAccess(activity, activity.getPreferences(0),
            org.open2352.player.ui.album.DiscAlbumSession(), { false }, { fail() }, { fail() }, {}, {}, {})
        val ui = if (activity is MainActivity) MainActivity::class.java.getDeclaredField("verificationHistory")
            .apply { isAccessible = true }.get(activity) as VerificationHistory
        else VerificationHistory(activity, output, owner, recovery, publisher)
        fun latest() = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        fun waitWorker() {
            VerificationJobs.worker.submit {}.get(10, TimeUnit.SECONDS)
            VerificationHistory.exportWorker.submit {}.get(10, TimeUnit.SECONDS)
            idle()
        }
        fun click(button: Int) { latest().getButton(button).performClick(); idle() }
        fun select(index: Int = 0) { latest().listView.performItemClick(null, index, index.toLong()); idle() }
        val positive = android.content.DialogInterface.BUTTON_POSITIVE
        fun message() = latest().findViewById<android.widget.TextView>(android.R.id.message).text.toString()
        fun openEntry(index: Int = 0) { ui.visible(true); ui.open(); waitWorker(); select(index) }
        fun requestExport(id: String): Int {
            val actions = ArrayList<View>()
            latest().window!!.decorView.findViewsWithText(actions, "导出报告", View.FIND_VIEWS_WITH_TEXT)
            val button = actions.singleOrNull { it.isClickable && it.isShown }
            assertNotNull("详情缺少可见的「导出报告」入口", button)
            button!!.performClick(); idle()
            assertTrue(message(), message().contains("本地文件路径"))
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            val confirm = latest().getButton(positive)
            confirm.performClick(); confirm.performClick(); idle()
            val picker = shadowOf(activity).nextStartedActivityForResult
            assertNotEquals(VerificationHistory.REQUEST, picker.requestCode)
            assertEquals(Intent.ACTION_CREATE_DOCUMENT, picker.intent.action)
            assertTrue(picker.intent.hasCategory(Intent.CATEGORY_OPENABLE))
            assertTrue(picker.intent.getBooleanExtra(Intent.EXTRA_LOCAL_ONLY, false))
            assertEquals("text/plain", picker.intent.type)
            assertEquals("Open2352-$id.txt", picker.intent.getStringExtra(Intent.EXTRA_TITLE))
            assertNull(shadowOf(activity).nextStartedActivityForResult)
            return picker.requestCode
        }
        val destination = Intent().setData(Uri.parse("content://fixture/report"))
        fun outputStream() = ByteArrayOutputStream().also {
            shadowOf(activity.applicationContext.contentResolver).registerOutputStream(destination.data!!, it)
        }
        fun import(bytes: ByteArray) {
            val picker = org.robolectric.Shadows.shadowOf(activity).nextStartedActivityForResult.intent
            assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, picker.action)
            assertTrue(picker.getBooleanExtra(android.content.Intent.EXTRA_LOCAL_ONLY, false))
            val uri = android.net.Uri.parse("content://fixture/${java.util.UUID.randomUUID()}")
            org.robolectric.Shadows.shadowOf(activity.applicationContext.contentResolver).registerInputStream(uri, bytes.inputStream())
            ui.result(android.app.Activity.RESULT_OK, android.content.Intent().setData(uri))
            waitWorker()
        }
        fun compare(xml: String): String {
            val id = capture(damaged = true, bound = false)
            assertFalse(queue.drainDirect({ false }, workflow()))
            ui.visible(true)
            ui.open(); waitWorker(); select(); click(positive)
            import(xml.toByteArray())
            return id
        }
    }

    @Test fun exportKeepsSelectedUtf8AfterExpiryAndNewReportsForSameJob() = with(History()) {
        val id = capture(bound = false)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val original = queue.entries().single().text + "\r\n旧版 AccurateRip dBAR 记录 · V2\r\n"
        queue.record(id, original) { false }
        assertTrue(store.sweep(Long.MAX_VALUE, false, { false }) {}.getValue(id))
        assertFalse(File(root, "verification-jobs/$id").exists())
        queue.record(id, "后续比对") { false }
        openEntry(1)
        assertEquals("CTDB XML", latest().getButton(positive).text.toString())
        assertNotEquals(View.VISIBLE, latest().getButton(DialogInterface.BUTTON_NEUTRAL)?.visibility)
        requestExport(id)
        queue.record(id, "选择文件时生成的新报告") { false }
        val before = queue.entries()
        val output = outputStream()
        ui.exportResult(Activity.RESULT_OK, destination)
        ui.exportResult(Activity.RESULT_OK, destination)
        waitWorker()
        assertArrayEquals(original.toByteArray(Charsets.UTF_8), output.toByteArray())
        assertTrue(ShadowToast.getTextOfLatestToast().contains("已导出"))
        assertEquals(before, queue.entries())
        assertTrue(sent.isEmpty())
        ui.close()
    }

    @Test fun exportUnboundReportNeverBorrowsRetryFromTheSameJob() = with(History()) {
        enable()
        lookup = directXml(directRecord(17) + directRecord(17, 5))
        val id = capture()
        assertFalse(queue.drainDirect({ false }, workflow()))
        val text = "原报告\r\n音乐/曲目一.wav  \n"
        queue.record(id, text) { false }
        openEntry(1)
        assertEquals("重试查询", latest().getButton(positive).text.toString())
        assertEquals("高级离线导入", latest().getButton(DialogInterface.BUTTON_NEUTRAL).text.toString())
        openEntry()
        assertFalse(message(), message().contains("最新状态") || message().contains("协议错误"))
        assertEquals("CTDB XML", latest().getButton(positive).text.toString())
        requestExport(id)
        consent.access()!!.revoke(); idle()
        val output = outputStream()
        ui.exportResult(Activity.RESULT_OK, destination); waitWorker()
        assertArrayEquals(text.toByteArray(Charsets.UTF_8), output.toByteArray())
        assertEquals(1, sent.size)
        ui.close()
    }

    private fun History.assertActionExport(id: String, expected: String) {
        val saved = queue.entries().also { assertEquals(2, it.size) }.first()
        assertTrue(saved.text, saved.text.contains(expected))
        queue.record(id, "同一任务的另一份报告") { false }
        requestExport(id)
        val output = outputStream()
        ui.exportResult(Activity.RESULT_OK, destination); waitWorker()
        assertEquals(saved.text, output.toString("UTF-8"))
        ui.close()
    }

    @Test fun exportAfterRetryIncludesTheEntireRecordedCapture() = with(History()) {
        enable()
        lookup = directXml(directRecord(17) + directRecord(17, 5))
        val id = capture()
        assertFalse(queue.drainDirect({ false }, workflow()))
        lookup = directXml()
        openEntry(); click(positive); waitWorker()
        assertActionExport(id, "original-2.wav")
    }

    @Test fun exportAfterRepairIncludesTheRecordedPublicationNotice() = with(History()) {
        enable()
        reference(-6, true)
        val id = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        openEntry(); click(positive); select(); select(); click(positive); waitWorker()
        assertActionExport(id, "原文件未改动，未提交。")
    }

    @Test fun exportBlockedWriteDoesNotBlockVerificationHistory() = with(History()) {
        val id = java.util.UUID.randomUUID().toString()
        queue.record(id, "导出中") { false }
        openEntry(); requestExport(id)
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val read = CountDownLatch(1)
        shadowOf(activity.applicationContext.contentResolver).registerOutputStream(destination.data!!,
            object : ByteArrayOutputStream() {
                override fun write(bytes: ByteArray) {
                    writing.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    super.write(bytes)
                }
            })
        try {
            ui.exportResult(Activity.RESULT_OK, destination)
            assertTrue(writing.await(5, TimeUnit.SECONDS))
            VerificationJobs.worker.execute { if (queue.entries().single().id == id) read.countDown() }
            assertTrue("导出阻塞了校验队列", read.await(2, TimeUnit.SECONDS))
        } finally {
            release.countDown(); waitWorker(); ui.close()
        }
    }

    @Test fun exportCancellationEmptyUriAndWriteFailureReleaseThePicker() = with(History()) {
        val id = java.util.UUID.randomUUID().toString()
        queue.record(id, "旧报告") { false }
        val output = outputStream()
        openEntry(); requestExport(id)
        ui.exportResult(Activity.RESULT_CANCELED, destination); waitWorker()
        assertEquals(0, output.size())
        openEntry(); requestExport(id)
        ui.exportResult(Activity.RESULT_OK, Intent()); waitWorker()
        assertTrue(ShadowToast.getTextOfLatestToast().contains("失败"))
        openEntry(); requestExport(id)
        var closedInBackground = false
        shadowOf(activity.applicationContext.contentResolver).registerOutputStream(destination.data!!,
            object : ByteArrayOutputStream() {
                override fun close() {
                    closedInBackground = android.os.Looper.myLooper() != android.os.Looper.getMainLooper()
                    throw java.io.IOException("disk full")
                }
            })
        val before = ShadowToast.shownToastCount()
        ui.exportResult(Activity.RESULT_OK, destination); waitWorker()
        assertTrue(closedInBackground)
        assertEquals(before + 1, ShadowToast.shownToastCount())
        assertTrue(ShadowToast.getTextOfLatestToast().contains("失败"))
        openEntry(); requestExport(id)
        val retry = outputStream()
        ui.exportResult(Activity.RESULT_OK, destination); waitWorker()
        assertEquals("旧报告", retry.toString("UTF-8"))
        ui.close()
    }

    @Config(sdk = [21, 22, 23, 29, 37], shadows = [MainActivityFixture.Engine::class,
        MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class])
    @Test fun exportRetainsSelectionAcrossRotationButNeverGuessesAfterSessionLoss() = with(MainActivityFixture()) {
        resetBoundaries()
        try {
            launch(false); bind()
            val history = History(activity = activity)
            val id = java.util.UUID.randomUUID().toString()
            queue.record(id, "旧报告") { false }
            history.openEntry()
            val request = history.requestExport(id)
            queue.record(id, "新报告") { false }
            val callback = MainActivity::class.java.getDeclaredMethod("onActivityResult", Int::class.javaPrimitiveType,
                Int::class.javaPrimitiveType, Intent::class.java).apply { isAccessible = true }
            controller!!.recreate(); activity = controller!!.get()
            val output = history.outputStream()
            callback.invoke(activity, request, Activity.RESULT_OK, history.destination); history.waitWorker()
            assertEquals("旧报告", output.toString("UTF-8"))
            destroy(); launch(false); bind()
            val missing = history.outputStream()
            callback.invoke(activity, request, Activity.RESULT_OK, history.destination); history.waitWorker()
            assertEquals(0, missing.size())
            assertTrue(ShadowToast.getTextOfLatestToast().contains("失败"))
        } finally { cleanup() }
    }

    @Test fun manualConfirmationUsesTheSelectedIdSignedOffsetAndItsOwnEvidence() = with(History()) {
        reference(-6, true)
        val negative = Regex("<entry id=\"17\"[^>]+/>").find(lookup)!!.value
        reference(6, true)
        val positiveRecord = Regex("<entry id=\"17\"[^>]+/>").find(lookup)!!.value.replace("id=\"17\"", "id=\"42\"")
        val id = compare(directXml(negative + positiveRecord + directRecord(18, 8) +
            positiveRecord.replace("id=\"42\"", "id=\"43\"").replace("5880", "11760") +
            positiveRecord.replace("id=\"42\"", "id=\"44\"").replace("confidence=\"68\"", "confidence=\"1\"")))
        click(positive)
        val list = latest().listView.adapter
        assertEquals(2, list.count)
        assertTrue(list.getItem(0).toString().contains("记录 17") && list.getItem(0).toString().contains("-6 样本帧"))
        val shown = list.getItem(1).toString()
        select(1)
        val text = message()
        for (part in listOf(id, shown, "记录 42", "+6 样本帧", "置信度 68", "stride 5880", "npar 8", "188160", "定位", "轨级 CRC"))
            assertTrue("$part missing from $text", text.contains(part))
        assertFalse(text.contains("仅支持零偏移") || text.contains("记录 17"))
        click(positive)
        import(payload)
        assertTrue(message(), message().contains("偏移 +6") && message().contains("已发布 WAV"))
        assertEquals(1, copies.size)
        assertTrue(sent.isEmpty())
        ui.close()
    }

    @Test fun manualLegacyExplainsRawIdlessZeroOnlyWithoutInventingTrackChecks() = with(History()) {
        compare(directXml(directRecord().replace("id=\"1\"", "")))
        click(positive); select()
        val text = message()
        for (part in listOf("无记录 ID", "仅支持零偏移", "偏移 0 样本帧", "188160", "未提供轨级 CRC"))
            assertTrue("$part missing from $text", text.contains(part))
        assertTrue(sent.isEmpty())
        ui.close()
    }

    @Test fun manualMissingLocatorDoesNotOfferLegacyFallback() = with(History()) {
        compare(directXml(directRecord(17, 8, """stride="5880" npar="8"""")))
        assertNotEquals("选择修复参考", latest().getButton(positive).text.toString())
        assertTrue(sent.isEmpty())
        ui.close()
    }

    @Test fun revokedConsentDismissesExistingConfirmationAndCannotReopenAnActiveAction() = with(History()) {
        enable()
        reference(-6, true)
        val id = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val result = workflow().read(id)!!
        val entry = queue.entries().single()
        ui.visible(true); ui.current(entry, result)
        click(positive); select(); select()
        val approval = latest()
        assertTrue(approval.isShowing)
        consent.access()!!.revoke(); idle()
        assertFalse(approval.isShowing)
        ui.open(); waitWorker(); select()
        assertNotEquals("选择修复参考", latest().getButton(positive).text.toString())
        assertTrue(message().contains("授权已失效"))
        assertEquals(1, sent.size)
        ui.close()
    }

    @Test fun savedResultCannotOfferDownloadWithCurrentTransportGatesClosed() = with(History(
        recovery = CtdbRecoveryDownload(offlineClient(recovery = false) { error("No requests allowed") }))) {
        enable()
        reference(-6, true)
        val id = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val state = workflow().read(id)!!
        ui.visible(true); ui.current(queue.entries().single(), state)
        assertNotEquals("选择修复参考", latest().getButton(positive).text.toString())
        assertTrue(message().contains("不可用"))
        assertEquals(1, sent.size)
        ui.close()
    }

    @Test fun historyAndForegroundRequireOneExplicitApprovalAndNeverOpenAFilePicker() = with(History()) {
        enable()
        reference(-6, true)
        val id = capture(damaged = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val result = workflow().read(id)!!
        val entry = queue.entries().single()
        ui.current(entry, result)
        assertNull(latest())
        ui.visible(true)
        ui.current(entry, result)
        assertTrue(latest().findViewById<android.widget.TextView>(android.R.id.message).text.contains("-6 样本帧"))
        assertEquals("选择修复参考", latest().getButton(positive).text.toString())
        click(positive); select(); select()
        val message = latest().findViewById<android.widget.TextView>(android.R.id.message).text
        assertTrue(message.contains("188160") && message.contains("WAV") && message.contains("68/76"))
        click(android.content.DialogInterface.BUTTON_NEGATIVE)
        assertEquals(1, sent.size)
        ui.open(); waitWorker(); select(); click(positive); select(); select()
        assertEquals("下载并生成修复副本", latest().getButton(positive).text.toString())
        assertEquals(1, sent.size)
        click(positive); waitWorker()
        assertNull(org.robolectric.Shadows.shadowOf(activity).nextStartedActivityForResult)
        assertEquals(2, sent.size)
        assertEquals(CtdbVerdict.Phase.PUBLISHED, workflow().read(id)!!.phase)
        ui.close()
    }

    @Test fun workerUsesTheSameGrantAndCachedLookupWithoutMakingTocHitsIntoMatches() {
        enable()
        reference(6)
        consent.repository.prefetch(directDisc, consent.access()!!) { assertEquals(76L, it.getOrThrow().totalConfidence) }
        assertTrue(queue.history().isEmpty())
        val id = capture()
        assertFalse(queue.drainDirect({ false }, workflow()))
        val result = workflow(owner()).read(id)!!
        assertEquals(CtdbVerdict.Status.MATCHED, result.status)
        assertTrue(result.candidates.isEmpty())
        assertEquals(listOf(17L, 18L), result.records.map { it.reference.recordId })
        assertEquals(listOf(6, 6), result.records.map { it.matchOffset })
        val report = queue.entries().single { it.id == id }.text
        assertTrue(report, report.contains("整盘校验通过") && report.contains("+6 样本帧"))
        assertTrue(report, report.contains("68/76") && report.contains("8/76"))
        assertEquals(1, sent.size)
    }
}
