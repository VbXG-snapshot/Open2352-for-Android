// SPDX-License-Identifier: Apache-2.0
import java.io.IOException
import java.util.Base64
import java.util.HexFormat
import java.util.Objects
import java.util.regex.Pattern

// One v2 fixture call returns a consistent TOCID bucket and its publication metadata.
// Complete means full AND unfiltered. This is not a storage schema.
class CtdbSnapshot(
    version: String?,
    @get:JvmName("complete") val complete: Boolean,
    @get:JvmName("tocId") val tocId: String?,
    entries: List<Entry>?
) {
    fun interface Source {
        @Throws(IOException::class, InterruptedException::class)
        fun find(tocId: String): CtdbSnapshot?
    }

    @get:JvmName("version") val version: String
    @get:JvmName("entries") val entries: List<Entry>

    init {
        if (version == null || !VERSION.matches(version) || entries == null) badReference()
        limit(entries.size <= 256) // Bound the raw result before deduplication; never truncate it.
        this.version = version
        this.entries = java.util.List.copyOf(entries)
    }

    override fun equals(other: Any?): Boolean = other is CtdbSnapshot &&
        version == other.version && complete == other.complete && tocId == other.tocId && entries == other.entries

    override fun hashCode(): Int = Objects.hash(version, complete, tocId, entries)

    class Entry(
        @get:JvmName("id") val id: Long,
        @get:JvmName("toc") val toc: String?,
        @get:JvmName("crc32") val crc32: Int,
        @get:JvmName("confidence") val confidence: Int,
        trackCrcs: List<Int>?,
        @get:JvmName("stride") val stride: Int?,
        @get:JvmName("npar") val npar: Int?,
        @get:JvmName("syndrome") val syndrome: String?
    ) {
        @get:JvmName("trackCrcs")
        val trackCrcs: List<Int>? = trackCrcs?.let {
            valid(it.size <= 99)
            java.util.List.copyOf(it)
        }

        override fun equals(other: Any?): Boolean = other is Entry &&
            id == other.id && toc == other.toc && crc32 == other.crc32 && confidence == other.confidence &&
            trackCrcs == other.trackCrcs && stride == other.stride && npar == other.npar && syndrome == other.syndrome

        override fun hashCode(): Int = Objects.hash(id, toc, crc32, confidence, trackCrcs, stride, npar, syndrome)

        fun validate(expectedToc: String, trackCount: Int) {
            valid(expectedToc == toc && (trackCrcs == null || trackCrcs.size == trackCount))
            valid(id > 0 && confidence > 0 && (stride == null || stride > 0) && (npar == null || npar > 0))
            if (syndrome == null) return
            val parity = npar ?: badReference()
            val maxBytes = 128
            limit(syndrome.length <= (maxBytes + 2) / 3 * 4)
            val padding = when {
                syndrome.endsWith("==") -> 2
                syndrome.endsWith('=') -> 1
                else -> 0
            }
            val decoded = syndrome.length / 4 * 3 - padding
            limit(decoded <= maxBytes)
            valid(syndrome.length % 4 == 0 && decoded.toLong() == parity * 2L)
            try {
                valid(Base64.getEncoder().encodeToString(Base64.getDecoder().decode(syndrome)) == syndrome)
            } catch (_: IllegalArgumentException) {
                badReference()
            }
        }
    }

    fun xml(id: String, toc: String): String {
        valid(id == tocId)
        val trackCount = SEPARATOR.split(toc).size - 1
        val records = LinkedHashMap<Long, Entry>()
        for (entry in entries) {
            entry.validate(toc, trackCount)
            val previous = records.putIfAbsent(entry.id, entry)
            valid(previous == null || previous == entry)
        }
        return buildString {
            append("<ctdb xmlns=\"http://db.cuetools.net/ns/mmd-1.0#\">")
            for (entry in records.values) {
                append("<entry id=\"${entry.id}\" toc=\"$toc\"")
                append(" crc32=\"${HEX.toHexDigits(entry.crc32)}\" confidence=\"${entry.confidence}\"")
                entry.trackCrcs?.joinTo(this, separator = " ", prefix = " trackcrcs=\"", postfix = "\"") {
                    HEX.toHexDigits(it)
                }
                entry.stride?.let { append(" stride=\"$it\"") }
                entry.npar?.let { append(" npar=\"$it\"") }
                entry.syndrome?.let { append(" syndrome=\"$it\"") }
                append("/>")
                // All attributes are ASCII. Android's 384 Ki-char cap is stricter than the wire cap.
                limit(length + END_TAG.length <= 384 * 1024)
            }
            append(END_TAG)
        }
    }

    private companion object {
        private const val END_TAG = "</ctdb>"
        val SEPARATOR = Pattern.compile(":")
        val VERSION = Regex("[A-Za-z0-9._-]{1,64}")
        val HEX = HexFormat.of()

        fun badReference(): Nothing = throw Server.Problem(502, "BAD_REFERENCE")

        fun valid(ok: Boolean) {
            if (!ok) badReference()
        }

        fun limit(ok: Boolean) {
            if (!ok) throw Server.Problem(413, "TOO_LARGE")
        }
    }
}
