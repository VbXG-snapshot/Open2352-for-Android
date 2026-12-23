// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPOutputStream
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.*
import org.junit.Test
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.VerificationDatabase
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind

internal const val lookupUrl = "https://db.fixture.invalid/lookup2.php?version=3&ctdb=1&fuzzy=0&metadata=none&toc=0:300:601"
internal val fixtureService = java.net.URI("https://db.fixture.invalid/")
internal val fixtureIdentity = CtdbService.injected(fixtureService)
internal fun fixtureChoice(previous: CtdbLocalChoices) = CtdbDirectChoice.confirmed(previous, fixtureIdentity)
internal fun consent() = CtdbDirectAccess(1, fixtureService, recoveryAllowed = true) { true }
internal fun unconfiguredRepository() = CtdbLookupRepository(
    CtdbDirectClient(CtdbDirectTransport.readOnly(null, true) { error("no endpoint") }))
internal fun failure(kind: Kind, block: () -> Unit): CtdbDirectException =
    assertThrows(CtdbDirectException::class.java, block).also { assertEquals(kind, it.kind) }

/** No URL.openConnection even on an assertion failure. Recording boundary is the first send. */
internal class OfflineHttps(url: URL, private val code: Int = 200,
                            val bytes: ByteArray = directXml().toByteArray(),
                            private val headers: Map<String, String> = emptyMap()) : HttpsURLConnection(url) {
    var sends = 0
    var disconnects = 0
    var onSend: () -> Unit = {}
    var onClose: () -> Unit = {}
    var body: InputStream = bytes.inputStream()
    var errorBody: InputStream? = null
    override fun getErrorStream() = errorBody
    fun changeUrl(target: URL) { url = target }
    override fun getResponseCode(): Int { sends++; onSend(); return code }
    override fun getInputStream() = body
    override fun getHeaderField(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, true) }?.value
    override fun getHeaderFields() = headers.mapValues { listOf(it.value) }
    override fun getCipherSuite() = "unused"
    override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
    override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()
    override fun disconnect() { disconnects++; onClose() }
    override fun usingProxy() = false
    override fun connect() = error("Explicit connect not expected")
}

internal fun offlineClient(lookup: Boolean = true, recovery: Boolean = false, cacheMillis: Long = 0,
                           now: () -> Long = { 1000 }, wait: (Long) -> Unit = {},
                           open: (URL) -> OfflineHttps): CtdbDirectClient =
    CtdbDirectClient(CtdbDirectTransport(lookup, recovery, mapOf("db.fixture.invalid" to "/parity/"),
        cacheMillis, now, wait, fixtureService,
        { toc -> java.net.URI(lookupUrl.substringBefore("toc=") + "toc=$toc") }, open))

class CtdbDirectClientTest {
    @Test fun anActiveAccessCannotDispatchToADifferentInjectedService() {
        val service = java.net.URI("https://other.invalid/")
        var opens = 0
        val client = CtdbDirectClient(CtdbDirectTransport(true, false, emptyMap(), 0, { 1000 }, {}, service,
            { service.resolve("fixture?toc=$it") }) { opens++; OfflineHttps(it) })
        failure(Kind.NOT_AUTHORIZED) { client.lookup(directDisc, consent()) }
        assertEquals(0, opens)
    }

    @Test fun unconfiguredTransportHasNoEndpointEvenForValidMedia() {
        failure(Kind.NOT_AUTHORIZED) { CtdbDirectTransport.production.lookupEndpoint(directDisc) }
    }

    @Test fun productionAndRuntimeGatesAreIndependentAndNotBackendPermissions() {
        assertFalse(CtdbDirectPolicy.directLookupAllowed)
        assertFalse(CtdbDirectPolicy.directRecoveryDownloadAllowed)
        failure(Kind.NOT_AUTHORIZED) { CtdbDirectClient().lookup(directDisc, consent()) }
        failure(Kind.NOT_AUTHORIZED) { offlineClient(false, true) { error("not allowed") }.lookup(directDisc, consent()) }
        failure(Kind.NOT_AUTHORIZED) { offlineClient { error("not allowed") }.lookup(directDisc, CtdbDirectAccess(1, fixtureService) { false }) }
        failure(Kind.NOT_AUTHORIZED) { offlineClient { error("draft revision") }.lookup(directDisc, CtdbDirectAccess(0, fixtureService) { true }) }
        assertTrue(VerificationDatabase.values().none { it.lookupAllowed || it.recoveryAllowed || it.submissionAllowed })
    }

    @Test fun onlyLayoutAndOpen2352ClientIdentificationAreSent() {
        val sent = mutableListOf<OfflineHttps>()
        val client = offlineClient { url -> OfflineHttps(url, bytes = directXml(directRecord(extra = directEvidence)).toByteArray()).also(sent::add) }
        assertEquals(68L, client.lookup(directDisc, consent()).totalConfidence)
        val request = sent.single()
        assertEquals(lookupUrl, request.url.toString())
        assertEquals("GET", request.requestMethod)
        assertFalse(request.doOutput || request.instanceFollowRedirects || request.useCaches)
        assertTrue(request.connectTimeout in 1..15000 && request.readTimeout in 1..30000)
        assertTrue(request.getRequestProperty("User-Agent").startsWith("Open2352/"))
        assertEquals("gzip", request.getRequestProperty("Accept-Encoding"))
        assertNull(request.getRequestProperty("Range"))
        assertNull(request.getRequestProperty("Authorization"))
        assertTrue(request.disconnects > 0)
        for (track in listOf(VerificationTrack(1, 150, 751, true), VerificationTrack(1, 0, 751, false))) {
            failure(Kind.UNSUPPORTED) { client.lookup(VerificationDiscLayout(listOf(track), 751), consent()) }
        }
        assertEquals(1, sent.size)
    }

    @Test fun lookupWithEmptyMetadataNeverOpensHttpRecoveryAddress() {
        val requests = mutableListOf<OfflineHttps>()
        val client = offlineClient(recovery = true) { url ->
            OfflineHttps(url, bytes = directXmlWithPlaceholder().toByteArray()).also(requests::add)
        }
        val result = client.lookup(directDisc, consent())
        assertEquals("http://example.invalid/parity/1.bin", result.entries.first().hasParity)
        assertEquals(lookupUrl, requests.single().url.toString())
        assertEquals(1, requests.single().sends)
    }

    @Test fun lookupCannotFollowARecoveryRedirectEvenWhenBothGatesAreOpen() {
        val requests = mutableListOf<OfflineHttps>()
        val client = offlineClient(recovery = true) { url ->
            OfflineHttps(url, 307, headers = mapOf("Location" to "/parity/1.bin")).also(requests::add)
        }
        failure(Kind.PROTOCOL) { client.lookup(directDisc, consent()) }
        assertEquals(lookupUrl, requests.single().url.toString())
        assertNull(requests.single().getRequestProperty("Range"))
    }

    @Test fun redirectMustKeepExactEndpointAndLookupIdentity() {
        for (location in listOf("http://db.fixture.invalid/", "https://bad.invalid/", "//bad.invalid/lookup2.php",
            lookupUrl.replace("601", "602"), lookupUrl.replace("lookup2", "submit"), lookupUrl.replace("db.", "x@db."),
            lookupUrl.replace("invalid/", "invalid:444/"), "$lookupUrl#f", "https://db.fixture.invalid/../lookup2.php")) {
            var calls = 0
            val client = offlineClient { calls++; OfflineHttps(it, 302, headers = mapOf("Location" to location)) }
            failure(Kind.PROTOCOL) { client.lookup(directDisc, consent()) }
            assertEquals(location, 1, calls)
        }
        var calls = 0
        val loop = offlineClient { calls++; OfflineHttps(it, 307, headers = mapOf("Location" to lookupUrl)) }
        failure(Kind.PROTOCOL) { loop.lookup(directDisc, consent()) }
        assertTrue(calls in 1..4)
    }

    @Test fun revocationInterruptsBlockedConnectionAndCannotBeUndoneByReenable() {
        val entered = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val access = consent()
        var opens = 0
        val client = offlineClient { url ->
            opens++
            OfflineHttps(url).apply {
                onSend = { entered.countDown(); check(disconnected.await(5, TimeUnit.SECONDS)) }
                onClose = { disconnected.countDown() }
            }
        }
        val task = FutureTask { failure(Kind.NOT_AUTHORIZED) { client.lookup(directDisc, access) } }
        Thread(task).start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        access.revoke()
        task.get(5, TimeUnit.SECONDS)
        failure(Kind.NOT_AUTHORIZED) { client.lookup(directDisc, access) }
        assertEquals(1, opens)
    }

    @Test fun rechecksConsentBeforeSendRedirectAndRetry() {
        for (stop in listOf("send", "redirect", "retry")) {
            var current = true
            val sent = mutableListOf<OfflineHttps>()
            val client = offlineClient(wait = { current = false }) { url ->
                if (stop == "send") current = false
                OfflineHttps(url, if (stop == "retry") 503 else 302, headers = mapOf("Location" to lookupUrl)).apply {
                    sent.add(this)
                    onSend = { if (stop == "redirect") current = false }
                }
            }
            failure(Kind.NOT_AUTHORIZED) { client.lookup(directDisc, CtdbDirectAccess(1, fixtureService) { current }) }
            assertEquals(if (stop == "send") 0 else 1, sent.sumOf { it.sends })
        }
    }

    @Test fun rateLimitSurvivesAnImmediateManualRetryAndTimeoutRetriesAreBounded() {
        var now = 1000L
        var opens = 0
        val client = offlineClient(now = { now }) { url ->
            if (++opens == 1) OfflineHttps(url, 429, headers = mapOf("Retry-After" to "120")) else OfflineHttps(url)
        }
        assertEquals(120000L, failure(Kind.RATE_LIMITED) { client.lookup(directDisc, consent()) }.retryAfterMillis)
        now += 119999
        failure(Kind.RATE_LIMITED) { client.lookup(directDisc, consent()) }
        assertEquals(1, opens)
        now++
        assertTrue(client.lookup(directDisc, consent()).entries.isEmpty())
        val waits = mutableListOf<Long>()
        val timeout = offlineClient(wait = { waits.add(it) }) { url -> OfflineHttps(url).apply { onSend = { throw SocketTimeoutException() } } }
        failure(Kind.NETWORK) { timeout.lookup(directDisc, consent()) }
        assertTrue(waits.size in 1..2 && waits.all { it > 0 })
    }

    @Test fun transportErrorsAreNotEmptyLookupResults() {
        for ((code, kind) in listOf(404 to Kind.PROTOCOL, 204 to Kind.PROTOCOL, 206 to Kind.PROTOCOL, 500 to Kind.SERVER)) {
            failure(kind) { offlineClient { OfflineHttps(it, code) }.lookup(directDisc, consent()) }
        }
        failure(Kind.TLS) { offlineClient { throw SSLHandshakeException("bad chain") }.lookup(directDisc, consent()) }
        failure(Kind.PROTOCOL) { offlineClient { OfflineHttps(it, bytes = byteArrayOf(-1)) }.lookup(directDisc, consent()) }
        failure(Kind.PROTOCOL) { offlineClient { OfflineHttps(it, headers = mapOf("Content-Length" to "99")) }.lookup(directDisc, consent()) }
        failure(Kind.PROTOCOL) { offlineClient { OfflineHttps(it, headers = mapOf("Content-Encoding" to "br")) }.lookup(directDisc, consent()) }
    }

    @Test fun wireAndExpansionAreBoundedIndependentlyEvenWithoutContentLength() {
        fun gzip(bytes: ByteArray) = ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(bytes) } }.toByteArray()
        fun fetch(bytes: ByteArray, headers: Map<String, String> = emptyMap()) =
            offlineClient { OfflineHttps(it, bytes = bytes, headers = headers) }.lookup(directDisc, consent())
        val encoded = mapOf("Content-Encoding" to "gzip")
        assertEquals(68L, fetch(gzip(directXml(directRecord()).toByteArray()), encoded).totalConfidence)
        val cap = CtdbDirectLimits
        failure(Kind.TOO_LARGE) { fetch(ByteArray(0), mapOf("Content-Length" to Long.MAX_VALUE.toString())) }
        failure(Kind.TOO_LARGE) { fetch(ByteArray(cap.WIRE_BYTES + 1)) }
        failure(Kind.TOO_LARGE) { fetch(gzip(ByteArray(cap.XML_BYTES + 1)), encoded) }
        for (n in listOf(-1, 0)) {
            for ((len, compress) in listOf(cap.WIRE_BYTES to false, cap.XML_BYTES to true)) {
                val room = len + n - directXml("<entry/>").length
                val body = "界".repeat(room / 3) + " ".repeat(room % 3)
                val bytes = directXml("<entry/>$body").toByteArray()
                // Fits byte and character budgets; fails only the XML schema check.
                failure(Kind.PROTOCOL) { if (compress) fetch(gzip(bytes), encoded) else fetch(bytes) }
            }
        }
    }
}
