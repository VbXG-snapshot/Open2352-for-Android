// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.File
import java.util.concurrent.Executor
import kotlin.io.encoding.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.rip.RipOutputJob
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.rip.verification.publication.RepairFormat
import org.open2352.player.rip.verification.repair.CtdbRecovery
import org.robolectric.RobolectricTestRunner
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
    private fun owner() = CtdbDirectConsent({ root }, true, true, CtdbLookupRepository(client, Executor { it.run() }),
        Executor { it.run() }, { true })
    private val consent = owner()
    private fun enable() = consent.commit(CtdbDirectChoice.confirmed(CtdbLocalChoices(true, false, true)))!!
    private fun capture(damaged: Boolean = false, bound: Boolean = true, ar: Boolean = false) = store.begin(directDisc.tracks).use { sink ->
        for ((number, bytes) in pcm) {
            sink.beginTrack(number)
            sink.write(if (damaged) bytes.copyOf().also { it[bytes.size / 2]++ } else bytes)
            sink.published("original-$number.wav", "local")
        }
        if (bound) CtdbDirectStateV1.bind(root, sink, raw, consent.access()!!.revision, CtdbQueryStatus.PENDING)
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

    @Test fun sameCaptureOfflineEvidenceIsMandatoryAndNeverSent() {
        enable()
        reference(6, true)
        val id = capture(damaged = true, ar = true)
        assertFalse(queue.drainDirect({ false }, workflow()))
        val local = org.open2352.player.rip.verification.LocalReferences(root)
        val header = java.nio.ByteBuffer.allocate(31).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            .put(2).putInt(901).putInt(2404).putInt(0x08000802)
        repeat(2) { header.put(5).putInt(0).putInt(0) }
        local.compare(id, org.open2352.player.rip.verification.VerificationDatabase.ACCURATE_RIP,
            header.array().inputStream()) { false }
        val offer = workflow().read(id)!!.offer(17, RepairFormat.WAV)
        val result = CtdbDirectWorkflow(consent, CtdbRecoveryDownload(client), local).repair(offer, publisher)
        assertEquals(CtdbVerdict.Phase.FAILED, result.phase)
        assertTrue(copies.isEmpty())
        assertEquals(listOf("/lookup2.php", "/parity/17.bin"), sent.map { it.url.path })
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
        recovery: CtdbRecoveryDownload = CtdbRecoveryDownload(client)
    ) {
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val output = org.open2352.player.ui.ripping.RipOutputAccess(activity, activity.getPreferences(0),
            org.open2352.player.ui.album.DiscAlbumSession(), { false }, { fail() }, { fail() }, {}, {}, {})
        val ui = org.open2352.player.ui.ripping.VerificationHistory(activity, output, owner, recovery, publisher)
        fun latest() = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        fun idle() = org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        fun waitWorker() {
            org.open2352.player.rip.verification.jobs.VerificationJobs.worker.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
            idle()
        }
        fun click(button: Int) { latest().getButton(button).performClick(); idle() }
        fun select(index: Int = 0) { latest().listView.performItemClick(null, index, index.toLong()); idle() }
        val positive = android.content.DialogInterface.BUTTON_POSITIVE
        fun message() = latest().findViewById<android.widget.TextView>(android.R.id.message).text.toString()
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
