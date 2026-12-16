// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.ByteArrayInputStream
import java.util.concurrent.CancellationException
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.*

class CtdbTest {
    private val active = VerificationCancellation { false }
    private fun disc(length: Int = 601, gap: Int = 0) = VerificationDiscLayout(listOf(
        VerificationTrack(1, gap, gap + 300, true),
        VerificationTrack(2, gap + 300, gap + length, true)
    ), gap + length)

    private val image = ByteArray(610 * 2352) { (it % 251).toByte() }
    private fun sources(length: Int = 601) = mapOf(
        1 to CompletedPcmAccess { ByteArrayInputStream(image, 0, 300 * 2352) },
        2 to CompletedPcmAccess { ByteArrayInputStream(image, 300 * 2352, (length - 300) * 2352) }
    )

    // Offline oracle: CUETools 2.2.6 (SHA256 103b209502935c911f2162a5babfb21550476413aee13d88187e39783a2a2e32)
    // CDImageLayout.TOCID and AccurateRipVerify.CTDBCRC after CUEToolsDB.Init and one
    // RedBook AudioBuffer of byte[i] = i % 251. No network or database entries used.
    @Test fun tocNormalizesPregapAndUsesModifiedBase64() {
        assertEquals("j6moIJ7BQ.UbkFim8VxSJQR3110-", Ctdb.tocId(disc()))
        assertEquals(Ctdb.tocId(disc()), Ctdb.tocId(disc(gap = 150)))
        assertEquals("YBoixP2D_BUFb8FIzzdEVEWpaa0-", Ctdb.tocId(disc(600)))
        // https://docs.rs/cdtoc/latest/cdtoc/struct.Toc.html#method.ctdb_id
        val tracks = listOf(0, 11413, 25024, 45713, 55220).zipWithNext().mapIndexed { i, (a,b) ->
            VerificationTrack(i + 1, a, b, true)
        }
        assertEquals("VukMWWItblELRM.CEFpXxw0FlME-", Ctdb.tocId(VerificationDiscLayout(tracks, 55220)))
    }

    @Test fun roundsDownBeforeTrimmingBothEdgesOnlyOnce() {
        for (n in listOf(600, 601, 609)) assertEquals(0xe4271471L, Ctdb.checksum(disc(n), sources(n), active))
        assertEquals(0xeca7dbf5L, Ctdb.checksum(disc(610), sources(610), active))
        assertEquals(0xe4271471L, Ctdb.checksum(disc(gap = 150), sources(), active))
    }

    @Test fun incompleteOrAmbiguousCoverageCannotVerify() {
        assertNull(Ctdb.checksum(disc(), sources() - 1, active))
        assertNull(Ctdb.checksum(disc(), sources(600), active))
        assertNull(Ctdb.checksum(disc(), sources(602), active))
        assertNull(Ctdb.tocId(VerificationDiscLayout(disc().tracks, 602)))
        assertNull(Ctdb.tocId(VerificationDiscLayout(listOf(VerificationTrack(1,0,601,false)), 601)))
        assertNull(Ctdb.checksum(VerificationDiscLayout(listOf(VerificationTrack(1,0,29,true)),29),
            mapOf(1 to CompletedPcmAccess { ByteArrayInputStream(ByteArray(29*2352)) }), active))
    }

    @Test fun cancellationClosesCurrentSource() {
        var closed = false
        var reads = 0
        val pcm = CompletedPcmAccess { object : ByteArrayInputStream(image) {
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                reads++
                return super.read(b, off, len)
            }
            override fun close() { closed = true }
        } }
        assertThrows(CancellationException::class.java) {
            Ctdb.checksum(disc(), sources() + (1 to pcm)) { reads > 0 }
        }
        assertTrue(closed)
    }

    // Element names, namespace, and TOC from CUETools.CTDB.Types CTDBResponseSerializer.
    private fun xml(entry: String) = """<ctdb xmlns="http://db.cuetools.net/ns/mmd-1.0#">$entry</ctdb>"""
    private fun entry(crc: String, id: Int = 1) = """<entry id="$id" crc32="$crc" confidence="3" npar="8" stride="11760" toc="0:300:601"/>"""

    @Test fun matchesSignedStereoFrameOffsetsInOnePass() {
        val records = Ctdb.parseResponse(xml(entry("1e34a0fc") + entry("5ACA26A3", 2) + entry("ffffffff", 3)), disc())!!
        assertEquals(3, records.first().confidence)
        var opens = 0
        val pcm = sources().mapValues { (_, source) -> CompletedPcmAccess { opens++; source.open() } }
        val matches = Ctdb.matchOffsets(disc(), pcm, active, records, 1)!!
        assertEquals(listOf(-1, 1), matches.map { it.offsetFrames }.sorted())
        assertEquals(2, opens)
        assertTrue(Ctdb.matchOffsets(disc(), pcm, active, records, 0)!!.isEmpty())
    }

    @Test fun sameCrcRecordsRetainTheirIdentities() {
        val records = listOf(68, 8).mapIndexed { index, confidence ->
            Ctdb.Entry(Ctdb.tocId(disc())!!, 0xe4271471L, confidence, recordId = index + 1L)
        }
        val matches = Ctdb.matchOffsets(disc(), sources(), active, records, 0)!!
        assertEquals(listOf(1L, 2L), matches.map { it.entry.recordId })
    }

    @Test fun includesBothExtremeWindowsAndPreservesAmbiguity() {
        val records = Ctdb.parseResponse(xml(entry("E9156F46") + entry("2DA56495", 2)), disc())!!
        val matches = Ctdb.matchOffsets(disc(), sources(), active, records)!!
        assertEquals(-5880, matches.first().offsetFrames)
        assertEquals(5880, matches.last().offsetFrames)
        assertTrue(matches.size > 2) // periodic PCM
        assertNull(Ctdb.matchOffsets(disc(), sources(), active, records, 5881))
        assertNull(Ctdb.matchOffsets(disc(600), sources(600), active, records))
    }

    @Test fun parserRejectsBadOrUnboundEvidenceAtomically() {
        val valid = entry("e4271471")
        assertEquals(emptyList<Any>(), Ctdb.parseResponse(xml(""), disc()))
        for (bad in listOf(xml(valid).dropLast(1), xml(valid.replace("601", "602")),
            xml(valid + entry("123")), xml(valid.replace("confidence=\"3", "confidence=\"-3")),
            xml(valid).replace("mmd-1.0", "other"), "<!DOCTYPE ctdb>" + xml(valid),
            xml(valid.repeat(257)), xml(" ".repeat(262144)), xml("<m>".repeat(32) + "</m>".repeat(32)))) {
            assertNull(Ctdb.parseResponse(bad, disc()))
        }
    }
}
