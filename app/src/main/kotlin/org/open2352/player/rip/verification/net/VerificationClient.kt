// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.net

import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.secure.VerificationCancellation
import org.open2352.player.rip.verification.checkActive
import org.open2352.player.rip.verification.digestHex
import org.open2352.player.rip.RipCommitGate
import java.io.File
import java.io.InputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

private const val CHUNK = 1024 * 1024
private const val MAX_RESPONSE = 128 * 1024
internal class WireRequest(val method: String, val path: String, val headers: Map<String, String>, val body: ByteArray)
internal class WireResponse(val code: Int, val headers: Map<String, String>, val stream: InputStream) {
    constructor(code: Int, body: ByteArray) : this(code, emptyMap(), body.inputStream())
}

/** Blocking, worker-thread only. The injected fixture exchange never has a real transport fallback. */
class VerificationClient private constructor(private val origin: String, private val credential: () -> String,
    private val clock: () -> Long, private val fixture: ((WireRequest) -> WireResponse)?) {
    private val base = validateOrigin(origin)
    companion object {
        fun https(origin: String, credential: () -> String) = VerificationClient(origin, credential, System::currentTimeMillis, null)
        internal fun mock(origin: String, token: String, clock: () -> Long, exchange: (WireRequest) -> WireResponse) =
            VerificationClient(origin, { token }, clock, exchange)
        internal fun mock(origin: String, credential: () -> String, clock: () -> Long, exchange: (WireRequest) -> WireResponse) =
            VerificationClient(origin, credential, clock, exchange)
    }

    private fun <T> exchange(op: Operation, request: WireRequest, consume: (WireResponse) -> T): T {
        fun receive(response: WireResponse) = response.stream.use {
            if (response.code != 200) throw HttpFailure(response.code)
            consume(response)
        }
        if (fixture != null) return receive(fixture.invoke(request))
        check(op.allowed)
        val connection = base.resolve(request.path).toURL().openConnection() as HttpsURLConnection
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10000
            connection.readTimeout = 15000
            connection.requestMethod = request.method
            request.headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (request.body.isNotEmpty()) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(request.body.size)
                connection.outputStream.use { it.write(request.body) }
            }
            val code = connection.responseCode
            if (code != 200) throw HttpFailure(code)
            if (request.headers["Accept"] == "application/json") {
                valid(connection.contentType?.substringBefore(';') == "application/json" && connection.contentLength <= MAX_RESPONSE)
            }
            val headers = connection.headerFields.filterKeys { it != null }.mapValues { it.value.joinToString(",") }
            return receive(WireResponse(code, headers, connection.inputStream))
        } finally { connection.disconnect() }
    }

    private inner class Call(val op: Operation, val consent: Consent?, val token: String) {
        val owner = sha(token)
        fun checkConsent() {
            if (consent?.permits(op, origin, clock()) != true) throw SecurityException("Verification consent required")
        }
        fun send(method: String, path: String, bytes: ByteArray = byteArrayOf(), offset: Long? = null): String {
            valid(bytes.size <= if (offset == null) 16384 else CHUNK)
            val headers = mutableMapOf("Authorization" to "Bearer $token", "Accept" to "application/json")
            if (offset != null) {
                headers["Content-Type"] = "application/octet-stream"
                headers["Upload-Offset"] = offset.toString()
                headers["X-Chunk-SHA256"] = sha(bytes)
            } else if (bytes.isNotEmpty()) headers["Content-Type"] = "application/json"
            val request = WireRequest(method, path, headers, bytes)
            checkConsent()
            return exchange(op, request) { response ->
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                while (true) {
                    val n = response.stream.read(buffer)
                    if (n < 0) break
                    if (n == 0 || out.size() + n > MAX_RESPONSE) throw OversizedReply()
                    out.write(buffer, 0, n)
                }
                out.toByteArray().decodeToString()
            }
        }
    }

    private fun authorize(op: Operation, consent: Consent?): Call? {
        if (fixture == null && !op.allowed) return null
        if (consent?.permits(op, origin, clock()) != true) throw SecurityException("Verification consent required")
        val token = credential()
        require(token.matches(Regex("[A-Za-z0-9._~-]{32,128}")))
        return Call(op, consent, token)
    }

    private class HttpFailure(val code: Int) : IOException("Verification HTTP $code")
    private class OversizedReply : IOException("Oversized verification response")

    fun lookup(op: Lookup, consent: Consent?): LookupResult {
        val response = try {
            val call = authorize(op, consent) ?: return LookupResult(LookupStatus.NOT_AUTHORIZED, emptyList())
            call.send("POST", "/v1/lookup", op.body.toByteArray())
        } catch (e: OversizedReply) {
            throw LookupProtocolException(e)
        } catch (e: IOException) {
            throw LookupTransportException((e as? HttpFailure)?.code, e)
        }
        return try { Replies.lookup(response, op) } catch (e: IOException) { throw LookupProtocolException(e) }
    }

    /** Worker only. Reassert the exact upload manifest before opening the owner-scoped result.
     * scratch must be an app-private directory, never an output or source directory. */
    fun downloadResult(op: Upload, consent: Consent?, expected: ExpectedRepair, scratch: File,
                       gate: RipCommitGate, publish: RepairPublication? = null): RepairDownload {
        val cancel = VerificationCancellation(gate::isCancelled)
        cancel.checkActive()
        expected.validate(op, publish)
        val call = authorize(op, consent) ?: return RepairDownload(UploadStatus.NOT_AUTHORIZED)
        val id = sha("${call.owner}:${op.jobId}")
        cancel.checkActive()
        val reply = call.send("POST", "/v1/uploads", op.body.toByteArray())
        val session = Replies.session(reply, id, op.size, clock())
        cancel.checkActive()
        if (session.status != UploadStatus.READY && session.status != UploadStatus.REPAIRED) return RepairDownload(session.status)
        val deadline = minOf(session.expires, clock() + 5 * 60_000L)
        fun active() {
            cancel.checkActive()
            call.checkConsent()
            valid(clock() < deadline)
        }
        val request = WireRequest("GET", "/v1/uploads/$id/result", mapOf("Authorization" to "Bearer ${call.token}",
            "Accept" to "application/octet-stream", "Accept-Encoding" to "identity"), byteArrayOf())
        active()
        val publication = expected.receive(scratch, gate, publish, ::active) { save ->
            active()
            exchange(op, request) { response ->
                active()
                expected.checkHeaders(response.headers, op.size)
                save(response.stream)
            }
        }
        return RepairDownload(session.status, true, publication)
    }

    fun cancel(op: Upload, consent: Consent?): UploadStatus {
        val call = authorize(op, consent) ?: return UploadStatus.NOT_AUTHORIZED
        val id = sha("${call.owner}:${op.jobId}")
        val session = Replies.session(call.send("DELETE", "/v1/uploads/$id"), id, op.size, clock())
        valid(session.status == UploadStatus.CANCELLED)
        return session.status
    }

    /** Reopenable leased source. Hash before disclosing PCM, then check each bounded chunk again
     * to catch replacement between validation and transmission. No local offset is trusted. */
    fun upload(op: Upload, consent: Consent?, source: CompletedPcmAccess,
               cancellation: VerificationCancellation = VerificationCancellation { false }): UploadStatus {
        val call = authorize(op, consent) ?: return UploadStatus.NOT_AUTHORIZED
        val id = sha("${call.owner}:${op.jobId}")
        val path = "/v1/uploads/$id"
        fun session(text: String) = Replies.session(text, id, op.size, clock())
        fun chunks(consume: (Long, ByteArray) -> Unit) {
            cancellation.checkActive()
            DataInputStream(source.open()).use { input ->
                var pos = 0L
                while (pos < op.size) {
                    cancellation.checkActive()
                    call.checkConsent()
                    val bytes = ByteArray(minOf(CHUNK.toLong(), op.size-pos).toInt())
                    input.readFully(bytes)
                    cancellation.checkActive()
                    consume(pos, bytes)
                    pos += bytes.size
                }
                if (input.read() != -1) throw IOException("Extra PCM")
            }
        }
        val whole = MessageDigest.getInstance("SHA-256")
        val hashes = mutableListOf<String>()
        chunks { _, bytes -> whole.update(bytes); hashes += sha(bytes) }
        if (whole.digest().digestHex() != op.sha256) throw IOException("PCM digest mismatch")
        cancellation.checkActive()
        // Idempotent create verifies the exact manifest, including on a cold resume.
        val created = session(call.send("POST", "/v1/uploads", op.body.toByteArray()))
        if (created.status != UploadStatus.UPLOADING) return created.status
        cancellation.checkActive()
        var current = session(call.send("GET", path))
        valid(current.offset >= created.offset && current.expires == created.expires)
        if (current.status != UploadStatus.UPLOADING) return current.status
        chunks { pos, bytes ->
            if (sha(bytes) != hashes[(pos / CHUNK).toInt()]) throw IOException("PCM changed")
            if (current.offset < pos + bytes.size) {
                val data = if (pos == current.offset) bytes else bytes.copyOfRange((current.offset-pos).toInt(), bytes.size)
                cancellation.checkActive()
                valid(clock() < current.expires)
                current = session(call.send("PUT", path, data, current.offset))
                valid(current.offset == pos + bytes.size && current.expires == created.expires &&
                    (current.status == UploadStatus.UPLOADING || current.status == UploadStatus.QUEUED))
            }
        }
        return current.status
    }

    internal val offlineSubmissionFixture get() = fixture != null

    internal fun permitsSubmission(op: Submission, consent: Consent?): Boolean {
        if (!offlineSubmissionFixture) return false // No approved real submission transport.
        if (consent?.permits(op, origin, clock()) != true) throw SecurityException("Verification consent required")
        return true
    }

    internal fun submit(op: Submission, consent: Consent?, cancellation: VerificationCancellation,
                        claim: () -> Boolean): SubmissionReceipt? {
        // Only credential acquisition is known not to have dispatched. Never retry exchange or checkpoint I/O.
        fun prepare(attempt: Int): Call {
            cancellation.checkActive()
            check(permitsSubmission(op, consent))
            return try { checkNotNull(authorize(op, consent)) } catch (e: IOException) {
                if (attempt >= 3) throw e
                prepare(attempt + 1)
            }
        }
        val call = prepare(1)
        val id = sha("${call.owner}:${op.database}:${op.key}")
        call.checkConsent()
        cancellation.checkActive()
        if (!claim()) return null
        cancellation.checkActive()
        val response = call.send("POST", "/v1/submissions", op.body.toByteArray())
        valid(response == """{"version":1,"status":"NOT_AUTHORIZED","requestId":"$id"}""")
        return SubmissionReceipt(id, SubmissionState.NOT_AUTHORIZED)
    }
}
