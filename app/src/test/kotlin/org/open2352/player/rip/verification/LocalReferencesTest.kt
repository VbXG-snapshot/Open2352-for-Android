// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.jobs.VerificationQueue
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

    @Test fun v1ChoiceAloneDoesNotBindButAnyLegacyEvidenceBlocksRepairAndPreservesHistory() {
        val id = capture()
        val queue = VerificationQueue(temp.root)
        val historical = "AccurateRip dBAR · V2 匹配\r\n历史证据不可改写。\n"
        queue.record(id, historical) { false }
        val job = temp.root.resolve("verification-jobs/$id")
        fun compare() = LocalReferences(temp.root).compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }
        assertEquals(1, compare().candidates.size)
        val old = job.resolve("checkpoint").readBytes()
        for (name in listOf("ar-binding", "ar-required", "ar-checkpoint.part")) {
            val file = job.resolve(name)
            file.writeBytes(byteArrayOf(1))
            val result = compare()
            assertTrue(name, result.candidates.isEmpty())
            assertTrue(result.text, result.text.contains("旧任务") && result.text.contains("原文件"))
            assertArrayEquals(old, job.resolve("checkpoint").readBytes())
            assertTrue(file.delete())
        }
        job.resolve("checkpoint").bindHistoricalCheckpoint()
        val bound = job.resolve("checkpoint").readBytes()
        assertTrue(compare().candidates.isEmpty()) // v2 with both markers lost cannot become v1.
        assertArrayEquals(bound, job.resolve("checkpoint").readBytes())
        assertEquals(historical, queue.history().last())
        assertTrue(job.resolve("1.pcm").exists())
    }

    @Test fun observedV1BindingCannotDisappearAfterBothMarkersAreLostAndTheJobIsReopened() {
        for (viaSweep in listOf(false, true)) {
            val id = capture()
            val folder = temp.root.resolve("verification-jobs/$id")
            val checkpoint = folder.resolve("checkpoint").readBytes()
            val markers = listOf("ar-binding", "ar-required").map { folder.resolve(it) }
            val refs = LocalReferences(temp.root)
            val choice = refs.compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }.candidates.single()
            markers.forEach { it.writeBytes(ByteArray(32) { 42 }) }
            if (viaSweep) VerificationJobStore(temp.root).cleanup(verifyPcm = false)
            else VerificationJobStore(temp.root).acquire(id)!!.use { assertFalse(it.canProcessIndependently()) }
            markers.forEach { assertTrue(it.delete()) }
            val restarted = LocalReferences(temp.root).compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }
            assertTrue(restarted.text, restarted.candidates.isEmpty() && restarted.text.contains("旧任务"))
            val text = refs.repair(id, choice, byteArrayOf().inputStream(), true,
                org.open2352.player.rip.verification.publication.RepairFormat.WAV,
                org.open2352.player.rip.verification.publication.RepairCopyPublisher { error("No allocation") },
                org.open2352.player.rip.RipCommitGate())
            assertTrue(text, text.contains("旧任务"))
            assertArrayEquals(checkpoint, folder.resolve("checkpoint").readBytes())
            assertEquals(300L * 2352, folder.resolve("1.pcm").length())
            assertTrue(VerificationJobStore(temp.root).delete(id))
            assertFalse(folder.exists())
        }
    }

    @Test fun staleSelectionCannotReadRecoveryDataAfterAJobIsBoundOrAcrossJobs() {
        val id = capture()
        val other = capture()
        val refs = LocalReferences(temp.root)
        val candidate = refs.compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }.candidates.single()
        val source = object : java.io.InputStream() { override fun read(): Int = error("Recovery bytes must not be read") }
        fun attempt(job: String) = refs.repair(job, candidate, source, true,
            org.open2352.player.rip.verification.publication.RepairFormat.WAV,
            org.open2352.player.rip.verification.publication.RepairCopyPublisher { error("No allocation") },
            org.open2352.player.rip.RipCommitGate())
        assertThrows(IllegalArgumentException::class.java) { attempt(other) }
        temp.root.resolve("verification-jobs/$id/checkpoint").bindHistoricalCheckpoint()
        assertTrue(attempt(id).contains("旧任务"))
        assertEquals(1, LocalReferences(temp.root).compare(other, VerificationDatabase.CTDB, xml.byteInputStream()) { false }.candidates.size)
    }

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
        assertFalse(report, report.contains("AccurateRip"))
        assertTrue(report, report.contains("CTDB 复验通过"))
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

    @Test fun binaryInputCannotBeImportedAsXmlOrRetainAnEarlierRepairSelection() {
        val id = capture()
        val action = LocalReferences(temp.root)
        val selected = action.compare(id, VerificationDatabase.CTDB, xml.byteInputStream()) { false }.candidates.single()
        assertThrows(IllegalArgumentException::class.java) {
            action.compare(id, VerificationDatabase.CTDB, ByteArray(22).inputStream()) { false }
        }
        assertNull(action.offsetFor(id, selected))
        assertEquals(1, VerificationQueue(temp.root).history().size)
    }
}
