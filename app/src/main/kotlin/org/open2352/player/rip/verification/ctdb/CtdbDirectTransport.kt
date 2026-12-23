// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CancellationException
import java.util.concurrent.Semaphore
import java.util.zip.ZipException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind
import org.open2352.player.rip.verification.ctdb.CtdbRecoveryDownload.Candidate
import org.open2352.player.rip.verification.ctdb.CtdbRecoveryDownload.Confirmation
import org.open2352.player.rip.verification.ctdb.CtdbRecoveryDownload.Payload

/** Separate from the JSON/Bearer transport. An alternative release policy requires
 * an explicit connection factory; no production constructor accepts gate overrides. */
internal class CtdbDirectTransport private constructor(
    internal val lookupAllowed: Boolean,
    private val recoveryAllowed: Boolean,
    private val recoveryPaths: Map<String, String>,
    val cacheMillis: Long,
    val now: () -> Long,
    private val delay: (Long) -> Unit,
    val service: CtdbService?,
    private val endpoint: (String) -> URI,
    private val open: (URL) -> HttpsURLConnection,
    val mirror: CtdbMirror?
) {
    // Legacy XML and recovery fixtures must supply their own connection boundary.
    constructor(lookupAllowed: Boolean, recoveryAllowed: Boolean, recoveryPaths: Map<String, String>,
                cacheMillis: Long, now: () -> Long, delay: (Long) -> Unit, service: URI,
                endpoint: (String) -> URI, open: (URL) -> HttpsURLConnection) : this(lookupAllowed,
        recoveryAllowed, recoveryPaths, cacheMillis, now, delay, CtdbService.injected(service), endpoint, open, null)

    companion object {
        // This is the only real socket factory. Its target is a release decision, not an argument.
        val production = readOnly(CtdbDirectPolicy.mirror, CtdbDirectPolicy.directLookupAllowed) {
            it.openConnection() as HttpsURLConnection
        }

        fun readOnly(mirror: CtdbMirror?, released: Boolean, delay: (Long) -> Unit = Thread::sleep,
                     open: (URL) -> HttpsURLConnection): CtdbDirectTransport {
            val target = mirror?.takeIf { released && it.hasBearerProvider }
            // A snapshot isn't known before dispatch. Never enable the completed-result cache,
            // even if this response advertises max-age. A capture receipt is separately scoped.
            return CtdbDirectTransport(target != null, false, emptyMap(), 0, System::currentTimeMillis,
                delay, target?.service, { toc -> target?.endpoint(toc) ?: throw CtdbDirectException(Kind.NOT_AUTHORIZED) },
                open, target)
        }
    }

    private val origin get() = service?.origin ?: throw CtdbDirectException(Kind.NOT_AUTHORIZED)

    private val slots = Semaphore(2)
    @Volatile private var retryAt = 0L

    fun authorize(access: CtdbDirectAccess, recovery: Boolean = false) {
        if (service != access.service || !lookupAllowed || (recovery && (!recoveryAllowed || !access.recoveryAllowed)))
            throw CtdbDirectException(Kind.NOT_AUTHORIZED)
        access.checkActive()
    }

    fun recoveryUri(location: String?): URI {
        val uri = CtdbDirectTls.resolve(origin, location)
        val prefix = recoveryPaths[uri.host] ?: throw CtdbDirectException(Kind.NOT_AUTHORIZED)
        ctdbRequire(uri.rawQuery == null && prefix.startsWith('/') && prefix.endsWith('/') &&
            uri.rawPath.startsWith(prefix) && uri.rawPath.length > prefix.length &&
            uri.rawPath.drop(1).split('/').all { it.matches(Regex("[a-zA-Z0-9_-][a-zA-Z0-9_.-]*")) })
        return uri
    }

    fun lookupEndpoint(layout: VerificationDiscLayout): URI {
        val target = endpoint(directToc(layout))
        CtdbDirectTls.validate(target)
        ctdbRequire(target.rawAuthority == origin.rawAuthority)
        return target
    }

    /** The caller supplies a layout, never an arbitrary URI, range or headers. */
    fun lookup(layout: VerificationDiscLayout, access: CtdbDirectAccess,
               consume: (HttpsURLConnection, Int, () -> Unit) -> CtdbDirectClient.Response): CtdbDirectClient.Response =
        get(lookupEndpoint(layout), access, Deadline(), null, consume)

    private class Recovery(val grant: Confirmation, val current: () -> Confirmation?, val payload: Payload)

    /** There is no unconfirmed or arbitrary-range transport API. Freeze the exact grant
     * once, derive the URL and ranges from it, and re-read live consent at each boundary. */
    fun recovery(candidate: Candidate, access: CtdbDirectAccess, current: () -> Confirmation?): CtdbParity.Matrix {
        val deadline = Deadline()
        authorize(access, recovery = true)
        val selected = candidate.binding(access.revision)
        val supplied = current() ?: throw CtdbDirectException(Kind.NOT_AUTHORIZED)
        // A persistence adapter may reuse a mutable List. Never compare its object to
        // itself on a later check, or a changed confirmation will still appear equal.
        val grant = supplied.copy(binding = supplied.binding.copy(trackCrcs = supplied.binding.trackCrcs?.toList()))
        if (grant.binding != selected) throw CtdbDirectException(Kind.NOT_AUTHORIZED)
        authorize(access, recovery = true)
        if (grant.expiresAtMillis <= now()) throw CtdbDirectException(Kind.NOT_AUTHORIZED)
        val uri = recoveryUri(grant.binding.location)
        val payload = Payload(grant.binding)
        val recovery = Recovery(grant, current, payload)
        while (!payload.complete) {
            // A strong ETag is scoped to a resource. Never send If-Range to another URI,
            // including a redirector that led to the first partial response.
            get(payload.source ?: uri, access, deadline, recovery, payload::accept)
        }
        val matrix = payload.validate(selected)
        checkActive(access, recovery, deadline)
        return matrix
    }

    /** One budget for the entire operation, never reset by retries, redirects or ranges.
     * Elapsed time is monotonic even if the wall clock used for grants moves backwards. */
    private inner class Deadline {
        private val startNanos = System.nanoTime()
        private val startMillis = now()
        fun remaining(time: Long): Int {
            val elapsed = maxOf((System.nanoTime() - startNanos) / 1_000_000L, time - startMillis)
            if (elapsed >= 60000L) throw CtdbDirectException(Kind.NETWORK)
            return (60000L - elapsed).toInt()
        }
    }

    private fun checkActive(access: CtdbDirectAccess, recovery: Recovery?, deadline: Deadline): Int {
        authorize(access, recovery != null)
        if (recovery != null) {
            // This may block or even synchronously revoke the access token. Do not
            // sample the clock or consider consent settled until AFTER it returns.
            val latest = recovery.current()
            if (recovery.grant != latest) throw CtdbDirectException(Kind.NOT_AUTHORIZED)
            authorize(access, recovery = true)
        }
        val time = now()
        if (recovery != null && recovery.grant.expiresAtMillis <= time) throw CtdbDirectException(Kind.NOT_AUTHORIZED)
        // A clock callback can also cancel a job or cross its lease deadline without
        // revoking the shared token. Use this sample, not a second (possibly older) read.
        if (recovery == null) access.checkActive(time)
        return deadline.remaining(time)
    }

    /** Every hop is a fresh GET. A partial body is never retried in place. */
    private fun <T> get(start: URI, access: CtdbDirectAccess, deadline: Deadline, recovery: Recovery?,
                        consume: (HttpsURLConnection, Int, () -> Unit) -> T): T {
        fun check() { checkActive(access, recovery, deadline) }
        check()
        if (!slots.tryAcquire()) throw CtdbDirectException(Kind.BUSY)
        try {
            var target = start
            var redirects = 0
            var retries = 0
            while (true) {
                val budget = checkActive(access, recovery, deadline)
                CtdbDirectTls.validate(target)
                if (recovery != null) {
                    recoveryUri(target.toString())
                    recovery.payload.source?.let { ctdbRequire(target == it) }
                } else ctdbRequire(target.rawAuthority == origin.rawAuthority && target.rawPath == start.rawPath &&
                    target.rawQuery == start.rawQuery)
                val remaining = retryAt - now()
                if (remaining > 0) throw CtdbDirectException(Kind.RATE_LIMITED, remaining)
                var reading = false
                try {
                    val conn = open(target.toURL())
                    try {
                        ctdbRequire(conn.url.toString() == target.toString())
                        CtdbDirectTls.configure(conn)
                        conn.connectTimeout = minOf(conn.connectTimeout, budget)
                        conn.readTimeout = minOf(conn.readTimeout, budget)
                        conn.setRequestProperty("Accept-Encoding", if (recovery != null) "identity" else "gzip")
                        mirror?.configure(conn)
                        if (recovery != null) {
                            conn.setRequestProperty("Range", recovery.payload.range)
                            recovery.payload.etag?.let { conn.setRequestProperty("If-Range", it) }
                        }
                        // Disconnect is for already claimed requests. It may be delayed by
                        // earlier listeners, so only the token itself can authorize dispatch.
                        access.onRevoke(conn::disconnect).use {
                            access.claimDispatch(::check)
                            val code = conn.responseCode
                            check()
                            ctdbRequire(conn.url.toString() == target.toString())
                            when (code) {
                                301, 302, 303, 307, 308 -> {
                                    ctdbRequire(mirror == null && ++redirects <= 3)
                                    target = CtdbDirectTls.resolve(target, conn.singleHeader("Location"))
                                }
                                429, in 500..599 -> {
                                    if (code == 502 && mirror != null) {
                                        val rejected = mirror.badReference(conn, ::check)
                                        check()
                                        if (rejected) throw CtdbDirectException(Kind.PROTOCOL)
                                    }
                                    val header = conn.singleHeader("Retry-After")
                                    if (code == 429 || header != null) throttle(header)
                                    throw CtdbDirectException(Kind.SERVER)
                                }
                                else -> {
                                    reading = true
                                    val result = consume(conn, code, ::check)
                                    check()
                                    return result
                                }
                            }
                        }
                    } finally { conn.disconnect() }
                    continue
                } catch (e: IOException) {
                    check()
                    val failure = when (e) {
                        is CtdbDirectException -> e
                        is SSLException -> CtdbDirectException(Kind.TLS)
                        is ZipException, is java.io.EOFException, is java.nio.charset.CharacterCodingException ->
                            CtdbDirectException(Kind.PROTOCOL)
                        else -> CtdbDirectException(Kind.NETWORK)
                    }
                    if (reading || retries >= 2 || (e !is SocketTimeoutException && failure.kind != Kind.SERVER)) throw failure
                }
                try {
                    delay(500L shl retries++)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw CancellationException()
                }
            }
        } finally { slots.release() }
    }

    @Synchronized private fun throttle(header: String?): Nothing {
        val current = now()
        retryAt = maxOf(retryAt, ctdbRetryAt(header, current))
        throw CtdbDirectException(Kind.RATE_LIMITED, retryAt - current)
    }
}

internal fun ctdbRetryAt(header: String?, current: Long): Long {
    val text = header?.trim().orEmpty()
    val until = if (text.isNotEmpty() && text.all { it in '0'..'9' }) {
        val seconds = text.toLongOrNull() ?: Long.MAX_VALUE
        if (seconds > (Long.MAX_VALUE - current) / 1000) Long.MAX_VALUE else current + seconds * 1000
    } else {
        val parser = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
            isLenient = false
            timeZone = TimeZone.getTimeZone("GMT")
        }
        val pos = ParsePosition(0)
        parser.parse(text, pos)?.time?.takeIf { pos.index == text.length } ?: (current + 60000L)
    }
    return maxOf(until, current + 1000L)
}

internal fun java.net.HttpURLConnection.singleHeader(name: String): String? {
    val matches = headerFields.entries.filter { it.key?.equals(name, true) == true }
    if (matches.isEmpty()) return null
    ctdbRequire(matches.size == 1 && matches.single().value.size == 1)
    return matches.single().value.single().trim()
}

internal fun java.net.HttpURLConnection.declaredLength(max: Int): Int? {
    val value = singleHeader("Content-Length") ?: return null
    ctdbRequire(singleHeader("Transfer-Encoding") == null && value.isNotEmpty() && value.all { it in '0'..'9' })
    val length = value.toLongOrNull() ?: throw CtdbDirectException(Kind.TOO_LARGE)
    ctdbLimit(length <= max)
    return length.toInt()
}

/** Probe at most one byte beyond the budget to distinguish exact-size EOF from overflow. */
internal class CtdbBoundedStream(source: InputStream, private val max: Int,
                                 private val active: () -> Unit) : FilterInputStream(source) {
    var count = 0
        private set
    override fun read(): Int {
        active()
        val value = super.read()
        if (value >= 0) ctdbLimit(++count <= max)
        return value
    }
    override fun read(bytes: ByteArray, off: Int, len: Int): Int {
        active()
        val n = super.read(bytes, off, minOf(len, max - count + 1))
        if (n > 0) {
            count += n
            ctdbLimit(count <= max)
        }
        return n
    }
}
