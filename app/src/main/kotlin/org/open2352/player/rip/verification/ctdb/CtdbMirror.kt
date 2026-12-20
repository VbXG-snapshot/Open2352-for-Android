// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.DataInputStream
import java.io.IOException
import java.io.InterruptedIOException
import java.net.SocketTimeoutException
import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind
import org.open2352.player.rip.verification.net.sha

/** Non-secret identity shared by the prompt, durable consent, capture and transport.
 * Protocol 0 is reserved for explicitly injected legacy fixtures, never a mirror. */
@ConsistentCopyVisibility
data class CtdbService internal constructor(val origin: URI, val operator: String, val protocol: Int) {
    init {
        CtdbDirectTls.validate(origin)
        require(origin.rawQuery == null && origin.rawPath == "/")
        require(operator.isNotBlank() && operator.length <= 96 && operator.none { it.isISOControl() })
    }
    internal val id = sha("Open2352 CTDB\n$protocol\n${origin.toASCIIString()}\n$operator")
    internal companion object {
        fun injected(origin: URI) = CtdbService(origin, origin.host, 0)
    }
}

internal data class CtdbSnapshot(val version: String, val complete: Boolean) {
    init { require(version.matches(Regex("[A-Za-z0-9._-]{1,64}"))) }
}

/** Candidate read-only contract. Only the trusted release configuration supplies this
 * object. There is no user-provided URL, redirect, fallback or recovery endpoint. */
internal class CtdbMirror(host: String, operator: String, val handoffMillis: Long = 0,
                          private val bearer: (() -> String?)? = null) {
    companion object {
        const val PROTOCOL = 2
        private val BAD_REFERENCE = """{"version":2,"status":"BAD_REFERENCE"}""".toByteArray()
    }
    val service: CtdbService
    val hasBearerProvider get() = bearer != null
    init {
        require(handoffMillis in 0..86_400_000L)
        require(host.length <= 253 && host.matches(Regex("[a-z0-9.-]+")) && '.' in host &&
            host.substringAfterLast('.').any { it in 'a'..'z' } && host.split('.').all {
                it.length in 1..63 && !it.startsWith('-') && !it.endsWith('-')
            })
        require(listOf("cue.tools", "cuetools.net", "cuetools.org").none { host == it || host.endsWith(".$it") })
        service = CtdbService(URI("https://$host/"), operator, PROTOCOL)
    }

    // Request.snapshotId is narrower than offline CTDB: check before URI construction.
    private fun target(toc: String): URI? {
        if (toc.length > 1 + 99 * 7) return null
        val sectors = toc.split(':', limit = 101)
        if (sectors.size !in 2..100 || sectors[0] != "0") return null
        var previous = 0
        for (i in 1 until sectors.size) {
            val part = sectors[i]
            if (part.length !in 1..6 || part[0] == '0' || part.any { it !in '0'..'9' }) return null
            val lba = part.toInt()
            if (lba <= previous || lba > 450000) return null
            previous = lba
        }
        return service.origin.resolve("v2/ctdb?toc=$toc")
    }

    fun endpoint(toc: String): URI = target(toc) ?: throw CtdbDirectException(Kind.UNSUPPORTED)

    fun configure(connection: HttpsURLConnection) {
        val toc = connection.url.query.orEmpty().removePrefix("toc=")
        ctdbRequire(connection.url.toString() == target(toc)?.toASCIIString())
        connection.setRequestProperty("Accept", "application/xml")
        connection.setRequestProperty("Cache-Control", "no-store")
        // Fetch once per attempt, only after rechecking the exact destination.
        val token = try { bearer?.invoke() } catch (_: Exception) { null }
        if (token == null || !token.matches(Regex("[A-Za-z0-9._~-]{32,128}")))
            throw CtdbDirectException(Kind.NOT_AUTHORIZED)
        connection.setRequestProperty("Authorization", "Bearer $token")
    }

    /** Only Server.status(2, "BAD_REFERENCE") is a permanent rejection of this TOC.
     * Probe at most the canonical JSON and one EOF byte, never a gateway's whole page. */
    fun badReference(connection: HttpsURLConnection, check: () -> Unit): Boolean {
        try {
            if (!connection.singleHeader("Content-Type").equals("application/json", ignoreCase = true) ||
                connection.singleHeader("Content-Encoding")?.lowercase() !in listOf(null, "identity") ||
                connection.singleHeader("Content-Range") != null) return false
            val declared = connection.declaredLength(CtdbDirectLimits.WIRE_BYTES)
            if (declared != null && declared != BAD_REFERENCE.size) return false
        } catch (_: CtdbDirectException) { return false } // Not an unambiguous server envelope.
        val stream = probeIo { connection.errorStream } ?: return false
        val input = DataInputStream(CtdbBoundedStream(stream, BAD_REFERENCE.size + 1, check))
        return try {
            probeIo {
                val bytes = ByteArray(BAD_REFERENCE.size)
                input.readFully(bytes)
                bytes.contentEquals(BAD_REFERENCE) && input.read() == -1
            } == true
        } finally {
            // A close failure must neither undo an exact match nor hide a TLS error after EOF.
            probeIo { input.close() }
        }
    }

    // An unreadable diagnostic leaves the HTTP 502 and its Retry-After authoritative.
    // The transport checks the live grant and total deadline again after this probe.
    private inline fun <T> probeIo(block: () -> T): T? = try {
        block()
    } catch (e: IOException) {
        if (e is CtdbDirectException || e is SSLException ||
            (e is InterruptedIOException && e !is SocketTimeoutException)) throw e
        null
    }

    fun snapshot(connection: HttpsURLConnection, code: Int): CtdbSnapshot {
        when (code) {
            401, 403 -> throw CtdbDirectException(Kind.NOT_AUTHORIZED)
            413 -> throw CtdbDirectException(Kind.TOO_LARGE)
        }
        ctdbRequire(code == 200 && connection.singleHeader("Content-Type").orEmpty().matches(
            Regex("application/xml\\s*;\\s*charset=utf-8", RegexOption.IGNORE_CASE)))
        ctdbRequire(connection.singleHeader("X-Open2352-Protocol") == PROTOCOL.toString())
        val complete = connection.singleHeader("X-Open2352-Complete")?.toBooleanStrictOrNull()
            ?: throw CtdbDirectException(Kind.PROTOCOL)
        return try { CtdbSnapshot(connection.singleHeader("X-Open2352-Snapshot").orEmpty(), complete) }
        catch (_: IllegalArgumentException) { throw CtdbDirectException(Kind.PROTOCOL) }
    }
}
