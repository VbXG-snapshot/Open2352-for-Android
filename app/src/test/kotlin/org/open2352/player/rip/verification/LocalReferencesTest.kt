// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.jobs.VerificationQueue
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LocalReferencesTest {
    @get:Rule val temp = TemporaryFolder()
    private fun capture(full: Boolean = true): String {
        val selection = listOf(VerificationTrack(1, 0, 300, true))
        val ends = if (full) "170:16:300" else "2:16:300|170:16:600"
        return VerificationJobStore(temp.root).begin(selection).use {
            it.beginTrack(1)
            it.write(ByteArray(300 * 2352))
            it.published("original.wav", "quality=1")
            it.commit("v=1;source=original;mode=SafeLocalConsistency;failed=0;ar=true;ctdb=true;offset=0;layout=1:16:0|$ends")
        }
    }
    private val xml = """<ctdb xmlns="http://db.cuetools.net/ns/mmd-1.0#"><entry crc32="1234abcd" confidence="3" toc="0:300"/></ctdb>"""

    @Test fun importsAssociateEvidenceByIdAndRejectConflictingDuplicates() {
        val id = capture()
        val refs = LocalReferences(temp.root)
        val a = """<entry id="17" crc32="1234abcd" confidence="68" toc="0:300"/>"""
        val b = a.replace("17", "18").replace("68", "8")
        fun compare(records: String) = refs.compare(id, VerificationDatabase.CTDB,
            (xml.substringBefore("<entry") + records + "</ctdb>").byteInputStream()) { false }
        val result = compare(a + b + a)
        assertEquals(1, Regex("记录 17 ·").findAll(result.text).count())
        assertEquals(1, Regex("记录 18 ·").findAll(result.text).count())
        assertTrue("An ID without a locator cannot use raw legacy repair", result.candidates.isEmpty())
        assertTrue(result.text, result.text.contains("68/76") && result.text.contains("8/76"))
        assertThrows(IllegalArgumentException::class.java) { compare(a + a.replace("68", "8")) }
    }

    @Test fun offlineXmlIsBoundToJobAndHistorySurvivesPcmCleanup() {
        val id = capture()
        val queue = VerificationQueue(temp.root)
        assertFalse(queue.drain({ false }, LocalVerification::report))
        val action = LocalReferences(temp.root)
        val result = action.compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }
        assertEquals(1, result.candidates.size)
        assertEquals(0x1234abcdL, result.candidates.single().crc32)
        assertTrue(result.text.contains("不匹配"))
        assertTrue(result.text.contains("本地文件"))
        assertEquals(id, queue.entries().first().id)
        assertEquals(result.text, queue.entries().first().text)
        VerificationJobStore(temp.root).cleanup(Long.MAX_VALUE)
        assertEquals(result.text, queue.history().first())
        assertThrows(IllegalStateException::class.java) {
            action.compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }
        }
    }

    @Test fun selectedReferenceRepairsOnlyItsBoundJobAndRecordsDerivedOutput() {
        val store = VerificationJobStore(temp.root)
        val original = ByteArray(300 * 2352)
        // A first-stride error in silence could disappear under a legal offset shift.
        val damaged = original.copyOf().also { it[original.size / 2] = 42 }
        val id = store.begin(listOf(VerificationTrack(1, 0, 300, true))).use {
            it.beginTrack(1); it.write(damaged); it.published("source.wav", "quality=1")
            it.commit("v=1;source=original;mode=SafeLocalConsistency;failed=0;ar=true;ctdb=true;offset=0;layout=1:16:0|170:16:300")
        }
        val crc = java.util.zip.CRC32().apply { update(original, 23520, original.size - 47040) }.value
        val input = xml.replace("1234abcd", crc.toString(16).padStart(8, '0'))
        val refs = LocalReferences(temp.root)
        val pressing = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
            .put(1).putInt(300).putInt(601).putInt(0x02000401).put(5).putInt(0).putInt(0).array()
        assertTrue(refs.compare(id, VerificationDatabase.ACCURATE_RIP, pressing.inputStream()) { false }.text.contains("不匹配"))
        val candidate = refs.compare(id, VerificationDatabase.CTDB, input.byteInputStream()) { false }.candidates.single()
        val out = temp.newFolder()
        val publisher = org.open2352.player.rip.verification.publication.RepairCopyPublisher {
            org.open2352.player.rip.RipOutputJob("copy", out, out, null)
        }
        val gate = org.open2352.player.rip.RipCommitGate()
        val wav = org.open2352.player.rip.verification.publication.RepairFormat.WAV
        val raw = ByteArray(188160)
        assertThrows(IllegalArgumentException::class.java) {
            refs.repair(id, candidate, raw.inputStream(), false, wav, publisher, gate)
        }
        assertTrue(out.listFiles()!!.isEmpty())
        val report = refs.repair(id, candidate, raw.inputStream(), true, wav, publisher, gate)
        assertTrue(report, report.contains("已发布 WAV 副本"))
        assertTrue(report, report.contains("AccurateRip 复验匹配"))
        assertEquals(report, VerificationQueue(temp.root).history().first())
        assertArrayEquals(original, out.listFiles()!!.single().readBytes().copyOfRange(44, 44 + original.size))
        store.acquire(id)!!.use { assertArrayEquals(damaged, it.tracks.single().pcm.open().use { stream -> stream.readBytes() }) }
    }

    @Test fun partialSelectionCannotOfferRepairAndMalformedFilesDoNotPublish() {
        val action = LocalReferences(temp.root)
        val partial = capture(false)
        val result = action.compare(partial, VerificationDatabase.CTDB,
            xml.replace("0:300", "0:300:600").byteInputStream()) { false }
        assertTrue(result.candidates.isEmpty())
        assertTrue(result.text.contains("覆盖不足"))
        val id = capture()
        for (input in listOf(xml.replace("300", "301"), "<!DOCTYPE x>", " ".repeat(262145))) {
            assertThrows(IllegalArgumentException::class.java) {
                action.compare(id, VerificationDatabase.CTDB, input.byteInputStream()) { false }
            }
        }
        assertEquals(1, VerificationQueue(temp.root).history().size)
    }

    @Test fun dbarComparesBothVersionsWithoutGuessingVersionOrUsingZeroConfidence() {
        val id = capture()
        val dbar = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN)
            .put(1).putInt(300).putInt(601).putInt(0x02000401).put(5).putInt(0).putInt(0).array()
        val action = LocalReferences(temp.root)
        val report = action.compare(id, VerificationDatabase.ACCURATE_RIP, dbar.inputStream()) { false }
        assertTrue(report.text, report.text.contains("V1/V2 匹配"))
        assertTrue(report.candidates.isEmpty())
        dbar[13] = 0
        val empty = action.compare(id, VerificationDatabase.ACCURATE_RIP, dbar.inputStream()) { false }
        assertFalse(empty.text.contains("V1/V2 匹配"))
        assertTrue(empty.text.contains("无有效参考"))
    }
}
