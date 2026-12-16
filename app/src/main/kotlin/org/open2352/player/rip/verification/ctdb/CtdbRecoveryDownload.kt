// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.net.URI
import javax.net.ssl.HttpsURLConnection
import kotlin.io.encoding.Base64
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind
import org.open2352.player.rip.verification.publication.RepairFormat

/** Worker-only. Never infers a recovery location from a CRC, a filename or a TOCID.
 * The job owner supplies the current lease/eligibility and persists explicit consent.
 * Partial data stays in bounded memory and is discarded on any failure or restart. */
internal class CtdbRecoveryDownload(client: CtdbDirectClient = CtdbDirectClient()) {
    private val transport = client.transport

    data class Binding(
        val revision: Long, val jobId: String, val toc: String, val recordId: Long, val crc32: Long,
        val confidence: Int, val offsetFrames: Int, val xmlStride: Int, val npar: Int,
        val locator: String, val location: String, val trackCrcs: List<Long>?, val format: RepairFormat
    ) {
        val downloadBytes: Int get() {
            val rowBytes = xmlStride * 4L
            ctdbLimit(rowBytes > 0 && npar.toLong() in 1..(CtdbDirectLimits.MATRIX_BYTES / rowBytes))
            return (rowBytes * npar).toInt()
        }
    }
    data class Confirmation(val binding: Binding, val expiresAtMillis: Long)
    data class Candidate(
        val jobId: String, val layout: VerificationDiscLayout, val record: CtdbDirectEntry,
        val offsetFrames: Int?, val format: RepairFormat, val completeAndPublishable: Boolean,
        val allReferencesMismatched: Boolean
    ) {
        /** Only pass a unique resolved offset; null never means zero. */
        fun binding(revision: Long): Binding {
            val e = record.entry
            val offset = offsetFrames ?: throw CtdbDirectException(Kind.UNSUPPORTED)
            val locator = record.locator ?: throw CtdbDirectException(Kind.UNSUPPORTED)
            val location = record.hasParity ?: throw CtdbDirectException(Kind.UNSUPPORTED)
            if (!completeAndPublishable || !allReferencesMismatched || jobId.isBlank() || e.confidence < 2 ||
                record.recordId <= 0 || e.recordId != record.recordId || record.toc != directToc(layout) ||
                e.tocId != Ctdb.tocId(layout)) throw CtdbDirectException(Kind.NOT_AUTHORIZED)
            if (!CtdbParity.supports(record.xmlStride, record.npar) || locator.size.toLong() != record.npar * 2L ||
                offset !in -CtdbWindow.MAX_REPAIR_OFFSET..CtdbWindow.MAX_REPAIR_OFFSET ||
                CtdbWindow.create(layout, offset) == null) throw CtdbDirectException(Kind.UNSUPPORTED)
            return Binding(revision, jobId, record.toc, record.recordId, e.crc32, e.confidence, offset,
                record.xmlStride, record.npar, Base64.encode(locator), location, record.trackCrcs, format)
        }
    }

    /** A non-null preview can be shown for explicit confirmation. No network or implicit grant. */
    fun preview(candidate: Candidate, access: CtdbDirectAccess): Binding? = try {
        transport.authorize(access, recovery = true)
        candidate.binding(access.revision).also {
            transport.recoveryUri(it.location)
            ctdbLimit(it.downloadBytes <= CtdbDirectLimits.DOWNLOAD_BYTES)
        }
    } catch (_: CtdbDirectException) { null }

    /** The caller must return null immediately if this job/permission is no longer live.
     * Revoke the access instance as well to disconnect a blocked socket immediately. */
    fun download(candidate: Candidate, access: CtdbDirectAccess,
                 current: () -> Confirmation?): CtdbParity.Matrix = transport.recovery(candidate, access, current)

    /** The bytes carry no record ID. Their provenance is the confirmed source, its
     * validated redirect chain and a single final resource; the first lane must also
     * match the selected record's entire inline locator before any matrix is returned. */
    internal class Payload(private val confirmed: Binding) {
        private val total = confirmed.downloadBytes
        private val bytes = ByteArray(total)
        private var position = 0
        private var consumed = 0L
        private var segments = 0
        var etag: String? = null
            private set
        var source: URI? = null
            private set
        val complete get() = position == total
        val range: String get() {
            ctdbLimit(segments < 8)
            return "bytes=$position-${total - 1}"
        }

        fun accept(conn: HttpsURLConnection, code: Int, check: () -> Unit) {
            val finalUrl = conn.url.toURI()
            ctdbRequire(source == null || source == finalUrl)
            ctdbRequire(conn.singleHeader("Content-Encoding")?.equals("identity", true) != false)
            val length = conn.declaredLength(total) ?: throw CtdbDirectException(Kind.PROTOCOL)
            val contentRange = conn.singleHeader("Content-Range")
            when (code) {
                200 -> {
                    // A full replacement from the same resource never appends to an old prefix.
                    ctdbRequire(contentRange == null && length == total)
                    position = 0
                }
                206 -> {
                    ctdbRequire(length in 1..(total - position) &&
                        contentRange == "bytes $position-${position + length - 1}/$total")
                    if (length != total) {
                        val tag = conn.singleHeader("ETag")
                        ctdbRequire(tag != null && tag.matches(Regex("\"[!#-~]{1,128}\"")))
                        if (position > 0) ctdbRequire(tag == etag)
                        etag = tag
                    }
                }
                else -> throw CtdbDirectException(Kind.PROTOCOL)
            }
            consumed += length
            ctdbLimit(++segments <= 8 && consumed <= CtdbDirectLimits.DOWNLOAD_BYTES)
            check()
            conn.inputStream.use { body ->
                val end = position + length
                while (position < end) {
                    check()
                    val n = body.read(bytes, position, minOf(16384, end - position))
                    ctdbRequire(n > 0)
                    position += n
                }
                check()
                ctdbRequire(body.read() == -1)
            }
            ctdbRequire(conn.url.toString() == finalUrl.toString())
            source = finalUrl
        }

        fun validate(selected: Binding): CtdbParity.Matrix {
            ctdbRequire(complete && source != null && selected == confirmed)
            return CtdbParity.toSyndrome(selected.recordId, confirmed.recordId, selected.xmlStride, selected.npar,
                Base64.decode(selected.locator), bytes, CtdbParity.Source.HASPARITY_SYNDROME_V3)
                ?: throw CtdbDirectException(Kind.PROTOCOL)
        }
    }
}
