// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack

// Test-side inventory only. Never fetch a sample, and never infer permission from a URL.
internal class CtdbOfflineSample(val source: String, layout: VerificationDiscLayout, xml: String,
                                val wireBytes: Int, val verifiedRecoveryIds: Set<Long> = emptySet()) {
    val protocolVersion = 3
    val toc = directToc(layout)
    val lookup = parseCtdbDirectXml(xml, layout)
    val xmlChars = xml.length
    val decodedBytes = xml.toByteArray().size
    val xmlSha256 = java.security.MessageDigest.getInstance("SHA-256").digest(xml.toByteArray()).joinToString("") { "%02x".format(it) }
}

internal class CtdbDirectSampleStats(samples: List<CtdbOfflineSample>) {
    data class Summary(val median: Double, val p95: Int, val maximum: Int)
    private val unique = samples.distinctBy { it.protocolVersion to it.toc }
    private val rows = unique.flatMap { it.lookup.entries }
    val discs = unique.size
    val misses = unique.count { it.lookup.entries.isEmpty() }
    val records = rows.size
    val profiles = rows.groupingBy { it.npar to it.xmlStride }.eachCount()
    val locations = rows.groupingBy { row ->
        val url = row.hasParity
        when {
            url.isNullOrBlank() -> "missing"
            url.startsWith("https://") -> "https"
            url.startsWith("http://") -> "http"
            url.startsWith('/') && !url.startsWith("//") -> "relative"
            else -> "other"
        }
    }.eachCount()
    val safeRecoveryFraction = if (records == 0) null else unique.sumOf { sample ->
        sample.lookup.entries.count { it.recordId in sample.verifiedRecoveryIds }
    }.toDouble() / records
    val syndromes = rows.mapNotNull { it.locator?.sizes() }
    val oldParity = rows.mapNotNull { it.legacyParity?.sizes() }
    val wire = summarize { it.wireBytes }
    val decoded = summarize { it.decodedBytes }
    val chars = summarize { it.xmlChars }
    val entries = summarize { it.lookup.entries.size }

    private fun ByteArray.sizes() = kotlin.io.encoding.Base64.encode(this).length to size
    private fun summarize(selector: (CtdbOfflineSample) -> Int): Summary? {
        val values = unique.map(selector).sorted()
        if (values.isEmpty()) return null
        val median = (values[values.lastIndex / 2].toLong() + values[values.size / 2]) / 2.0
        return Summary(median, values[kotlin.math.ceil(values.size * 0.95).toInt() - 1], values.last())
    }
}

class CtdbDirectSampleStatsTest {
    // No approved captures supplied. Keep these separate from every generated test vector.
    @Test fun noMeasuredDistributionOrRecoveryCoverageFromSyntheticExamples() {
        val stats = CtdbDirectSampleStats(emptyList())
        assertEquals(0, stats.discs)
        assertEquals(0, stats.records)
        assertNull(stats.wire)
        assertNull(stats.safeRecoveryFraction)
    }

    @Test fun generatedSerializer226SyntheticExampleRetainsExactDigestAndFields() {
        // Offline Microsoft.Xml.Serialization.GeneratedAssembly.CTDBResponseSerializer.Serialize
        // in CUETools 2.2.6 on Windows. Constructed DTO, not a database capture.
        val xml = """<?xml version="1.0"?>
<ctdb xmlns:xsd="http://www.w3.org/2001/XMLSchema" xmlns:xsi="http://www.w3.org/2001/XMLSchema-instance" npar="0" xmlns="http://db.cuetools.net/ns/mmd-1.0#">
  <entry id="41" crc32="e4271471" confidence="68" npar="8" stride="5880" hasparity="/parity/1.bin" syndrome="AAECAwQFBgcICQoLDA0ODw==" trackcrcs="01234567 ffffffff" toc="0:300:601" />
</ctdb>""".lines().joinToString("\r\n")
        val sample = CtdbOfflineSample("2.2.6 generated", directDisc, xml, xml.toByteArray().size)
        assertEquals(374, sample.decodedBytes)
        assertEquals("34c38e06388078a2923d5762b7cce7208740517feefb3e03033abeb46638dc9e", sample.xmlSha256)
        val record = sample.lookup.entries.single()
        assertEquals(41L, record.recordId)
        assertEquals(8, record.npar)
        assertArrayEquals(ByteArray(16) { it.toByte() }, record.locator)
    }

    @Test fun offlineSummariesUseOneLayoutOnceAndDoNotTreatHttpsAsVerified() {
        val a = directRecord(extra = directEvidence)
        val b = directRecord(2, 8, directEvidence.replace("/parity", "https://other.invalid/parity"))
        val old = directRecord(3, 2, directEvidence.replace("syndrome=", "parity=").replace("/parity", "http://other.invalid/parity"))
        val xml = directXml(a + a + b + old + directRecord(4))
        val sample = CtdbOfflineSample("synthetic", directDisc, xml, 120)
        val other = VerificationDiscLayout(listOf(VerificationTrack(1, 0, 601, true)), 601)
        val stats = CtdbDirectSampleStats(listOf(sample, sample, CtdbOfflineSample("synthetic", other, directXml(), 50)))
        assertEquals(2, stats.discs)
        assertEquals(4, stats.records)
        assertEquals(1, stats.misses)
        assertEquals(3, stats.profiles[8 to 5880])
        assertEquals(mapOf("relative" to 1, "https" to 1, "http" to 1, "missing" to 1), stats.locations)
        assertEquals(0.0, stats.safeRecoveryFraction!!, 0.0)
        assertEquals(2, stats.syndromes.size)
        assertEquals(24 to 16, stats.syndromes.first())
        assertEquals(listOf(24 to 16), stats.oldParity)
        assertEquals(85.0, stats.wire!!.median, 0.0)
        assertEquals(120, stats.wire.p95)
        assertEquals(4, stats.entries!!.maximum)
        assertEquals(xml.length, stats.chars!!.maximum)
        assertEquals(xml.toByteArray().size, stats.decoded!!.maximum)
        assertEquals(64, sample.xmlSha256.length)
    }
}
