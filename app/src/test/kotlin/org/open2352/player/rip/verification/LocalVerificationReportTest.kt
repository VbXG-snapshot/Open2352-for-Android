// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.RipOutputJob
import org.open2352.player.rip.verification.ctdb.CtdbOracle
import org.open2352.player.rip.verification.ctdb.directXml
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.rip.verification.net.Replies
import org.open2352.player.rip.verification.publication.RepairCopyPublisher
import org.open2352.player.rip.verification.publication.RepairFormat
import org.open2352.player.rip.verification.repair.CtdbRecovery

class LocalVerificationReportTest {
    @get:Rule val temp = TemporaryFolder()
    private val store by lazy { VerificationJobStore(temp.root) }
    private val out by lazy { temp.newFolder() }
    private val publisher = RepairCopyPublisher { RipOutputJob(it, out, out, null) }
    private val vector = CtdbOracle.vectors.single { it.offset == 6 }

    private fun capture(pcm: ByteArray) = store.begin(CtdbOracle.layout.tracks).use { job ->
        for (track in CtdbOracle.layout.tracks) {
            job.beginTrack(track.number)
            job.write(pcm.copyOfRange(track.beginLba * 2352, track.endLbaExclusive * 2352))
            job.published("source-${track.number}.wav", "quality=1")
        }
        job.commit("v=1;source=original;mode=SafeLocalConsistency;failed=0;ar=false;ctdb=true;offset=unknown;layout=1:16:0|2:16:303|170:16:601")
    }

    private fun repair(id: String, tracks: String = "c68d85ab 7f53afa3"): String {
        val xml = directXml(listOf(71, 72).joinToString("") {
            """<entry id="$it" crc32="369f41ce" confidence="3" toc="0:303:601" stride="5880" npar="8"
                syndrome="${vector.base64}" trackcrcs="$tracks"/>"""
        })
        val refs = LocalReferences(temp.root)
        val candidates = refs.compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }.candidates
        assertEquals(listOf(71L, 72L), candidates.map { it.recordId })
        val matrix = CtdbRecovery.syndrome(CtdbOracle.layout, CtdbOracle.pcm(CtdbOracle.image()), vector.offset) { false }!!
        return refs.repair(id, candidates.last(), matrix.inputStream(), true, RepairFormat.WAV, publisher, RipCommitGate())
    }

    @Test fun selectedRecordAndShiftedReverificationSurviveInHistoryWithoutRewritingEarlierReports() {
        val damaged = vector.damaged()
        val id = capture(damaged)
        val queue = VerificationQueue(temp.root)
        val old = "历史报告\r\n原文保留。\n"
        queue.record(id, old) { false }
        val report = repair(id)
        assertTrue(report, report.contains("CTDB 复验通过，已发布 WAV 副本"))
        assertTrue(report, report.contains("目标记录 72"))
        assertFalse(report.contains("记录 71"))
        val before = CRC32().apply { update(damaged, 23544, 58 * 23520) }.value.toString(16).padStart(8, '0')
        for (detail in listOf("偏移 +6 样本帧", "CRC $before → 369f41ce", "stride 5880 · npar 8",
            "保护字节 [23544, 1387704)；首 23544、尾 25848 字节未覆盖",
            "纠错 5 处，字节位置：23544, 517464, 712654, 712656, 1364184",
            "轨 1 CRC c68d85ab 复验通过", "轨 2 CRC 7f53afa3 复验通过")) {
            assertTrue("$detail\n$report", report.contains(detail))
        }
        assertEquals(report, queue.history().first())
        assertEquals(old, queue.history().last())
    }

    @Test fun missingRecordIdAndTrackChecksAreExplicitAndLargePatchListsAreBounded() {
        val damaged = ByteArray(601 * 2352).apply { repeat(65) { this[470400 + 2 * it] = 1 } }
        val id = capture(damaged)
        val refs = LocalReferences(temp.root)
        val xml = directXml("""<entry crc32="4d7a5233" confidence="3" toc="0:303:601"/>""")
        val candidate = refs.compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }.candidates.single()
        val report = refs.repair(id, candidate, ByteArray(CtdbRecovery.SYNDROME_BYTES).inputStream(), true,
            RepairFormat.WAV, publisher, RipCommitGate())
        assertTrue(report, report.contains("已发布 WAV 副本"))
        assertTrue(report, report.contains("未提供记录 ID") && report.contains("未提供轨级 CRC"))
        assertTrue(report, report.contains("纠错 65 处，字节位置：470400, 470402"))
        assertTrue(report, report.contains("仅列前 64 处"))
        assertFalse(report.lineSequence().single { it.startsWith("纠错 ") }.contains("470528"))
    }

    @Test fun failedTrackReverificationCannotReportUnverifiedCorrectionsOrPublication() {
        val report = repair(capture(vector.damaged()), "c68d85ab 7f53afa2")
        assertTrue(report, report.contains("目标记录 72") && report.contains("未完成复验"))
        for (claim in listOf("复验通过", "已发布 WAV", " → ", "纠错 ", "未提供轨级 CRC")) {
            assertFalse(report, report.contains(claim))
        }
    }

    @Test fun partialPublicationKeepsVerifiedEvidenceAndOnlyTheCommittedOutput() {
        out.resolve("02-repaired.wav").writeText("occupied")
        val report = repair(capture(vector.damaged()))
        assertTrue(report, report.contains("未完成全部发布") && report.contains("01-repaired.wav"))
        assertFalse(report.contains("已发布 WAV") || report.contains("02-repaired.wav"))
        assertTrue(report, report.contains("目标记录 72") && report.contains("纠错 5 处"))
    }

    private fun lookup(size: Int): String = store.acquire(capture(CtdbOracle.image()))!!.use { lease ->
        val records = (1..size).joinToString(",") {
            val crc = if (it == 256) "d08971a7" else "00000000"
            """{"track":0,"checksum":"$crc","version":1,"confidence":$it,"offset":0}"""
        }
        LocalVerification.compare(lease, { false }) { op ->
            Replies.lookup("""{"version":1,"database":"CTDB","status":"OK","records":[$records]}""", op)
        }
    }

    @Test fun v1ComparesEveryRecordAtTheLocalLimit() {
        val report = lookup(256)
        assertEquals(256, report.lineSequence().count { it.contains("置信度") })
        assertTrue(report, report.contains("d08971a7 匹配，偏移 0 帧，置信度 256"))
    }

    @Test fun oversizedV1RepliesExplainTheLimitWithoutPublishingAPartialVerdict() {
        for (size in listOf(257, 1024)) {
            val report = lookup(size)
            assertTrue(report, report.contains("记录超出本机比对上限，未比对"))
            for (claim in listOf("匹配", "置信度", "未收录", "无法比对参考记录")) assertFalse(report, report.contains(claim))
        }
    }
}
