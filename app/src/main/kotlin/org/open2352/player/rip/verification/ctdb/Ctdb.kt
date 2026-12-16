// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.security.MessageDigest
import java.util.concurrent.CancellationException
import java.util.zip.CRC32
import kotlin.io.encoding.Base64
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.secure.VerificationDiscLayout

/** Offline, audio-only INDEX 01 tracks. Relative windows never shift the source audio. */
object Ctdb {
    private const val SECTOR = 2352L
    private const val MAX_OFFSET = CtdbWindow.STRIDE_FRAMES

    fun tocId(layout: VerificationDiscLayout): String? {
        val tracks = layout.tracks
        if (tracks.size !in 1..99 || tracks.last().endLbaExclusive != layout.leadOutLba) return null
        val origin = tracks.first().beginLba
        if (origin < 0) return null
        val text = StringBuilder(800)
        var next = origin
        tracks.forEachIndexed { i, track ->
            if (!track.audio || track.number != i + 1 || track.beginLba != next || track.endLbaExclusive <= next) return null
            next = track.endLbaExclusive
            text.append((next - origin).toString(16).uppercase().padStart(8, '0'))
        }
        val digest = MessageDigest.getInstance("SHA-1").digest(text.toString().padEnd(800, '0').toByteArray())
        return Base64.encode(digest).replace('+', '.').replace('/', '_').replace('=', '-')
    }

    fun checksum(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                 cancellation: VerificationCancellation): Long? = checksum(layout, sources, 0, cancellation)

    fun checksum(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                 offsetFrames: Int, cancellation: VerificationCancellation): Long? {
        cancellation.checkActive()
        val window = CtdbWindow.create(layout, offsetFrames) ?: return null
        val crc = CRC32()
        if (!window.scan(sources, cancellation) { _, bytes -> crc.update(bytes) }) return null
        return crc.value
    }

    /** CUETools TrackCRC partitions the shifted protected PCM, not the original files. */
    fun trackCrcs(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                  offsetFrames: Int, cancellation: VerificationCancellation): List<Long>? {
        cancellation.checkActive()
        val window = CtdbWindow.create(layout, offsetFrames) ?: return null
        val ends = window.trackEnds() ?: return null
        val result = ArrayList<Long>(ends.size)
        val crc = CRC32()
        val complete = window.scan(sources, cancellation) { row, bytes ->
            val base = window.byteOffset(row, 0)
            var index = 0
            while (index < bytes.size) {
                val end = ends[result.size]
                val n = minOf(bytes.size - index.toLong(), end - base - index).toInt()
                crc.update(bytes, index, n)
                index += n
                if (base + index == end) {
                    result.add(crc.value)
                    crc.reset()
                }
            }
        }
        return result.takeIf { complete && it.size == ends.size }
    }

    /** Keep the original XML constraints with the selected checksum, even when the
     * entry is passed through the offline comparison UI without its response. */
    internal class XmlEvidence(
        val toc: String, val xmlStride: Int, val npar: Int, locator: ByteArray?, legacyParity: ByteArray?,
        val hasParity: String?, trackCrcs: List<Long>?
    ) {
        private val syndrome = locator?.copyOf()
        private val parity = legacyParity?.copyOf()
        val locator: ByteArray? get() = syndrome?.copyOf()
        val legacyParity: ByteArray? get() = parity?.copyOf()
        val trackCrcs: List<Long>? = trackCrcs?.let { java.util.Collections.unmodifiableList(ArrayList(it)) }
        val hasRecoveryFields = xmlStride != 0 || npar != 0 || syndrome != null || parity != null || hasParity != null

        fun sameAs(other: XmlEvidence) = toc == other.toc && xmlStride == other.xmlStride && npar == other.npar &&
            syndrome.contentEquals(other.syndrome) && parity.contentEquals(other.parity) &&
            hasParity == other.hasParity && trackCrcs == other.trackCrcs
    }

    class Entry internal constructor(
        val tocId: String, val crc32: Long, val confidence: Int, val recordId: Long? = null,
        internal val evidence: XmlEvidence? = null
    ) {
        internal val allowsRawManual: Boolean get() = recordId == null && evidence?.hasRecoveryFields != true

        // XML stride defines the protected CRC window. A different parity depth, by
        // contrast, can make repair unsupported without affecting the CRC comparison.
        internal val checksumSupported: Boolean get() = when (evidence?.xmlStride) {
            null, 0, CtdbWindow.STRIDE_FRAMES -> true // legacy checksum-only or measured profile
            else -> false
        }
        internal val profileNote: String? get() = when {
            !checksumSupported -> "CRC 窗口未验证，未比对，不能修复"
            evidence == null || !evidence.hasRecoveryFields -> null
            evidence.legacyParity != null || !CtdbParity.supports(evidence.xmlStride, evidence.npar) -> "修复参数不受支持"
            else -> null
        }
    }
    data class Match(val entry: Entry, val offsetFrames: Int)

    /** A null result means invalid or unsupported input, not a successful empty lookup. */
    fun parseResponse(xml: String, layout: VerificationDiscLayout): List<Entry>? =
        tocId(layout)?.let { parseCtdbXml(xml, it, layout.tracks.size) }

    /** One accumulator per matching checksum, never per (offset, record) pair. Only
     * the offset statistics are shared: confidence and evidence stay on each entry. */
    internal class MatchSummary {
        var count: Int = 0
            private set
        var uniqueOffset: Int? = null
            private set

        fun add(offset: Int) {
            count++
            uniqueOffset = if (count == 1) offset else null
        }
    }

    internal fun matchSummaries(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                                cancellation: VerificationCancellation, entries: List<Entry>): Map<Long, MatchSummary>? {
        val id = tocId(layout) ?: return null
        if (entries.size > CtdbDirectLimits.ENTRIES || entries.any { it.tocId != id }) return null
        val targets = entries.filter { it.checksumSupported }.mapTo(HashSet()) { it.crc32 }
        if (targets.isEmpty()) return emptyMap()
        val windows = checksums(layout, sources, cancellation, MAX_OFFSET) ?: return null
        val matches = HashMap<Long, MatchSummary>()
        windows.forEachIndexed { index, crc ->
            cancellation.checkActive()
            if (crc in targets) matches.getOrPut(crc) { MatchSummary() }.add(index - MAX_OFFSET)
        }
        return matches
    }

    internal data class ManualComparison(val matches: Map<Long, MatchSummary>, val localization: CtdbOffsetResolver.Batch)

    /** Manual references authorize no URL. A versioned locator still requires exact
     * source geometry and its own record ID; unversioned raw matrices stay separate. */
    internal fun compareManual(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                               cancellation: VerificationCancellation, entries: List<Entry>,
                               allowRepair: Boolean): ManualComparison? {
        val matches = matchSummaries(layout, sources, cancellation, entries) ?: return null
        val locators = mutableMapOf<Long, ByteArray>()
        if (allowRepair && matches.isEmpty() && layout.tracks.first().beginLba == 0) {
            val toc = directToc(layout)
            for (entry in entries) {
                cancellation.checkActive()
                val recordId = entry.recordId ?: continue
                val xml = entry.evidence ?: continue
                if (entry.confidence >= 2 && xml.toc == toc && CtdbParity.supports(xml.xmlStride, xml.npar)) {
                    xml.locator?.let { locators[recordId] = it }
                }
            }
        }
        return ManualComparison(matches, CtdbOffsetResolver.resolveBatch(layout, sources, locators, cancellation))
    }

    // Explicit enumeration is for callers that need every offset, not summary reports.
    // Never hand them an unbounded list or silently truncate it into a misleading verdict.
    private const val MAX_DETAILED_MATCHES = 65536

    /** Positive offsets move the CRC window later in our PCM. Return all possibilities,
     * including ties on silence, or null if the full list exceeds the enumeration budget.
     * Never infer a calibrated drive offset from a match. */
    fun matchOffsets(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                     cancellation: VerificationCancellation, entries: List<Entry>,
                     maxOffsetFrames: Int = MAX_OFFSET): List<Match>? {
        val id = tocId(layout) ?: return null
        if (maxOffsetFrames !in 0..MAX_OFFSET || entries.size > CtdbDirectLimits.ENTRIES || entries.any { it.tocId != id }) return null
        val windows = checksums(layout, sources, cancellation, maxOffsetFrames) ?: return null
        val byCrc = entries.groupBy { it.crc32 }
        var size = 0
        for (crc in windows) {
            cancellation.checkActive()
            size += byCrc[crc]?.size ?: 0
            if (size > MAX_DETAILED_MATCHES) return null
        }
        return buildList(size) {
            windows.forEachIndexed { i, crc ->
                cancellation.checkActive()
                byCrc[crc]?.forEach { add(Match(it, i - maxOffsetFrames)) }
            }
        }
    }

    private fun VerificationCancellation.checkActive() {
        if (isCancelled()) throw CancellationException("CTDB verification cancelled")
    }

    private fun checksums(layout: VerificationDiscLayout, sources: Map<Int, CompletedPcmAccess>,
                          cancellation: VerificationCancellation, radius: Int): LongArray? {
        cancellation.checkActive()
        if (sources.size != layout.tracks.size || layout.tracks.any { it.number !in sources }) return null
        val lower = CtdbWindow.create(layout, -radius) ?: return null
        val span = lower.endExclusive - lower.start
        val first = lower.start
        val starts = LongArray(2 * radius + 1)
        val ends = LongArray(starts.size)
        val crc = CRC32()
        val buf = ByteArray(64 * 1024)
        var position = 0L
        var start = 0
        var end = 0
        // Record only prefix CRCs at possible endpoints. Windows can overlap on short discs.
        fun record() {
            if (start < starts.size && position == first + 4L * start) starts[start++] = crc.value
            if (end < ends.size && position == first + span + 4L * end) ends[end++] = crc.value
        }
        record()
        for (track in layout.tracks) {
            cancellation.checkActive()
            val limit = position + (track.endLbaExclusive - track.beginLba) * SECTOR
            sources.getValue(track.number).open().use { input ->
                while (position < limit) {
                    cancellation.checkActive()
                    val count = input.read(buf, 0, minOf(buf.size.toLong(), limit - position).toInt())
                    if (count <= 0) return null
                    var index = 0
                    while (index < count) {
                        var stop = position + count - index
                        if (start < starts.size) stop = minOf(stop, first + 4L * start)
                        if (end < ends.size) stop = minOf(stop, first + span + 4L * end)
                        val size = (stop - position).toInt()
                        crc.update(buf, index, size)
                        position = stop
                        index += size
                        record()
                    }
                }
                cancellation.checkActive()
                if (input.read() != -1) return null
            }
        }
        cancellation.checkActive()
        val shift = crcShift(span)
        return LongArray(starts.size) { ends[it] xor apply(shift, starts[it]) }
    }

    // For equal suffix lengths CRC(A || B) xor CRC(B) is linear in CRC(A).
    // Exponentiate the reflected IEEE one-bit transition once for all candidate offsets.
    private fun crcShift(bytes: Long): LongArray {
        var bits = bytes * 8
        var result = LongArray(32) { 1L shl it }
        var step = LongArray(32) { if (it == 0) 0xedb88320L else 1L shl (it - 1) }
        while (bits > 0) {
            if (bits and 1L != 0L) result = LongArray(32) { apply(step, result[it]) }
            step = LongArray(32) { apply(step, step[it]) }
            bits = bits ushr 1
        }
        return result
    }

    private fun apply(matrix: LongArray, crc: Long): Long {
        var value = 0L
        for (bit in matrix.indices) if ((crc ushr bit) and 1L != 0L) value = value xor matrix[bit]
        return value
    }
}
