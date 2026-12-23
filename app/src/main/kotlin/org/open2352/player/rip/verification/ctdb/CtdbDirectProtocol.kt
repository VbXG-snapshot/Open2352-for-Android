// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.IOException
import java.util.Collections
import org.open2352.player.rip.secure.VerificationDiscLayout

/** Provisional rejection budgets for offline validation, NOT measured production maxima. */
internal object CtdbDirectLimits {
    const val WIRE_BYTES = 512 * 1024
    const val XML_BYTES = 1024 * 1024
    const val XML_CHARS = 384 * 1024
    const val ENTRIES = 256 // also the bound on Ctdb.matchOffsets input
    const val ATTRIBUTE_CHARS = 2048
    const val INLINE_BYTES = 128
    const val MATRIX_BYTES = 512 * 1024
    const val DOWNLOAD_BYTES = 1024 * 1024
}

internal class CtdbDirectException(
    val kind: Kind,
    val retryAfterMillis: Long? = null
) : IOException(kind.name) {
    enum class Kind { NOT_AUTHORIZED, UNSUPPORTED, TOO_LARGE, PROTOCOL, NETWORK, TLS, RATE_LIMITED, SERVER, BUSY }
}

internal fun ctdbLimit(withinBudget: Boolean) {
    if (!withinBudget) throw CtdbDirectException(CtdbDirectException.Kind.TOO_LARGE)
}

internal fun ctdbRequire(valid: Boolean) {
    if (!valid) throw CtdbDirectException(CtdbDirectException.Kind.PROTOCOL)
}

/** Absolute INDEX 01 LBAs + lead-out, in sectors, as in CDImageLayout.ToString().
 * The caller must verify session provenance; TOCID alone normalizes away pregap. */
internal fun directToc(layout: VerificationDiscLayout): String {
    if (Ctdb.tocId(layout) == null || layout.tracks.first().beginLba != 0) {
        throw CtdbDirectException(CtdbDirectException.Kind.UNSUPPORTED)
    }
    return layout.tracks.joinToString(":", postfix = ":${layout.leadOutLba}") { it.beginLba.toString() }
}

/** Canonical sector layout supported by the two read-only snapshot protocols. */
internal fun canonicalSnapshotToc(toc: String): Boolean {
    if (toc.length > 1 + 99 * 7) return false
    val sectors = toc.split(':', limit = 101)
    if (sectors.size !in 2..100 || sectors[0] != "0") return false
    var previous = 0
    for (i in 1 until sectors.size) {
        val part = sectors[i]
        if (part.length !in 1..6 || part[0] == '0' || part.any { it !in '0'..'9' }) return false
        val lba = part.toInt()
        if (lba <= previous || lba > 450000) return false
        previous = lba
    }
    return true
}

/** Inline evidence describes one lane only; neither field is a recovery matrix.
 * A missing dimension is represented by zero and is never sufficient for repair. */
internal class CtdbDirectEntry(
    val entry: Ctdb.Entry,
    val recordId: Long,
    val xmlStride: Int,
    val npar: Int,
    locator: ByteArray?,
    val hasParity: String?,
    trackCrcs: List<Long>?,
    val toc: String,
    legacyParity: ByteArray? = null
) {
    private val syndrome = locator?.copyOf()
    private val parity = legacyParity?.copyOf()
    val locator: ByteArray? get() = syndrome?.copyOf()
    val legacyParity: ByteArray? get() = parity?.copyOf()
    val trackCrcs: List<Long>? = trackCrcs?.let { Collections.unmodifiableList(ArrayList(it)) }
}

internal class CtdbDirectLookup(records: Collection<CtdbDirectEntry>, val snapshot: CtdbSnapshot? = null) {
    val entries: List<CtdbDirectEntry> = Collections.unmodifiableList(ArrayList(records))
    val totalConfidence: Long = entries.fold(0L) { sum, record ->
        val confidence = record.entry.confidence
        ctdbRequire(confidence > 0 && sum <= Long.MAX_VALUE - confidence)
        sum + confidence
    }
}
