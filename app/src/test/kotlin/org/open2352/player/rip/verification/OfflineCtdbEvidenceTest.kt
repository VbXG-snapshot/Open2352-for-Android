// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification

import java.util.zip.CRC32
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.RipOutputJob
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.ctdb.CtdbOracle
import org.open2352.player.rip.verification.ctdb.directXml
import org.open2352.player.rip.verification.ctdb.parseCtdbDirectXml
import org.open2352.player.rip.verification.publication.RepairCopyPublisher
import org.open2352.player.rip.verification.publication.RepairCopyRequest
import org.open2352.player.rip.verification.publication.RepairFormat
import org.open2352.player.rip.verification.repair.CtdbRecovery

class OfflineCtdbEvidenceTest {
    @get:Rule val temp = TemporaryFolder()
    private val store by lazy { VerificationJobStore(temp.root) }
    private var allocations = 0
    private val publisher = RepairCopyPublisher {
        allocations++
        val out = temp.newFolder()
        RipOutputJob(it, out, out, null)
    }
    private val wav = RepairFormat.WAV
    private val gate = RipCommitGate()

    private fun capture(layout: VerificationDiscLayout, damaged: ByteArray): String = store.begin(layout.tracks).use { job ->
        for (track in layout.tracks) {
            job.beginTrack(track.number)
            job.write(damaged.copyOfRange(track.beginLba * 2352, track.endLbaExclusive * 2352))
            job.published("source.wav", "quality=1")
        }
        val toc = layout.tracks.joinToString("|") { "${it.number}:16:${it.beginLba}" }
        job.commit("v=1;source=original;mode=SafeLocalConsistency;failed=0;ar=true;ctdb=true;offset=0;layout=$toc|170:16:${layout.leadOutLba}")
    }

    // LocalReferencesTest's silent reference, middle-row damage and valid raw zero matrix.
    private val disc = VerificationDiscLayout(listOf(VerificationTrack(1, 0, 300, true)), 300)
    private val original = ByteArray(300 * 2352)
    private val crc = CRC32().apply { update(original, 23520, original.size - 47040) }.value
    private val raw = ByteArray(CtdbRecovery.SYNDROME_BYTES)
    private fun silentJob() = capture(disc, original.copyOf().apply { this[size / 2] = 42 })
    private fun Long.hex() = toString(16).padStart(8, '0')
    private fun manual(extra: String) = directXml("""<entry crc32="${crc.hex()}" confidence="3" toc="0:300" $extra/>""")

    private fun manualRepair(trackCrc: Long): String {
        val id = silentJob()
        val refs = LocalReferences(temp.root)
        val input = manual("""trackcrcs="${trackCrc.hex()}"""")
        val candidate = refs.compare(id, VerificationDatabase.CTDB, input.byteInputStream()) { false }.candidates.single()
        return refs.repair(id, candidate, raw.inputStream(), true, wav, publisher, gate)
    }

    @Test fun badImportedTrackCrcBlocksOtherwiseValidManualRepairBeforeAllocation() {
        val report = manualRepair(crc xor 1)
        assertEquals(report, 0, allocations)
        assertFalse(report.contains("已发布 WAV 副本"))
    }

    @Test fun matchingTrackCrcStillAllowsLegacyManualRepair() {
        val report = manualRepair(crc)
        assertTrue(report, report.contains("已发布 WAV 副本"))
        assertEquals(1, allocations)
    }

    @Test fun malformedOrPartialTrackListsAndInvalidIdentityAreNotTreatedAsAbsent() {
        for (value in listOf("", "12345678", "12345678 1234567g", "12345678  87654321", "12345678 87654321 00000000")) {
            val xml = directXml("""<entry crc32="12345678" confidence="3" toc="0:303:601" trackcrcs="$value"/>""")
            assertNull(value, Ctdb.parseResponse(xml, CtdbOracle.layout))
        }
        for (extra in listOf("id=\"0\"", "id=\"invalid\"", "npar=\"-1\"", "npar=\"8\" syndrome=\"AA==\"",
            "xmlns:x=\"urn:other\" x:trackcrcs=\"00000000\"")) {
            assertNull(extra, Ctdb.parseResponse(manual(extra), disc))
        }
    }

    @Test fun duplicateIdentityMustNotHideDifferentRecoveryEvidence() {
        val record = """<entry id="72" crc32="${crc.hex()}" confidence="3" toc="0:300"/>"""
        for (extra in listOf("trackcrcs=\"${crc.hex()}\"", "stride=\"5880\"", "hasparity=\"/p/72\"")) {
            val other = record.replace("/>", " $extra/>")
            assertNull(extra, Ctdb.parseResponse(directXml(record + other), disc))
            assertNull(extra, Ctdb.parseResponse(directXml(other + record), disc))
        }
    }

    @Test fun misplacedTrackEvidenceIsNotAnAbsentAttribute() {
        val nested = manual("").replace("/>", "><trackcrcs>00000000</trackcrcs></entry>")
        assertNull(Ctdb.parseResponse(nested, disc))
        assertNull(Ctdb.parseResponse(manual("trackCRCs=\"00000000\""), disc))
        assertNull(Ctdb.parseResponse(manual("").replace("<ctdb ", "<ctdb trackcrcs=\"00000000\" "), disc))
    }

    @Test fun rawManualDefaultsNeverAuthorizeMissingIdentityOrUnsupportedRecoveryParameters() {
        store.acquire(silentJob())!!.use { lease ->
            for (extra in listOf("id=\"72\"", "npar=\"8\" stride=\"5880\"", "parity=\"AA==\"", "hasparity=\"/p/72\"",
                "npar=\"8\" stride=\"5880\" syndrome=\"AAAAAAAAAAAAAAAAAAAAAA==\"")) {
                val candidate = Ctdb.parseResponse(manual(extra), disc)!!.single()
                assertThrows(extra, IllegalArgumentException::class.java) {
                    publisher.recoverAndPublish(lease, disc, candidate, raw, true, temp.root, wav, gate)
                }
            }
        }
        assertEquals(0, allocations)
    }

    @Test fun directPublishCannotBypassRecordIdentityOrTrackEvidence() {
        val file = temp.newFile().apply { writeBytes(original) }
        for (extra in listOf("id=\"72\"", "trackcrcs=\"${(crc xor 1).hex()}\"")) {
            val candidate = Ctdb.parseResponse(manual(extra), disc)!!.single()
            val request = RepairCopyRequest(disc, mapOf(1 to file), setOf(1), candidate, true, true, wav)
            store.acquire(silentJob())!!.use { lease ->
                assertNotNull(extra, publisher.publish(request, gate, lease).failure)
            }
        }
        assertEquals(0, allocations)
    }

    @Test fun parsedVersionedEvidenceCannotBeReplacedOrDroppedByPublisherArguments() = with(CtdbOracle) {
        val v = vectors.single { it.offset == 6 }
        val matrix = CtdbRecovery.syndrome(layout, pcm(image()), v.offset, active)!!
        val xml = directXml("""<entry id="72" crc32="${v.crc.hex()}" confidence="3" toc="0:303:601"
            stride="5880" npar="8" syndrome="${v.base64}" trackcrcs="${v.track1.hex()} ${v.track2.hex()}"/>""")
        val candidate = Ctdb.parseResponse(xml, layout)!!.single()
        val evidence = requireNotNull(candidate.evidence)
        evidence.locator!![0]++
        assertArrayEquals(v.locator, evidence.locator)
        assertThrows(UnsupportedOperationException::class.java) { (evidence.trackCrcs as MutableList<Long>).clear() }
        store.acquire(capture(layout, v.damaged()))!!.use { lease ->
            fun attempt(entry: Ctdb.Entry, id: Long? = 72, tracks: List<Long>? = v.tracks) =
                publisher.recoverAndPublish(lease, layout, entry, matrix, true, temp.root, wav, gate,
                    offsetFrames = v.offset, recordId = id, locator = v.locator, trackCrcs = tracks)
            assertThrows(IllegalArgumentException::class.java) { attempt(candidate, id = 73) }
            assertThrows(IllegalArgumentException::class.java) { attempt(candidate, tracks = null) }
            for (bad in listOf(xml.replace("5880", "11760"), xml.replace(v.base64, vectors.first().base64),
                xml.replace(v.track2.hex(), (v.track2 xor 1).hex()), xml.replace("0:303:601", "150:453:751"))) {
                assertThrows(bad, IllegalArgumentException::class.java) { attempt(Ctdb.parseResponse(bad, layout)!!.single()) }
            }
            val direct = parseCtdbDirectXml(xml, layout).entries.single()
            assertThrows(IllegalArgumentException::class.java) { attempt(direct.entry, tracks = null) }
            assertEquals(0, allocations)
            val result = attempt(candidate)
            assertNull(result.failure)
            assertEquals(v.tracks, result.verification!!.trackCrcs)
            assertEquals(72L, result.verification!!.recordId)
            assertEquals(1, allocations)
        }
    }
}
