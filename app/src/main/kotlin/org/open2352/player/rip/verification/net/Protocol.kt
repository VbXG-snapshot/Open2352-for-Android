// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.net

import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.VerificationDatabase
import org.open2352.player.rip.verification.accuraterip.AccurateRip
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.digestHex
import java.io.IOException
import java.net.URI
import java.security.MessageDigest

internal fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).digestHex()
internal fun sha(text: String) = sha(text.toByteArray())
private val digest = Regex("[0-9a-f]{64}")

internal fun validateOrigin(value: String): URI = URI.create(value).also {
    require(value.length <= 300 && it.scheme == "https" && it.host != null && it.rawUserInfo == null &&
        it.rawPath.isEmpty() && it.rawQuery == null && it.rawFragment == null &&
        (it.port == -1 || it.port in 1..65535) && !value.endsWith(':'))
}

sealed class Operation(val jobId: String, val database: VerificationDatabase) {
    init { require(jobId.matches(Regex("[a-zA-Z0-9._~-]{1,128}"))) }
    internal abstract val body: String
    internal val fingerprint get() = sha("$jobId:$body")
    internal val allowed get() = when (this) {
        is Lookup -> database.lookupAllowed
        is Upload -> database.recoveryAllowed
        is Submission -> database.submissionAllowed
    }
}

/** Ephemeral: restore a pending job, not permission to send it. */
class Consent private constructor(private val fingerprint: String, private val origin: String, private val expiry: Long) {
    companion object {
        fun confirm(operation: Operation, origin: String, expiresAtMillis: Long): Consent {
            validateOrigin(origin)
            return Consent(operation.fingerprint, origin, expiresAtMillis)
        }
    }
    internal fun permits(op: Operation, target: String, now: Long) =
        now < expiry && target == origin && op.fingerprint == fingerprint
}

class Lookup(jobId: String, database: VerificationDatabase, layout: VerificationDiscLayout) : Operation(jobId, database) {
    private val id = requireNotNull(when (database) {
        VerificationDatabase.ACCURATE_RIP -> AccurateRip.discId(layout)
        VerificationDatabase.CTDB -> Ctdb.tocId(layout)
    })
    internal val toc = layout.tracks.map { it.beginLba } + layout.leadOutLba
    init { require(layout.leadOutLba <= 450000) }
    override val body = """{"version":1,"database":"$database","discId":"$id","toc":$toc}"""
}

class Upload(jobId: String, val size: Long, val sha256: String, val manifestSha256: String) :
    Operation(jobId, VerificationDatabase.CTDB) {
    init { require(size in 4..1073741824L && size % 4 == 0L && digest.matches(sha256) && digest.matches(manifestSha256)) }
    override val body = """{"version":1,"jobId":"$jobId","purpose":"CTDB_REPAIR","consent":true,"size":$size,"sha256":"$sha256","manifestSha256":"$manifestSha256"}"""
}

enum class UploadStatus { UPLOADING, QUEUED, READY, REPAIRED, REJECTED, UNCHANGED, CANCELLED, NOT_AUTHORIZED, DIGEST_MISMATCH, WORKER_FAILED }
enum class LookupStatus { NOT_AUTHORIZED, NO_REFERENCE, OK }
// Local failures must never become accepted wire statuses.
class LookupTransportException(val httpCode: Int?, cause: IOException) : IOException("Lookup transport failed", cause)
class LookupProtocolException(cause: IOException) : IOException("Invalid lookup response", cause)
/** The only transport that can issue a receipt is the injected offline fixture. */
enum class SubmissionReceiptSource { OFFLINE }
data class SubmissionReceipt(val requestId: String, val status: SubmissionState,
                             val source: SubmissionReceiptSource = SubmissionReceiptSource.OFFLINE)
data class Reference(val track: Int, val checksum: Long, val version: Int, val confidence: Int, val offset: Int)
data class LookupResult(val status: LookupStatus, val records: List<Reference>)
internal data class Session(val status: UploadStatus, val offset: Long, val expires: Long)

internal fun valid(condition: Boolean) { if (!condition) throw IOException("Invalid verification response") }

// Intentionally closed to the server's canonical v1 encoding. Match records one at a time;
// never recursively parse arbitrary JSON or coerce strings, duplicate fields or extra verdicts.
internal object Replies {
    private val session = Regex("""\{"version":1,"id":"([0-9a-f]{64})","status":"([A-Z_]{1,24})","offset":(0|[1-9][0-9]{0,9}),"expiresAt":([1-9][0-9]{0,17})\}""")
    private val header = Regex("""\{"version":1,"database":"([A-Z_]{1,16})","status":"([A-Z_]{1,24})","records":\[""")
    private val record = Regex("""\{"track":(0|[1-9][0-9]?),"checksum":"([a-fA-F0-9]{8})","version":([12]),"confidence":(0|[1-9][0-9]{0,9}),"offset":(-?(?:0|[1-9][0-9]{0,5}))\}""")
    private fun invalid(): Nothing = throw IOException("Malformed verification reply")

    fun session(text: String, id: String, size: Long, now: Long): Session {
        val fields = session.matchEntire(text)?.groupValues ?: invalid()
        val status = UploadStatus.entries.find { it.name == fields[2] } ?: invalid()
        val offset = fields[3].toLong()
        val expires = fields[4].toLong()
        valid(fields[1] == id && expires > now && offset in 0..size)
        if (status != UploadStatus.CANCELLED) valid((status == UploadStatus.UPLOADING) == (offset < size))
        return Session(status, offset, expires)
    }

    fun lookup(text: String, op: Lookup): LookupResult {
        val match = header.matchAt(text, 0) ?: invalid()
        valid(match.groupValues[1] == op.database.name)
        val status = LookupStatus.entries.find { it.name == match.groupValues[2] } ?: invalid()
        val records = mutableListOf<Reference>()
        var pos = match.value.length
        while (!text.startsWith("]}", pos)) {
            valid(records.size < 1024)
            if (records.isNotEmpty()) valid(text.getOrNull(pos++) == ',')
            val item = record.matchAt(text, pos) ?: invalid()
            val (track, crc, version, confidence, offset) = item.destructured
            val ref = Reference(track.toInt(), crc.toLong(16), version.toInt(), confidence.toIntOrNull() ?: invalid(), offset.toInt())
            valid(ref.offset in -100000..100000 && when (op.database) {
                VerificationDatabase.CTDB -> ref.track == 0 && ref.version == 1
                VerificationDatabase.ACCURATE_RIP -> ref.track in 1 until op.toc.size
            })
            records += ref
            pos += item.value.length
        }
        valid(pos+2 == text.length && (status == LookupStatus.OK) == records.isNotEmpty())
        return LookupResult(status, records)
    }
}
