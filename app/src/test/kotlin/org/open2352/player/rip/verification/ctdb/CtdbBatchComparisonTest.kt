// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.util.concurrent.Executor
import kotlin.io.encoding.Base64
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.verification.LocalReferences
import org.open2352.player.rip.verification.LocalVerification
import org.open2352.player.rip.verification.VerificationDatabase
import org.open2352.player.rip.verification.net.LookupResult
import org.open2352.player.rip.verification.net.LookupStatus
import org.open2352.player.rip.verification.net.Reference
import org.open2352.player.rip.verification.PcmArtifact
import org.open2352.player.rip.verification.VerificationJobStore

/** Synthetic HTTPS responses and instrumented local PCM. No production connections. */
class CtdbBatchComparisonTest {
    @get:Rule val temp = TemporaryFolder()
    private val active = VerificationCancellation { false }
    private val opens = IntArray(2)
    private val bytesRead = LongArray(2)
    private val silence = Array(2) { i -> ByteArray((300 + i) * 2352) }
    private val layout get() = org.open2352.player.rip.secure.VerificationDiscLayout(listOf(
        directDisc.tracks.first(), directDisc.tracks.last().copy(endLbaExclusive = 300 + silence[1].size / 2352)
    ), 300 + silence[1].size / 2352)
    private val sources = directDisc.tracks.associate { track ->
        val index = track.number - 1
        track.number to CompletedPcmAccess {
            opens[index]++
            object : java.io.ByteArrayInputStream(silence[index]) {
                override fun read(b: ByteArray, off: Int, len: Int): Int = super.read(b, off, len).also {
                    if (it > 0) bytesRead[index] += it
                }
            }
        }
    }

    private fun assertPasses(count: Int) {
        assertArrayEquals(intArrayOf(count, count), opens)
        assertArrayEquals(LongArray(2) { silence[it].size.toLong() * count }, bytesRead)
    }

    private fun capture(revision: Long? = null): String {
        val raw = "1:16:0|2:16:300|170:16:${layout.leadOutLba}"
        return VerificationJobStore(temp.root).begin(layout.tracks).use { capture ->
            for (n in 1..2) {
                capture.beginTrack(n)
                capture.write(silence[n - 1])
                capture.published("original-$n", "local")
            }
            if (revision != null) CtdbDirectStateV1.bind(temp.root, capture, raw, revision, CtdbQueryStatus.PENDING)
            capture.commit("v=1;generation=3;mode=SafeLocalConsistency;policy=AllowLocalConsistency;source=original;" +
                "offset=unknown;ar=false;ctdb=true;failed=0;layout=$raw")
        }
    }

    private fun compare(xml: String, stop: VerificationCancellation = active): CtdbVerdict {
        assertTrue(parseCtdbDirectXml(xml, layout).entries.isNotEmpty())
        val root = temp.root
        val client = offlineClient(recovery = true) { url ->
            assertEquals("/lookup2.php", url.path)
            OfflineHttps(url, bytes = xml.toByteArray())
        }
        val inline = Executor { it.run() }
        val owner = CtdbDirectConsent({ root }, true, true, CtdbLookupRepository(client, inline), inline, { true })
        val choice = owner.commit(CtdbDirectChoice.confirmed(CtdbLocalChoices(true, false, true)))!!
        val workflow = CtdbDirectWorkflow(owner, CtdbRecoveryDownload(client))
        val store = VerificationJobStore(root)
        val id = capture(choice.revision)
        store.acquire(id)!!.use { lease ->
            // Swap only the input capability after the real lease's integrity pass. The
            // counting streams serve byte-identical PCM, including excluded edges.
            val tracks = lease.tracks as MutableList<PcmArtifact>
            for ((i, item) in tracks.withIndex()) tracks[i] = PcmArtifact(item.track, item.length, item.sha256,
                item.output, item.quality, sources.getValue(item.track.number))
            workflow.report(lease, stop)
        }
        return workflow.read(id)!!
    }

    private fun response(crc: String, distinct: Boolean = true): String = directXml((1..256).joinToString("") { id ->
        val locator = ByteArray(16).apply {
            if (distinct) { this[14] = id.toByte(); this[15] = (id ushr 8).toByte() }
        }
        directRecord(id.toLong(), id + 1,
            """stride="5880" npar="8" syndrome="${Base64.encode(locator)}" hasparity="/parity/$id.bin""""
        ).replace("e4271471", crc).replace("0:300:601", directToc(layout))
    })

    @Test fun batchAndSummariesRetainAllSixOracleOffsetsAndDuplicateWitnesses() = with(CtdbOracle) {
        val disc = CtdbOracle.layout
        val pcm = pcm(image())
        val toc = Ctdb.tocId(disc)!!
        val entries = vectors.mapIndexed { i, v -> Ctdb.Entry(toc, v.crc, 2, i + 1L) }
        val summaries = Ctdb.matchSummaries(disc, pcm, active, entries + entries)!!
        assertEquals(vectors.size, summaries.size)
        val locators = entries.zip(vectors).associate { (entry, v) -> entry.recordId!! to v.locator }
        val offsets = CtdbOffsetResolver.resolveBatch(disc, pcm, locators + (99L to vectors[1].locator), active).offsets
        vectors.forEachIndexed { index, v ->
            val summary = summaries.getValue(v.crc)
            assertEquals(1, summary.count)
            assertEquals(v.offset, summary.uniqueOffset)
            assertEquals(v.offset, offsets[index + 1L])
        }
        assertEquals(6, offsets[99L])
    }

    @Test fun sameCrcDoesNotShareAnEligibleLocatorOrAuthorizationWithOtherIds() {
        val v = CtdbOracle.vectors.single { it.offset == -6 }
        val damaged = v.damaged()
        damaged.copyInto(silence[0], endIndex = silence[0].size)
        damaged.copyInto(silence[1], startIndex = silence[0].size)
        val xml = directXml((1L..256L).joinToString("") { id ->
            val witness = if (id == 5L) Base64.encode(ByteArray(16)) else v.base64
            val stride = if (id == 4L) 11760 else 5880
            val path = if (id == 3L) "" else " hasparity=\"/parity/$id.bin\""
            directRecord(id, if (id <= 5L) 2 else 1,
                """stride="$stride" npar="8" syndrome="$witness"$path""").replace("e4271471", v.crc.toString(16))
        })
        val result = compare(xml)
        assertEquals(CtdbVerdict.Status.MISMATCHED, result.status)
        assertEquals(listOf(1L, 2L), result.candidates.map { it.reference.recordId })
        assertTrue(result.candidates.all { it.repairOffset == -6 })
        assertEquals(261L, result.totalConfidence)
        assertPasses(3)
    }

    @Test fun unsupportedRecoveryStillKeepsTheComparedCrcAndEveryId() {
        val unsupported = directRecord(1, 68, """stride="5880" npar="4" syndrome="AAAAAAAAAAA=" hasparity="/parity/1.bin"""")
        val result = compare(directXml(unsupported + directRecord(2, 8)))
        assertEquals(CtdbVerdict.Status.MISMATCHED, result.status)
        assertNull(result.failure)
        assertEquals(listOf(1L, 2L), result.records.map { it.reference.recordId })
        assertEquals(76L, result.totalConfidence)
        assertTrue(result.describe(), result.describe().contains("记录 1 · 修复参数不受支持"))
        assertTrue(result.candidates.isEmpty())
        assertPasses(2)
    }

    @Test fun unsupportedParityDepthCannotSuppressAValidSilentMatch() {
        val extra = """stride="5880" npar="4" syndrome="AAAAAAAAAAA=" hasparity="/parity/1.bin""""
        val result = compare(directXml(directRecord(1, 68, extra).replace("e4271471", "4d7a5233") + directRecord(2, 8)))
        assertEquals(CtdbVerdict.Status.MATCHED, result.status)
        assertEquals(listOf(11761, 0), result.records.map { it.matchCount })
        assertEquals(76L, result.totalConfidence)
        assertTrue(result.describe(), result.describe().contains("记录 1 · 修复参数不受支持"))
        assertPasses(2)
    }

    @Test fun unverifiedStrideMustNotBorrowAnIdenticalChecksumsOffset() {
        val extra = """stride="11760" npar="8" syndrome="AAAAAAAAAAAAAAAAAAAAAA==" hasparity="/parity/1.bin""""
        val result = compare(directXml(directRecord(1, 68, extra) + directRecord(2, 8)).replace("e4271471", "4d7a5233"))
        assertEquals(CtdbVerdict.Status.MATCHED, result.status)
        assertEquals(listOf(0, 11761), result.records.map { it.matchCount })
        assertEquals(76L, result.totalConfidence)
        assertTrue(result.describe(), result.describe().contains("记录 1 · CRC 窗口未验证"))
        assertPasses(2)
    }

    @Test fun untrustedLocatorUrlsDoNotStartAMomentScan() {
        val result = compare(response("12345678").replace("/parity/", "https://outside.invalid/parity/"))
        assertEquals(CtdbVerdict.Status.MISMATCHED, result.status)
        assertEquals(256, result.records.size)
        assertTrue(result.candidates.isEmpty())
        assertPasses(2)
    }

    @Test fun onlyUnknownCrcWindowsRetainRecordsWithoutClaimingADiscMismatch() {
        val xml = directXml(directRecord(5L, 34, """stride="11760" npar="8""""))
        val result = compare(xml)
        assertEquals(CtdbVerdict.Status.FAILED, result.status)
        assertEquals(CtdbDirectException.Kind.UNSUPPORTED, result.failure)
        assertEquals(34L, result.totalConfidence)
        assertFalse(result.records.single().reference.entry.checksumSupported)
        assertTrue(result.details.contains("记录 5 · CRC 窗口未验证"))
        assertTrue(result.candidates.isEmpty())
        assertPasses(1) // only the independent CTDBID, not an unverified CRC sweep
        val manual = LocalReferences(temp.root).compare(capture(), VerificationDatabase.CTDB, xml.byteInputStream(), active)
        assertTrue(manual.text.contains("CRC 窗口未验证"))
        assertFalse(manual.text.contains("不匹配"))
    }

    @Test fun manualAndOfflineSilentMatchesDoNotUseTheDetailedLimit() {
        val id = capture()
        val xml = directXml((1L..6).joinToString("") { directRecord(it, it.toInt()) }).replace("e4271471", "4d7a5233")
        val manual = LocalReferences(temp.root).compare(id, VerificationDatabase.CTDB, xml.byteInputStream(), active)
        assertEquals(manual.text, 6, manual.text.lines().count { it.contains("偏移不唯一") && it.contains("/21") })
        assertFalse(manual.text.contains("覆盖不足"))
        assertTrue(manual.candidates.isEmpty())
        val offline = VerificationJobStore(temp.root).acquire(id)!!.use { lease ->
            LocalVerification.compare(lease, active) {
                LookupResult(LookupStatus.OK, List(6) { Reference(0, 0x4d7a5233L, 1, it + 1, 0) })
            }
        }
        assertEquals(offline, 6, offline.lines().count { it.contains("偏移不唯一") })
    }

    @Test fun manualLocatorBatchDoesNotRescanTheDiscForEachWitness() {
        // 256 independently bound records, sharing a *valid*, ambiguous witness. The old
        // loop needs > 15,000 scan checks after the CRC sweep alone. A shared batch does not.
        val id = capture()
        var checks = 0
        val manual = LocalReferences(temp.root).compare(id, VerificationDatabase.CTDB,
            response("12345678", distinct = false).byteInputStream()) { ++checks > 18000 }
        assertTrue(manual.candidates.isEmpty())
        assertEquals(256, manual.text.lines().count { it.contains("/33152") })
    }

    @Test fun manualComparisonUsesExactlyTwoPassesFor256DistinctWitnesses() {
        val entries = Ctdb.parseResponse(response("12345678"), layout)!!
        val result = Ctdb.compareManual(layout, sources, active, entries, allowRepair = true)!!
        assertTrue(result.matches.isEmpty())
        assertTrue(result.localization.offsets.isEmpty())
        assertNull(result.localization.limitation)
        assertPasses(2)
    }

    @Test fun deadlineAfterAProvenCandidateDiscardsAllPartialResults() = with(CtdbOracle) {
        val disc = CtdbOracle.layout
        val pcm = pcm(image())
        val first = mapOf(1L to vectors.first().locator)
        var checks = 0L
        val completed = CtdbOffsetResolver.resolveBatch(disc, pcm, first, active) { ++checks }
        assertEquals(0, completed.offsets[1L])
        var progress = 0L
        val expired = CtdbOffsetResolver.resolveBatch(disc, pcm, first + (2L to vectors[1].locator), active) {
            if (++progress > checks + 100) 180_000_000_000L else 0L
        }
        assertTrue(expired.offsets.isEmpty())
        assertNotNull(expired.limitation)
    }

    @Test fun impossibleShortenedRootsExhaustOnlyLocalizationAndRetainTheCrcVerdict() {
        // Two valid GF roots, both beyond the 58 rows of this shortened block. Each
        // witness passes the recurrence and forces a real search with no legal roots.
        fun shift(value: Int, power: Int): Int {
            var x = value
            repeat(power) { x = (x shl 1) xor if (x < 32768) 0 else 0x1100b }
            return x
        }
        val xml = directXml((1..64).joinToString("") { id ->
            val locator = ByteArray(16)
            for (k in 0..7) {
                val s = shift(id, 64 * k) xor shift(id, 65 * k)
                locator[k * 2] = s.toByte()
                locator[k * 2 + 1] = (s ushr 8).toByte()
            }
            directRecord(id.toLong(), 2,
                """stride="5880" npar="8" syndrome="${Base64.encode(locator)}" hasparity="/parity/$id.bin"""")
        })
        val result = compare(xml)
        assertEquals(CtdbVerdict.Status.MISMATCHED, result.status)
        assertNull(result.failure)
        assertEquals((1L..64L).toList(), result.records.map { it.reference.recordId })
        assertEquals(128L, result.totalConfidence)
        assertTrue(result.records.all { it.matchCount == 0 && it.repairOffset == null })
        assertTrue(result.candidates.isEmpty())
        assertTrue(result.details, result.details.contains("定位计算已达上限"))
        assertPasses(3)
        val manual = LocalReferences(temp.root).compare(capture(), VerificationDatabase.CTDB, xml.byteInputStream(), active)
        assertEquals(64, manual.text.lines().count { it.contains("/128") && it.contains("不匹配") })
        assertTrue(manual.text.contains("定位计算已达上限"))
        assertTrue(manual.candidates.isEmpty())
    }

    @Test fun realisticDiscsAreNotRefusedBeforeScanningAnyActualWork() {
        // Use exact lengths, but cancel at the first physical read instead of allocating
        // three 600+ MiB images. The previous preflight incorrectly rejected each one.
        for ((minutes, count) in listOf(60 to 4, 74 to 3, 80 to 3)) {
            val sectors = minutes * 60 * 75
            val longDisc = org.open2352.player.rip.secure.VerificationDiscLayout(
                listOf(directDisc.tracks.first().copy(endLbaExclusive = sectors)), sectors)
            val rows = CtdbWindow.create(longDisc, 0)!!.rows
            assertTrue(rows * 11759L * count > 1_000_000_000L)
            var started = false
            val input = CompletedPcmAccess { started = true; ByteArray(0).inputStream() }
            val witnesses = (1L..count.toLong()).associateWith { id -> ByteArray(16).apply { this[15] = id.toByte() } }
            assertThrows(java.util.concurrent.CancellationException::class.java) {
                CtdbOffsetResolver.resolveBatch(longDisc, mapOf(1 to input), witnesses, VerificationCancellation { started })
            }
            assertTrue(started)
        }
    }

    @Test fun deadlineInsideMomentScanIsNotCancellationOrPartialEvidence() {
        val result = CtdbOffsetResolver.resolveBatch(layout, sources, mapOf(1L to ByteArray(16)), active) {
            if (bytesRead[0] > 0) 180_000_000_000L else 0L
        }
        assertTrue(result.offsets.isEmpty())
        assertTrue(result.limitation!!.contains("定位计算已达上限"))
        assertArrayEquals(intArrayOf(1, 0), opens)
    }

    @Test fun detailedLegacyMatchesRefuseOversizedExpansionRatherThanReturnAPartialList() {
        val entries = parseCtdbDirectXml(response("4d7a5233"), layout).entries.map { it.entry }
        assertNull(Ctdb.matchOffsets(layout, sources, active, entries))
        assertEquals(65280, Ctdb.matchOffsets(layout, sources, active, entries, 127)!!.size)
        assertNull(Ctdb.matchOffsets(layout, sources, active, entries, 128)) // 65792 would exceed 65536
        assertPasses(3)
    }

    @Test fun immediateLowerSearchBoundaryStillComparesAllRecords() {
        // 332 rows x 11759 columns x 256 witnesses = 999,420,928 positions.
        silence[1] = ByteArray((3340 - 300) * 2352)
        val result = compare(response("12345678"))
        assertEquals(CtdbVerdict.Status.MISMATCHED, result.status)
        assertEquals(256, result.records.size)
        assertPasses(3)
    }

    @Test fun invalidDeltasDoNotSpendHypotheticalRootSearchWork() {
        // 333 rows x 11759 columns x 256 witnesses > 1 billion potential positions,
        // but all fail recurrence validation before the first Chien position.
        silence[1] = ByteArray((3350 - 300) * 2352)
        val result = compare(response("12345678"))
        assertEquals(CtdbVerdict.Status.MISMATCHED, result.status)
        assertNull(result.failure)
        assertEquals(256, result.records.size)
        assertFalse(result.details.contains("定位计算已达上限"))
        assertPasses(3)
    }

    @Test fun identicalLocatorsAreChargedOnlyOnceEvenForDifferentIds() {
        silence[1] = ByteArray((3350 - 300) * 2352)
        val result = compare(response("12345678", distinct = false))
        assertEquals(CtdbVerdict.Status.MISMATCHED, result.status)
        assertEquals(256, result.records.size)
        assertTrue(result.candidates.isEmpty()) // all offsets are plausible
        assertPasses(3)
    }

    @Test fun cancellationDuringLocatorSearchNeverReadsAnotherTrack() {
        var probes = 0
        assertThrows(java.util.concurrent.CancellationException::class.java) {
            compare(response("12345678"), VerificationCancellation {
                bytesRead[1] >= 2L * silence[1].size && ++probes > 15000
            })
        }
        assertPasses(2)
    }

    @Test fun silentDiscKeepsAllIdsAndConfidenceWithoutExpandingThreeMillionMatches() {
        val result = compare(response("4d7a5233"))
        assertEquals(CtdbVerdict.Status.MATCHED, result.status)
        assertEquals((1L..256L).toList(), result.records.map { it.reference.recordId })
        assertEquals((2..257).toList(), result.records.map { it.reference.entry.confidence })
        assertEquals(33152L, result.totalConfidence)
        assertTrue(result.records.all { it.matchCount == 11761 && it.matchOffset == null })
        assertTrue(result.candidates.isEmpty())
        assertPasses(2) // CRC sweep + LocalVerification's independent CTDBID, no locator scan.
    }

    @Test fun distinctMismatchingLocatorsShareOneMomentScan() {
        val result = compare(response("12345678"))
        assertEquals(CtdbVerdict.Status.MISMATCHED, result.status)
        assertEquals(256, result.records.size)
        assertTrue(result.records.all { it.matchCount == 0 && it.repairOffset == null })
        assertPasses(3) // CRC sweep, one locator scan, independent report CTDBID.
    }
}
