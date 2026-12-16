// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.util.UUID
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.verification.ctdb.CtdbVerdict.Record
import org.open2352.player.rip.verification.ctdb.CtdbVerdict.Status
import org.open2352.player.rip.verification.publication.RepairFormat

class CtdbVerdictTest {
    @get:Rule val temp = TemporaryFolder()
    private val unknown = record(1, 68, directEvidence.replace("5880", "11760"))
    private val valid = record(2, 8, directEvidence)
    private val unsupportedRepair = record(3, 5, """stride="5880" npar="4" syndrome="AAAAAAAAAAA=" hasparity="/parity/3.bin"""")

    private fun record(id: Long, confidence: Int, extra: String): Record {
        val ref = parseCtdbDirectXml(directXml(directRecord(id, confidence, extra)), directDisc).entries.single()
        return Record(ref, 0, null)
    }

    private fun freshAndReloaded(status: Status, records: List<Record>, details: String = "",
                                 check: (CtdbVerdict, String) -> Unit) {
        val id = UUID.randomUUID().toString()
        temp.newFolder("verification-jobs", id)
        val verdict = CtdbVerdict(id, 1, "digest", Long.MAX_VALUE, 601L * 2352, status, records,
            failure = if (status == Status.FAILED) CtdbDirectException.Kind.UNSUPPORTED else null, details = details)
        CtdbVerdictStore(temp.root).save(verdict)
        val loaded = CtdbVerdictStore(temp.root).read(id)!!
        assertEquals(verdict.describe(), loaded.describe())
        for (state in listOf(verdict, loaded)) check(state, state.describe())
    }

    @Test fun soleUnverifiedCrcHasNoComparisonOrImpliedDenominator() {
        freshAndReloaded(Status.FAILED, listOf(unknown), "记录 1 · ${unknown.reference.entry.profileNote}") { state, text ->
            assertTrue(text, text.contains("CRC 窗口未验证") && text.contains("未比对"))
            assertTrue(text, text.contains("置信度 68") && !text.contains("68/"))
            assertFalse(text, text.contains("不匹配") || text.contains("校验通过") || text.contains("可尝试修复"))
            assertEquals(1, text.lines().count { it.startsWith("记录 1 ·") })
            assertTrue(state.candidates.isEmpty())
        }
    }

    @Test fun mixedValidMismatchKeepsUnsupportedRepairAndLocalizationNotes() {
        val notes = "记录 1 · ${unknown.reference.entry.profileNote}\n记录 3 · ${unsupportedRepair.reference.entry.profileNote}\n定位计算已达上限"
        freshAndReloaded(Status.MISMATCHED, listOf(unknown, valid, unsupportedRepair), notes) { state, text ->
            assertEquals(81L, state.totalConfidence)
            val unverified = text.lines().single { it.startsWith("记录 1 ·") }
            assertTrue(unverified, unverified.contains("未比对") && unverified.contains("置信度 68"))
            assertFalse(unverified, unverified.contains("不匹配") || unverified.contains("偏移"))
            assertFalse(text, text.contains("/81") || text.contains("/13"))
            for (id in 2..3) assertTrue(text, text.lines().any { it.startsWith("记录 $id ·") && it.contains("不匹配") })
            assertTrue(text, text.contains("修复参数不受支持") && text.contains("定位计算已达上限"))
            assertFalse(text, text.contains("可尝试修复"))
        }
    }

    @Test fun olderSnapshotCannotUseUnsupportedMatchOrRecoveryFields() {
        val stale = unknown.copy(matchCount = 1, matchOffset = 6, repairOffset = 6, downloadBytes = 188160)
        freshAndReloaded(Status.MISMATCHED, listOf(stale)) { state, text ->
            assertTrue(state.candidates.isEmpty())
            assertThrows(IllegalArgumentException::class.java) { state.offer(1L, RepairFormat.WAV) }
            assertTrue(text, text.contains("CRC 窗口未验证"))
            for (invalid in listOf("不匹配", "通过", "偏移", "保护字节", "可尝试修复")) assertFalse(text, text.contains(invalid))
        }
    }

    @Test fun olderUnsupportedOnlyMatchIsNeverDescribedAsVerified() {
        freshAndReloaded(Status.MATCHED, listOf(unknown.copy(matchCount = 11761))) { _, text ->
            assertTrue(text, text.contains("未比对"))
            assertFalse(text, text.contains("通过") || text.contains("匹配") || text.contains("偏移"))
        }
    }

    @Test fun unsupportedHistoricalHitCannotPromoteAnotherRecordsMismatch() {
        val stale = unknown.copy(matchCount = 1, matchOffset = 6)
        freshAndReloaded(Status.MATCHED, listOf(stale, valid)) { _, text ->
            assertFalse(text, text.contains("通过") || text.contains("保护字节"))
            assertTrue(text, text.lines().single { it.startsWith("记录 1 ·") }.contains("未比对"))
            assertTrue(text, text.lines().single { it.startsWith("记录 2 ·") }.contains("不匹配"))
        }
    }

    @Test fun unverifiedOldPublicationKeepsItsLocationWithoutClaimingVerification() {
        val id = UUID.randomUUID().toString()
        temp.newFolder("verification-jobs", id)
        val state = CtdbVerdict(id, 1, "digest", Long.MAX_VALUE, 601L * 2352, Status.MISMATCHED,
            listOf(unknown.copy(repairOffset = 6, downloadBytes = 188160)), phase = CtdbVerdict.Phase.PUBLISHED,
            selectedId = 1, format = RepairFormat.WAV, outputs = mapOf(1 to "old-repair.wav"))
        CtdbVerdictStore(temp.root).save(state)
        for (v in listOf(state, CtdbVerdictStore(temp.root).read(id)!!)) {
            val text = v.describe()
            assertTrue(text, text.contains("old-repair.wav") && text.contains("CRC 窗口未验证"))
            assertFalse(text, text.contains("通过") || text.contains("不匹配") || text.contains("定位偏移"))
            assertTrue(v.candidates.isEmpty())
        }
    }

    @Test fun mixedVerifiedHitDoesNotLendItsOffsetToAnotherProfile() {
        freshAndReloaded(Status.MATCHED, listOf(unknown, valid.copy(matchCount = 1, matchOffset = -6))) { _, text ->
            assertTrue(text, text.contains("整盘校验通过"))
            assertTrue(text, text.lines().single { it.startsWith("记录 1 ·") }.contains("未比对"))
            assertTrue(text, text.lines().single { it.startsWith("记录 2 ·") }.contains("匹配偏移 -6"))
            assertEquals(1, text.lines().count { it.startsWith("保护字节") })
        }
    }

    @Test fun comparableChecksumsKeepTheirDenominatorEvenWithUnsupportedRecovery() {
        freshAndReloaded(Status.MISMATCHED, listOf(valid, unsupportedRepair)) { _, text ->
            assertTrue(text, text.contains("置信度 8/13") && text.contains("置信度 5/13"))
            assertTrue(text, text.contains("整盘不匹配") && text.contains("修复参数不受支持"))
        }
    }
}
