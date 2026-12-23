// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.EOFException
import java.io.IOException
import java.net.CookieHandler
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URI
import java.net.URL
import java.nio.charset.CharacterCodingException
import java.text.ParsePosition
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Semaphore
import java.util.zip.ZipException
import org.open2352.player.BuildConfig
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind

/** One anonymous attempt per authorized flight. No cache, auth provider, redirects or recovery API. */
internal class CtdbLanClient(
    private val clock: () -> Long = System::currentTimeMillis,
    private val open: (URL, Proxy) -> HttpURLConnection = { url, proxy -> url.openConnection(proxy) as HttpURLConnection }
) : CtdbLookupClient {
    override val service = CtdbService(URI(BuildConfig.CTDB_BASE_URL + "/"), CtdbBuild.OPERATOR, CtdbBuild.PROTOCOL)
    override val readOnly = true
    private val slots = Semaphore(2)
    private data class Backoff(val kind: Kind, val until: Long)
    @Volatile private var backoff: Backoff? = null

    override fun now() = clock()
    override fun authorize(access: CtdbDirectAccess) {
        if (access.service != service || access.recoveryAllowed) throw CtdbDirectException(Kind.NOT_AUTHORIZED)
        access.checkActive()
    }

    override fun endpoint(layout: VerificationDiscLayout): URI {
        val toc = directToc(layout)
        if (!canonicalSnapshotToc(toc)) throw CtdbDirectException(Kind.UNSUPPORTED)
        ctdbRequire(CtdbBuild.isTestService(service.origin, service.operator, service.protocol))
        return URI("${CtdbBuild.ORIGIN}lookup2.php?version=3&ctdb=1&fuzzy=0&metadata=none&toc=$toc")
    }

    private fun checkBackoff() {
        val current = backoff ?: return
        val remaining = current.until - now()
        if (remaining > 0) throw CtdbDirectException(current.kind, remaining)
    }

    @Synchronized private fun throttle(kind: Kind, header: String?): Nothing {
        val time = now()
        val until = ctdbRetryAt(header, time).coerceAtMost(time + 86_400_000L)
        if (until >= (backoff?.until ?: 0L)) backoff = Backoff(kind, until)
        throw CtdbDirectException(kind, until - time)
    }

    override fun query(layout: VerificationDiscLayout, access: CtdbDirectAccess): CtdbDirectClient.Response {
        authorize(access)
        val target = endpoint(layout)
        checkBackoff()
        if (!slots.tryAcquire()) throw CtdbDirectException(Kind.BUSY)
        val start = System.nanoTime()
        fun check() {
            access.checkActive(now())
            if (System.nanoTime() - start >= 15_000_000_000L) throw CtdbDirectException(Kind.NETWORK)
        }
        try {
            // No global cookie store is installed by this app. Never inherit one if that changes.
            ctdbRequire(CookieHandler.getDefault() == null)
            val connection = open(target.toURL(), Proxy.NO_PROXY)
            try {
                connection.apply {
                    instanceFollowRedirects = false
                    useCaches = false
                    doOutput = false
                    requestMethod = "GET"
                    connectTimeout = 4000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", "Open2352/1.0 (Android)")
                    setRequestProperty("Accept", "text/xml")
                    setRequestProperty("Accept-Encoding", "identity")
                    setRequestProperty("Cache-Control", "no-store")
                }
                access.onRevoke(connection::disconnect).use {
                    access.claimDispatch {
                        check()
                        checkBackoff()
                        ctdbRequire(connection.url.toString() == target.toASCIIString() && CookieHandler.getDefault() == null)
                        ctdbRequire(connection.requestProperties.keys.none { it.lowercase() in
                            setOf("authorization", "proxy-authorization", "cookie", "cookie2", "range") })
                    }
                    val code = connection.responseCode
                    check()
                    ctdbRequire(connection.url.toString() == target.toASCIIString() && !connection.usingProxy())
                    when (code) {
                        401, 403 -> throw CtdbDirectException(Kind.NOT_AUTHORIZED)
                        413 -> throw CtdbDirectException(Kind.TOO_LARGE)
                        429 -> throttle(Kind.RATE_LIMITED, connection.singleHeader("Retry-After"))
                        in 500..599 -> throttle(Kind.SERVER, connection.singleHeader("Retry-After"))
                    }
                    val snapshot = connection.snapshot(code)
                    val records = if (code == 404) CtdbDirectLookup(emptyList(), snapshot) else {
                        val found = connection.readCtdbBody(layout, snapshot, ::check)
                        ctdbRequire(found.entries.isNotEmpty())
                        found
                    }
                    check()
                    return CtdbDirectClient.Response(records, 0)
                }
            } finally { connection.disconnect() }
        } catch (e: IOException) {
            check()
            throw when (e) {
                is CtdbDirectException -> e
                is ZipException, is EOFException, is CharacterCodingException -> CtdbDirectException(Kind.PROTOCOL)
                else -> CtdbDirectException(Kind.NETWORK)
            }
        } catch (_: SecurityException) {
            throw CtdbDirectException(Kind.NOT_AUTHORIZED)
        } finally { slots.release() }
    }

    private fun HttpURLConnection.snapshot(code: Int): CtdbSnapshot {
        ctdbRequire(code == 200 || code == 404)
        ctdbRequire(singleHeader("Location") == null && singleHeader("Content-Range") == null)
        ctdbRequire(singleHeader("Cache-Control").equals("no-store", true) && singleHeader("X-CTDB-State") == "ready")
        val result = singleHeader("X-CTDB-Result")
        if (code == 404) {
            // A generic web server 404, including a missing route, is never a lookup miss.
            ctdbRequire(result == "not_found")
            declaredLength(CtdbDirectLimits.WIRE_BYTES)
        } else {
            ctdbRequire(result == "ok" && singleHeader("Content-Type").orEmpty().matches(
                Regex("text/xml\\s*;\\s*charset=utf-8", RegexOption.IGNORE_CASE)))
        }
        val sync = singleHeader("X-CTDB-Last-Sync").orEmpty()
        ctdbRequire(sync.matches(Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}T[0-9]{2}:[0-9]{2}:[0-9]{2}(\\.[0-9]{1,9})?Z")))
        val date = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US).apply {
            timeZone = TimeZone.getTimeZone("UTC")
            isLenient = false
        }
        ctdbRequire(date.parse(sync.substring(0, 19), ParsePosition(0)) != null)
        // Ready and last-sync describe availability, not coverage of this layout.
        return try { CtdbSnapshot(singleHeader("X-CTDB-Snapshot").orEmpty(), false) }
        catch (_: IllegalArgumentException) { throw CtdbDirectException(Kind.PROTOCOL) }
    }
}
