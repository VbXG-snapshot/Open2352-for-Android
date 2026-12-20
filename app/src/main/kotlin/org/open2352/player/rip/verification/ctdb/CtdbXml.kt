// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.StringReader
import javax.xml.parsers.SAXParserFactory
import kotlin.io.encoding.Base64
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

private const val NS = "http://db.cuetools.net/ns/mmd-1.0#"
private val crcPattern = Regex("[0-9a-fA-F]{8}")
private val positiveDecimal = Regex("[1-9][0-9]*")
private val recoveryFields = setOf("trackcrcs", "syndrome", "parity", "hasparity", "npar", "stride")

/** Local imports keep their historic character budget and normalized TOCID comparison.
 * Preserving recovery constraints does not grant any download capability. */
internal fun parseCtdbXml(xml: String, id: String, trackCount: Int): List<Ctdb.Entry>? {
    if (xml.length > 262144) return null
    return try {
        readCtdb(xml, id, trackCount)
    } catch (_: CtdbDirectException) {
        null
    }
}

/** v3, metadata=none. Fail the whole response rather than silently lowering the denominator. */
internal fun parseCtdbDirectXml(xml: String, layout: VerificationDiscLayout,
                                snapshot: CtdbSnapshot? = null): CtdbDirectLookup {
    ctdbLimit(xml.length <= CtdbDirectLimits.XML_CHARS)
    val toc = directToc(layout)
    val id = requireNotNull(Ctdb.tocId(layout))
    val entries = readCtdb(xml, id, layout.tracks.size, toc).map { entry ->
        val evidence = requireNotNull(entry.evidence)
        CtdbDirectEntry(entry, requireNotNull(entry.recordId), evidence.xmlStride, evidence.npar, evidence.locator,
            evidence.hasParity, evidence.trackCrcs, toc, evidence.legacyParity)
    }
    return CtdbDirectLookup(entries, snapshot)
}

/** Compare every attribute, not just the decoded CRC or the recognized recovery
 * fields. ID-less legacy records have no stable key and remain independent. */
private fun readCtdb(xml: String, id: String, trackCount: Int, exactToc: String? = null): List<Ctdb.Entry> {
    val seen = mutableMapOf<Long, Map<String, String>>()
    val entries = mutableListOf<Ctdb.Entry>()
    readEntries(xml, direct = exactToc != null) { attrs ->
        val toc = requireNotNull(attrs.getValue("toc"))
        require(if (exactToc == null) tocMatches(toc, id) else toc == exactToc)
        val entry = attrs.entry(id, toc, trackCount)
        val recordId = entry.recordId
        if (recordId == null) {
            require(exactToc == null)
        } else {
            val fields = (0 until attrs.length).associate { i -> attrs.getLocalName(i) to attrs.getValue(i) }
            val previous = seen.put(recordId, fields)
            if (previous != null) {
                require(previous == fields)
                return@readEntries
            }
        }
        entries.add(entry)
    }
    return entries.toList()
}

private fun Attributes.dimension(name: String): Int = getValue(name)?.let {
    require(positiveDecimal.matches(it))
    it.toInt()
} ?: 0

private fun Attributes.inline(name: String): ByteArray? = getValue(name)?.let { text ->
    val max = CtdbDirectLimits.INLINE_BYTES
    ctdbLimit(text.length <= ((max + 2) / 3) * 4)
    require(text.isNotEmpty() && text.length % 4 == 0)
    val padding = when { text.endsWith("==") -> 2; text.endsWith("=") -> 1; else -> 0 }
    ctdbLimit(text.length / 4 * 3 - padding <= max)
    Base64.decode(text).also { require(Base64.encode(it) == text) }
}

private fun Attributes.entry(id: String, toc: String, trackCount: Int): Ctdb.Entry {
    // A namespaced lookalike must not be mistaken for an absent optional field.
    for (i in 0 until length) require(getURI(i).isEmpty())
    val recordId = getValue("id")?.let { require(positiveDecimal.matches(it)); it.toLong() }
    val crc = requireNotNull(getValue("crc32"))
    require(crcPattern.matches(crc))
    val confidence = requireNotNull(getValue("confidence")?.toIntOrNull())
    require(confidence > 0)
    val stride = dimension("stride")
    val npar = dimension("npar")
    val locator = inline("syndrome")
    val parity = inline("parity")
    require(locator == null || (npar * 2L == locator.size.toLong() && parity == null))
    val tracks = getValue("trackcrcs")?.split(' ', limit = 100)?.let { parts ->
        require(parts.size == trackCount)
        parts.map { require(crcPattern.matches(it)); it.toLong(16) }
    }
    val evidence = Ctdb.XmlEvidence(toc, stride, npar, locator, parity, getValue("hasparity"), tracks)
    return Ctdb.Entry(id, crc.toLong(16), confidence, recordId, evidence)
}

/** String input only, no system ID. Reject DTDs and entity declarations before SAX
 * on all supported SDKs, including parsers without configurable external-entity features. */
private fun readEntries(xml: String, direct: Boolean, onEntry: (Attributes) -> Unit) {
    ctdbRequire("<!" !in xml)
    val handler = object : DefaultHandler() {
        var depth = 0
        var elements = 0
        var entries = 0
        var inEntry = false
        var seenDirectMetadata = false
        override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException()
        override fun startElement(uri: String, localName: String, qName: String, attrs: Attributes) {
            ctdbLimit(++depth <= 12 && ++elements <= 4096 && attrs.length <= 64)
            for (i in 0 until attrs.length) {
                if (direct) ctdbLimit(attrs.getValue(i).length <= CtdbDirectLimits.ATTRIBUTE_CHARS)
                val name = attrs.getLocalName(i)
                val key = name.lowercase()
                if (key == "trackcrcs") require(localName == "entry")
                if (localName == "entry" && (key == "id" || key in recoveryFields)) require(name == key)
            }
            // Ignoring nested entry fields could downgrade a versioned record to raw manual eligibility.
            require(!inEntry && !seenDirectMetadata)
            if (depth == 1) {
                require(uri == NS && localName == "ctdb")
                require(attrs.getValue("status") in listOf(null, "ok"))
            } else if (direct && localName == "metadata") {
                // Even metadata=none can end with one empty placeholder. No further elements are valid.
                require(depth == 2 && uri == NS && attrs.length == 0)
                seenDirectMetadata = true
            } else if (direct || localName == "entry") {
                require(depth == 2 && localName == "entry" && uri == NS)
                ctdbLimit(++entries <= CtdbDirectLimits.ENTRIES)
                inEntry = true
                onEntry(attrs)
            } else {
                require(localName.lowercase() !in recoveryFields)
            }
        }
        override fun characters(ch: CharArray, start: Int, length: Int) {
            if (direct || inEntry) for (i in start until start + length) require(ch[i].isWhitespace())
        }
        override fun endElement(uri: String, localName: String, qName: String) {
            if (depth == 2) inEntry = false
            depth--
        }
    }
    try {
        SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
            .parse(InputSource(StringReader(xml)), handler)
    } catch (_: SAXException) {
        throw CtdbDirectException(CtdbDirectException.Kind.PROTOCOL)
    } catch (_: IllegalArgumentException) {
        throw CtdbDirectException(CtdbDirectException.Kind.PROTOCOL)
    }
}

private fun tocMatches(toc: String, id: String): Boolean {
    if (toc.length > 1100) return false
    val bounds = toc.split(':', limit = 101).map { it.toIntOrNull() ?: return false }
    if (bounds.size !in 2..100) return false
    val tracks = bounds.zipWithNext().mapIndexed { i, (a, b) -> VerificationTrack(i + 1, a, b, true) }
    return Ctdb.tocId(VerificationDiscLayout(tracks, bounds.last())) == id
}
