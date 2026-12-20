// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack

// Synthetic only. CDImageLayout.FromString("0:300:601").ToString() and TOCID checked
// offline using the 2.2.6 dll, not a captured disc or server response.
internal val directDisc = VerificationDiscLayout(listOf(
    VerificationTrack(1, 0, 300, true), VerificationTrack(2, 300, 601, true)
), 601)
internal fun directXml(body: String = "") = """<ctdb xmlns="http://db.cuetools.net/ns/mmd-1.0#">$body</ctdb>"""
internal fun directRecord(id: Long = 1, confidence: Int = 68, extra: String = "") =
    """<entry id="$id" crc32="e4271471" confidence="$confidence" toc="0:300:601" $extra/>"""
internal const val directEvidence = """stride="5880" npar="8" syndrome="AAECAwQFBgcICQoLDA0ODw==" hasparity="/parity/1.bin" trackcrcs="01234567 ffffffff""""

internal fun directXmlWithPlaceholder(): String {
    val first = directRecord(extra = """stride="5880" npar="16" syndrome="AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=" hasparity="http://example.invalid/parity/1.bin" trackcrcs="01234567 ffffffff"""")
    val second = directRecord(2, 8, directEvidence)
    return """<ctdb xmlns="http://db.cuetools.net/ns/mmd-1.0#" xmlns:ext="http://db.cuetools.net/ns/ext-1.0#">$first$second<metadata /></ctdb>"""
}

class CtdbXmlTest {
    private fun parse(body: String) = parseCtdbDirectXml(directXml(body), directDisc)
    private fun invalid(xml: String, kind: CtdbDirectException.Kind = CtdbDirectException.Kind.PROTOCOL) {
        assertEquals(kind, assertThrows(CtdbDirectException::class.java) { parseCtdbDirectXml(xml, directDisc) }.kind)
    }

    @Test fun directTrailingEmptyMetadataPreservesBothRecords() {
        val result = parseCtdbDirectXml(directXmlWithPlaceholder(), directDisc)
        assertEquals(76L, result.totalConfidence)
        assertEquals(listOf(1L, 2L), result.entries.map { it.recordId })
        assertEquals(listOf(5880, 5880), result.entries.map { it.xmlStride })
        assertEquals(listOf(16, 8), result.entries.map { it.npar })
        assertEquals(listOf(32, 16), result.entries.map { it.locator?.size })
    }

    @Test fun directMetadataAloneMeansNoRecords() {
        for (body in listOf("<metadata />", "<metadata> \n</metadata>")) {
            val result = parse(body)
            assertTrue(result.entries.isEmpty())
            assertEquals(0L, result.totalConfidence)
        }
    }

    @Test fun directMetadataMustBeEmptyUniqueAndLastInTheCtdbNamespace() {
        val record = directRecord()
        for (bad in listOf("<metadata xmlns=\"\"/>", "<metadata xmlns=\"urn:other\"/>",
            "<metadata id=\"1\"/>", "<metadata xmlns:x=\"urn:other\" x:id=\"1\"/>",
            "<metadata> text </metadata>", "<metadata><title/></metadata>",
            "<metadata><metadata/></metadata>", "<metadata/><metadata/>", "<metadata/>$record")) {
            invalid(directXml(record + bad))
        }
        invalid(directXml(record.replace("/>", "><metadata/></entry>")))
    }

    @Test fun identicalRepeatIsCountedOnceButDifferentIdsNeverBorrowEvidence() {
        val a = directRecord(extra = directEvidence)
        val result = parse(a + directRecord(Long.MAX_VALUE, 8) + a)
        assertEquals(76L, result.totalConfidence)
        assertEquals(listOf(1L, Long.MAX_VALUE), result.entries.map { it.recordId })
        assertEquals(listOf(68, 8), result.entries.map { it.entry.confidence })
        assertEquals(listOf(1L, Long.MAX_VALUE), result.entries.map { it.entry.recordId })
        val first = result.entries.first()
        assertEquals("0:300:601", first.toc)
        assertEquals("j6moIJ7BQ.UbkFim8VxSJQR3110-", first.entry.tocId)
        assertEquals(0xe4271471L, first.entry.crc32)
        assertEquals(5880, first.xmlStride)
        assertEquals(8, first.npar)
        assertEquals("/parity/1.bin", first.hasParity)
        assertEquals(listOf(0x01234567L, 0xffffffffL), first.trackCrcs)
        assertArrayEquals(ByteArray(16) { it.toByte() }, first.locator)
        first.locator!![0] = 100
        assertEquals(0, first.locator!![0].toInt())
        assertNull(result.entries.last().locator)
        assertNull(result.entries.last().hasParity)
        assertNull(result.entries.last().trackCrcs)
        assertEquals(4294967294L, parse(directRecord(1, Int.MAX_VALUE) + directRecord(2, Int.MAX_VALUE)).totalConfidence)
    }

    @Test fun localChecksumOnlyImportStillAllowsMissingIdsAndLegacyPregapNormalization() {
        val old = directRecord().replace("id=\"1\"", "").replace("0:300:601", "150:450:751")
        assertEquals(1, Ctdb.parseResponse(directXml(old), directDisc)!!.size)
        invalid(directXml(old))
        assertTrue(parse("").entries.isEmpty())
    }

    @Test fun localEntriesRejectNestedIdentityOrRecoveryInsteadOfBecomingRawManual() {
        val old = directRecord().replace("id=\"1\"", "")
        for (child in listOf("<id>72</id>", "<ID>72</ID>", "<x:id xmlns:x=\"urn:other\">72</x:id>",
            "<data><id>72</id></data>", "<data id=\"72\"/>", "<data xmlns:x=\"urn:other\" x:Id=\"72\"/>",
            "<data stride=\"5880\" npar=\"8\"/>", "<data syndrome=\"AA==\"/>", "<data hasparity=\"/p/72\"/>",
            "<data parity=\"AA==\"/>", "<data trackcrcs=\"01234567 ffffffff\"/>", "id=\"72\"")) {
            for (record in listOf(old, directRecord(72))) {
                val mixed = record.replace("/>", ">$child</entry>")
                assertNull(mixed, Ctdb.parseResponse(directXml(old + mixed), directDisc))
            }
        }
    }

    @Test fun localParserDeduplicatesOnlyStableIdsAndPreservesLegacyMetadata() {
        val old = directRecord().replace("id=\"1\"", "").replace("/>", "> \n</entry>")
        val a = directRecord(72, extra = directEvidence)
        val b = directRecord(73, 8)
        val metadata = "<metadata><id>album</id></metadata>"
        val entries = Ctdb.parseResponse(directXml(metadata + old + a + b + a + old), directDisc)!!
        assertEquals(listOf(null, 72L, 73L, null), entries.map { it.recordId })
        assertEquals(listOf(true, false, false, true), entries.map { it.allowsRawManual })
        assertEquals(listOf(0x01234567L, 0xffffffffL), entries[1].evidence!!.trackCrcs)
        assertNull(entries[2].evidence!!.trackCrcs)
        assertNull(Ctdb.parseResponse(directXml(a.repeat(CtdbDirectLimits.ENTRIES + 1)), directDisc))
    }

    @Test fun localParserRejectsConflictingIdsBeforeReturningAnyEntries() {
        val a = directRecord(72, extra = directEvidence)
        val params = directRecord(72, extra = """stride="5880" npar="8"""")
        assertNull(Ctdb.parseResponse(directXml(params + params.replace("npar=\"8\"", "npar=\"4\"")), directDisc))
        for (other in listOf(a.replace("e4271471", "12345678"), a.replace("68", "8"),
            a.replace("AAEC", "AQEC"), a.replace("5880", "11760"), a.replace("1.bin", "2.bin"),
            a.replace("01234567", "01234566"), a.replace("syndrome=", "parity="),
            a.replace("0:300:601", "150:450:751"), a.replace("/>", " tag=\"different\"/>"), directRecord(72))) {
            assertNotNull(other, Ctdb.parseResponse(directXml(other), directDisc))
            for (pair in listOf(a + other, other + a)) {
                assertNull(pair, Ctdb.parseResponse(directXml(directRecord(73) + pair), directDisc))
            }
        }
    }

    @Test fun unsupportedRecoveryEvidenceNeverBecomesAMatrixOrEliminatesChecksum() {
        val old = """npar="8" stride="11760" parity="AAECAwQFBgcICQoLDA0ODw==" hasparity="http://bad.invalid/p""""
        val entry = parse(directRecord(extra = old)).entries.single()
        assertEquals(11760, entry.xmlStride)
        assertEquals(0xe4271471L, entry.entry.crc32)
        assertNull(entry.locator)
        assertArrayEquals(ByteArray(16) { it.toByte() }, entry.legacyParity)
    }

    @Test fun malformedOrConflictingDataIsNotReportedAsNoRecords() {
        val record = directRecord(extra = directEvidence)
        for (bad in listOf(record + record.replace("1.bin", "2.bin"), record + directRecord(),
            record.replace("0:300:601", "150:450:751"), record.replace("id=\"1\"", ""), directRecord(-1),
            record.replace("5880", "2147483648"), record.replace("5880", "-1"), record.replace("AAEC", "!AEC"),
            record.replace("AAECAwQFBgcICQoLDA0ODw==", "AA=="), record.replace(" ffffffff", ""),
            record.replace("01234567", "!1234567"), record.replace("e4271471", "234"), "<wrong/>",
            "<entry/>", "<entry xmlns=\"other\"/>", "not XML", "<metadata>$record</metadata>")) invalid(directXml(bad))
        invalid("<!DOCTYPE ctdb [<!ENTITY x SYSTEM 'file:///no'>]>" + directXml("&x;"))
        invalid(directXml().replace("<ctdb", "<ctdb status=\"error\""))
        invalid(directXml().dropLast(2))
    }

    @Test fun budgetsAreInclusiveAndApplyBeforeIdDeduplication() {
        val cap = CtdbDirectLimits
        for (n in listOf(-1, 0)) {
            assertTrue(parse(" ".repeat(cap.XML_CHARS - directXml().length + n)).entries.isEmpty())
            assertEquals(1, parse(directRecord().repeat(cap.ENTRIES + n)).entries.size)
            assertEquals(1, parse(directRecord(extra = "tag=\"${"a".repeat(cap.ATTRIBUTE_CHARS + n)}\"")).entries.size)
        }
        for (body in listOf(" ".repeat(cap.XML_CHARS - directXml().length + 1), directRecord().repeat(cap.ENTRIES + 1),
            directRecord(extra = "tag=\"${"a".repeat(cap.ATTRIBUTE_CHARS + 1)}\""),
            directRecord(extra = "parity=\"${kotlin.io.encoding.Base64.encode(ByteArray(cap.INLINE_BYTES + 1))}\""))) {
            invalid(directXml(body), CtdbDirectException.Kind.TOO_LARGE)
        }
    }
}
