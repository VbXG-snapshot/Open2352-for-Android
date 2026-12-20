// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.ProtocolException
import java.net.SocketException
import java.net.URL
import java.util.concurrent.CancellationException
import java.util.concurrent.Executor
import java.util.zip.GZIPOutputStream
import javax.net.ssl.SSLHandshakeException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind

internal const val mirrorUrl = "https://db.fixture.invalid/v2/ctdb?toc=0:300:601"
internal const val mirrorOperator = "Open2352 合成测试组"
internal val mirrorHeaders = mapOf("Content-Type" to "application/xml; charset=utf-8",
    "X-Open2352-Protocol" to "2", "X-Open2352-Snapshot" to "demo-1", "X-Open2352-Complete" to "true")
internal val mirrorXml = directXml(directRecord(17, 68, """trackcrcs="01234567 ffffffff"""") + directRecord(18, 8))
private val synthetic = "Az0._~-x".repeat(4)
internal fun mirrorOwner(root: File, operator: String = mirrorOperator, released: Boolean = true,
                        bearer: (() -> String?)? = { synthetic }, executor: Executor = Executor { it.run() }, handoffMillis: Long = 0,
                        open: (URL) -> OfflineHttps): CtdbDirectConsent {
    val transport = CtdbDirectTransport.readOnly(CtdbMirror(fixtureService.host, operator, handoffMillis, bearer), released, {}, open)
    return CtdbDirectConsent({ root }, true, true, CtdbLookupRepository(CtdbDirectClient(transport), executor),
        Executor { it.run() }, trustedSession = { true })
}
internal fun mirrorDraft(operator: String = mirrorOperator) = CtdbDirectChoice.confirmed(CtdbLocalChoices(false, true),
    CtdbMirror(fixtureService.host, operator).service)

/** Both legacy and candidate adapters use the SAME synthetic host. No real sockets. */
class CtdbMirrorTest {
    @get:Rule val temp = TemporaryFolder()
    private val requests = mutableListOf<OfflineHttps>()
    private var response = mirrorHeaders
    private var body = mirrorXml.toByteArray()
    private var code = 200
    private val owner by lazy { mirrorOwner(temp.root) { url ->
        OfflineHttps(url, code, body, response).also(requests::add)
    } }
    private fun query(): CtdbDirectLookup {
        if (owner.access() == null) assertNotNull(owner.commit(mirrorDraft()))
        return owner.repository.lookup(directDisc, owner.access()!!)
    }

    @Test fun v2OnlyAcceptsCanonicalIncreasingSectorsWithinSnapshotBounds() {
        val mirror = CtdbMirror(fixtureService.host, mirrorOperator)
        val tracks = (0..98).joinToString(":")
        for (toc in listOf("0:1", "0:300:601", "$tracks:450000"))
            assertEquals("toc=$toc", mirror.endpoint(toc).rawQuery)
        for (toc in listOf("0:300:300", "0:300:299", "0:450001", "0:9999999999", "$tracks:99:100",
            "", "0", "0:0", "0:1:", "00:1", "0:01", "150:450:751", "0:+1", "0:-1", "0:1%3A2",
            "0:%31", "0:１", "0:1&toc=0:1", "0:1&version=1")) failure(Kind.UNSUPPORTED) { mirror.endpoint(toc) }
    }

    @Test fun overLimitLayoutIsRejectedBeforeSchedulingOpeningOrObtainingCredentialsOnlyOnV2() {
        var credentials = 0
        var scheduled = 0
        val candidate = mirrorOwner(temp.root, bearer = { credentials++; synthetic }, executor = Executor {
            scheduled++; it.run()
        }) { OfflineHttps(it, headers = mirrorHeaders).also(requests::add) }
        candidate.commit(mirrorDraft())!!
        fun layout(end: Int) = VerificationDiscLayout(listOf(VerificationTrack(1, 0, end, true)), end)
        for (end in listOf(450001, Int.MAX_VALUE)) {
            val disc = layout(end)
            assertNotNull(Ctdb.tocId(disc))
            assertEquals("0:$end", directToc(disc))
            failure(Kind.UNSUPPORTED) { candidate.repository.lookup(disc, candidate.access()!!) }
            assertTrue(offlineClient { OfflineHttps(it) }.lookup(disc, consent()).entries.isEmpty())
        }
        assertEquals(0, credentials)
        assertEquals(0, scheduled)
        assertTrue(requests.isEmpty())
        candidate.repository.lookup(layout(450000), candidate.access()!!)
        assertEquals("toc=0:450000", requests.single().url.query)
        assertEquals(1, credentials)
    }

    @Test fun missingBearerProviderCannotOpenOrSendEvenWithAnActiveGrant() {
        val mirror = CtdbMirror(fixtureService.host, mirrorOperator)
        val access = CtdbDirectAccess(1, mirror.service) { true }
        val transport = CtdbDirectTransport.readOnly(mirror, true) {
            OfflineHttps(it, headers = mirrorHeaders).also(requests::add)
        }
        failure(Kind.NOT_AUTHORIZED) { CtdbDirectClient(transport).lookup(directDisc, access) }
        assertTrue(requests.isEmpty())
        assertFalse(transport.lookupAllowed)
        failure(Kind.NOT_AUTHORIZED) { mirror.configure(OfflineHttps(URL(mirrorUrl))) }
    }

    @Test fun everyRetryRequiresFreshCredentialsAndStopsWhenProviderFails() {
        for (last in listOf<() -> String?>({ null }, { "" }, { "invalid" }, { throw SocketException() })) {
            requests.clear()
            var calls = 0
            val candidate = mirrorOwner(temp.root, bearer = {
                when (++calls) { 1 -> synthetic; 2 -> synthetic.reversed(); else -> last() }
            }) { OfflineHttps(it, 503).also(requests::add) }
            candidate.commit(mirrorDraft())!!
            failure(Kind.NOT_AUTHORIZED) { candidate.repository.lookup(directDisc, candidate.access()!!) }
            assertEquals(3, calls)
            assertEquals(listOf("Bearer $synthetic", "Bearer ${synthetic.reversed()}"),
                requests.filter { it.sends > 0 }.map { it.getRequestProperty("Authorization") })
        }
    }

    @Test fun bearerMatchesServerAlphabetAndInclusiveLengthBounds() {
        for (token in listOf(synthetic, synthetic.repeat(4))) {
            val request = OfflineHttps(URL(mirrorUrl))
            CtdbMirror(fixtureService.host, mirrorOperator) { token }.configure(request)
            assertEquals("Bearer $token", request.getRequestProperty("Authorization"))
        }
        for (token in listOf(synthetic.dropLast(1), synthetic.repeat(4) + "x", "$synthetic+", "$synthetic/",
            "$synthetic=", "${synthetic}é", "$synthetic\n")) {
            val request = OfflineHttps(URL(mirrorUrl))
            failure(Kind.NOT_AUTHORIZED) { CtdbMirror(fixtureService.host, mirrorOperator) { token }.configure(request) }
            assertNull(request.getRequestProperty("Authorization"))
        }
    }

    private val badReference = """{"version":2,"status":"BAD_REFERENCE"}"""
    private val json = mapOf("Content-Type" to "application/json", "Cache-Control" to "no-store")

    @Test fun exactBadReferenceIsNotRetriedOrAppliedToAnotherDisc() {
        val candidate = mirrorOwner(temp.root) { url ->
            if (url.query == "toc=0:300:601") OfflineHttps(url, 502, headers = json +
                ("Content-Length" to badReference.length.toString())).apply {
                errorBody = badReference.byteInputStream(); requests += this
            } else OfflineHttps(url, headers = mirrorHeaders).also(requests::add)
        }
        candidate.commit(mirrorDraft())!!
        val access = candidate.access()!!
        failure(Kind.PROTOCOL) { candidate.repository.lookup(directDisc, access) }
        val next = VerificationDiscLayout(listOf(directDisc.tracks[0], directDisc.tracks[1].copy(endLbaExclusive = 602)), 602)
        assertTrue(candidate.repository.lookup(next, access).entries.isEmpty())
        assertEquals(listOf("toc=0:300:601", "toc=0:300:602"), requests.map { it.url.query })
    }

    @Test fun unknownGatewayErrorsStayRetryableAndOnlyTheExactV2EnvelopeIsRecognized() {
        for ((status, text, headers) in listOf(Triple(502, null, json), Triple(502, badReference, emptyMap()),
            Triple(502, badReference, json + ("Content-Type" to "text/html")),
            Triple(502, badReference, json + ("Content-Length" to "500")),
            Triple(502, badReference, json + ("content-type" to "application/json")),
            Triple(502, badReference, json + ("Content-Encoding" to "gzip")),
            Triple(502, badReference, json + ("Content-Range" to "bytes 0-37/100")),
            Triple(502, badReference.replace(":2", ":1"), json), Triple(502, badReference.dropLast(1), json),
            Triple(502, badReference + "x".repeat(10000), json), Triple(502, "BAD_REFERENCE", json),
            Triple(503, badReference, json), Triple(504, badReference, json))) {
            requests.clear()
            val candidate = mirrorOwner(temp.root) { url -> OfflineHttps(url, status, headers = headers).apply {
                errorBody = text?.byteInputStream(); requests += this
            } }
            candidate.commit(mirrorDraft())!!
            failure(Kind.SERVER) { candidate.repository.lookup(directDisc, candidate.access()!!) }
            assertEquals(3, requests.size)
            if (text != null) assertTrue(requests.all { text.length - it.errorBody!!.available() <= badReference.length + 1 })
        }
        var legacyAttempts = 0
        failure(Kind.SERVER) { offlineClient { url -> OfflineHttps(url, 502, headers = json).apply {
            legacyAttempts++; errorBody = badReference.byteInputStream()
        } }.lookup(directDisc, consent()) }
        assertEquals(3, legacyAttempts)
    }

    private fun gateway(retryAfter: Boolean, errorStream: () -> InputStream): CtdbDirectConsent {
        val headers = if (retryAfter) json + ("Retry-After" to "60") else json
        return mirrorOwner(temp.root) { url -> OfflineHttps(url, 502, headers = headers).apply {
            errorBody = errorStream(); requests += this
        } }.also { it.commit(mirrorDraft())!! }
    }

    private fun failedRead(problem: () -> Throwable) = object : InputStream() {
        override fun read(): Int = throw problem()
    }

    private fun failedClose(text: String, problem: () -> Throwable) = object : ByteArrayInputStream(text.toByteArray()) {
        override fun close() = throw problem()
    }

    private fun assertGatewayPolicy(errorStream: () -> InputStream) {
        for (limited in listOf(false, true)) {
            requests.clear()
            val candidate = gateway(limited, errorStream)
            fun run() = candidate.repository.lookup(directDisc, candidate.access()!!)
            if (limited) {
                assertEquals(60_000L, failure(Kind.RATE_LIMITED) { run() }.retryAfterMillis)
                failure(Kind.RATE_LIMITED) { run() }
            } else failure(Kind.SERVER) { run() }
            assertEquals(if (limited) 1 else 3, requests.sumOf { it.sends })
        }
    }

    @Test fun unreadable502StillBacksOffOrHonorsRetryAfter() {
        assertGatewayPolicy { failedRead { SocketException("reset") } }
        assertGatewayPolicy { failedRead { ProtocolException("truncated") } }
        assertGatewayPolicy { failedRead { java.net.SocketTimeoutException("read timeout") } }
    }

    @Test fun unconfirmed502WithCloseFailureStillBacksOffOrHonorsRetryAfter() {
        assertGatewayPolicy { failedClose(badReference.replace(":2", ":1")) { SocketException("close") } }
        assertGatewayPolicy { failedClose(badReference + "x") { ProtocolException("close") } }
    }

    @Test fun confirmedBadReferenceSurvivesOrdinaryErrorStreamCloseFailure() {
        val candidate = gateway(true) { failedClose(badReference) { SocketException("close") } }
        failure(Kind.PROTOCOL) { candidate.repository.lookup(directDisc, candidate.access()!!) }
        assertEquals(1, requests.single().sends)
    }

    @Test fun gatewayProbeNeverConvertsTlsCancellationOrBudgetFailuresToRateLimit() {
        for ((kind, stream) in listOf<Pair<Kind, () -> InputStream>>(
            Kind.TLS to { failedRead { SSLHandshakeException("untrusted") } },
            Kind.TLS to { failedClose(badReference) { SSLHandshakeException("close") } },
            Kind.TLS to { failedClose("truncated") { SSLHandshakeException("close") } },
            Kind.NETWORK to { failedRead { CtdbDirectException(Kind.NETWORK) } },
            Kind.NETWORK to { failedRead { java.io.InterruptedIOException("interrupted") } },
            Kind.NOT_AUTHORIZED to { failedClose(badReference) { CtdbDirectException(Kind.NOT_AUTHORIZED) } })) {
            requests.clear()
            val candidate = gateway(true, stream)
            failure(kind) { candidate.repository.lookup(directDisc, candidate.access()!!) }
            assertEquals(1, requests.single().sends)
        }
        requests.clear()
        val cancelled = gateway(true) { failedRead { CancellationException() } }
        assertThrows(CancellationException::class.java) { cancelled.repository.lookup(directDisc, cancelled.access()!!) }
        assertEquals(1, requests.single().sends)
    }

    @Test fun truncatedGatewayErrorDoesNotBecomeAPermanentReferenceRejection() {
        val candidate = mirrorOwner(temp.root) { url -> OfflineHttps(url, 502, headers = json).apply {
            errorBody = object : java.io.InputStream() { override fun read(): Int = throw java.io.EOFException() }
            requests += this
        } }
        candidate.commit(mirrorDraft())!!
        failure(Kind.SERVER) { candidate.repository.lookup(directDisc, candidate.access()!!) }
        assertEquals(3, requests.size)
    }

    @Test fun revocationWhileReadingErrorStopsTheProbeAndFurtherSends() {
        lateinit var access: CtdbDirectAccess
        val candidate = mirrorOwner(temp.root) { url -> OfflineHttps(url, 502, headers = json).apply {
            errorBody = object : java.io.ByteArrayInputStream(badReference.toByteArray()) {
                override fun read(): Int { access.revoke(); return super.read() }
                override fun read(b: ByteArray, off: Int, len: Int): Int { access.revoke(); return super.read(b, off, len) }
            }
            requests += this
        } }
        candidate.commit(mirrorDraft())!!
        access = candidate.access()!!
        failure(Kind.NOT_AUTHORIZED) { candidate.repository.lookup(directDisc, access) }
        assertEquals(1, requests.size)
    }

    @Test fun candidateRejectsOfficialHostsNonOriginsAndCredentialInjection() {
        for (host in listOf("db.cue.tools", "db.cuetools.net", "cue.tools.", "DB.CUE.TOOLS", "", "127.0.0.1",
            "foo.invalid@elsewhere.invalid", "foo.invalid:444", "foo.invalid/elsewhere", "foo.invalid?query")) {
            assertThrows(IllegalArgumentException::class.java) { CtdbMirror(host, mirrorOperator) }
        }
        for (token in listOf(null, "", "bad\r\nInjected: x", "bad token")) {
            val denied = mirrorOwner(temp.root, bearer = { token }) { OfflineHttps(it).also(requests::add) }
            denied.commit(mirrorDraft())!!
            failure(Kind.NOT_AUTHORIZED) { denied.repository.lookup(directDisc, denied.access()!!) }
        }
        assertTrue(requests.all { it.sends == 0 })
    }

    @Test fun candidateNeverReleasesTheBearerToAnUnrelatedConnection() {
        var credentials = 0
        val mirror = CtdbMirror(fixtureService.host, mirrorOperator) { credentials++; synthetic }
        for (location in listOf(lookupUrl, "https://other.invalid/v2/ctdb?toc=0:300:601",
            "$mirrorUrl&debug=true", "https://db.fixture.invalid:8443/v2/ctdb?toc=0:300:601")) {
            val connection = OfflineHttps(URL(location))
            failure(Kind.PROTOCOL) { mirror.configure(connection) }
            assertNull(connection.getRequestProperty("Authorization"))
        }
        assertEquals(0, credentials)
    }

    @Test fun queuedMirrorCoalescesMediaShowsPendingAndNeverDeliversStaleCallbacks() {
        val pending = mutableListOf<Runnable>()
        val posted = mutableListOf<Runnable>()
        val received = mutableListOf<String>()
        val media = org.open2352.player.scsi.Toc.parse(byteArrayOf(0,26,1,2,0,16,1,0,0,0,0,0,0,16,2,0,0,0,1,44,0,16,-86,0,0,0,2,89))
        val consent = mirrorOwner(temp.root, executor = Executor { pending.add(it) }) {
            OfflineHttps(it, code, body, response).also(requests::add)
        }
        val events = CtdbPrefetch(consent, Executor { posted.add(it) }) { received += it.name }
        events.media(media, 1)
        assertTrue(pending.isEmpty() && posted.isEmpty())
        consent.commit(mirrorDraft())!!
        events.media(media, 1); events.media(media, 1)
        assertEquals(1, pending.size)
        pending.removeAt(0).run()
        response += "X-Open2352-Complete" to "false"
        events.media(media, 2)
        posted.toList().forEach { it.run() }; posted.clear()
        assertEquals(listOf("PENDING"), received)
        pending.removeAt(0).run(); posted.removeAt(0).run()
        assertEquals("PARTIAL_FOUND", received.last())
        body = directXml().toByteArray()
        events.media(media, 3); pending.removeAt(0).run(); posted.forEach { it.run() }; posted.clear()
        assertEquals("PARTIAL_EMPTY", received.last())
        code = 429
        events.media(media, 4); pending.removeAt(0).run(); posted.forEach { it.run() }; posted.clear()
        assertEquals("RATE_LIMITED", received.last())
        events.media(media, 5); consent.commit(null)
        pending.removeAt(0).run(); posted.forEach { it.run() }
        assertEquals("RATE_LIMITED", received.last())
        assertEquals(4, requests.size)
        assertFalse(File(temp.root, "verification-jobs").exists())
    }

    @Test fun candidateRequiresReleaseAndDisallowsDownloadEvenWithAnotherFlag() {
        val blocked = mirrorOwner(temp.root, released = false) { error("unreleased") }
        assertFalse(blocked.enabled)
        assertNull(blocked.commit(mirrorDraft()))
        assertFalse(owner.downloadEnabled)
        assertNull(owner.access())
        assertNull(owner.commit(fixtureChoice(CtdbLocalChoices(false, true))))
        assertNull(owner.commit(mirrorDraft("其他运营方")))
        failure(Kind.NOT_AUTHORIZED) { owner.repository.lookup(directDisc, consent()) }
        assertTrue(requests.isEmpty())
    }

    @Test fun candidateAcceptsGzipAndSendsOnlyOneFixedGetWithEphemeralCredential() {
        body = ByteArrayOutputStream().apply { GZIPOutputStream(this).use { it.write(body) } }.toByteArray()
        response += "Content-Encoding" to "gzip"
        val lookup = query()
        assertEquals(listOf(17L, 18L), lookup.entries.map { it.recordId })
        assertEquals(listOf(68, 8), lookup.entries.map { it.entry.confidence })
        assertEquals(listOf(0xe4271471L, 0xe4271471L), lookup.entries.map { it.entry.crc32 })
        assertEquals(listOf(0x01234567L, 0xffffffffL), lookup.entries.first().trackCrcs)
        assertNull(lookup.entries.last().trackCrcs)
        assertEquals(76L, lookup.totalConfidence)
        val request = requests.single()
        assertEquals(mirrorUrl, request.url.toString())
        assertEquals("GET", request.requestMethod)
        assertFalse(request.doOutput || request.useCaches || request.instanceFollowRedirects)
        assertEquals("Bearer $synthetic", request.getRequestProperty("Authorization"))
        assertEquals("application/xml", request.getRequestProperty("Accept"))
        assertNull(request.getRequestProperty("Range"))
        assertFalse(temp.root.listFiles()!!.any { it.readText().contains(synthetic) })
    }

    @Test fun envelopeIsRequiredEvenForEmptyAndErrorResponses() {
        body = directXml().toByteArray()
        for (name in mirrorHeaders.keys) {
            response = mirrorHeaders - name
            failure(Kind.PROTOCOL) { query() }
            response = mirrorHeaders + (name.lowercase() to mirrorHeaders.getValue(name))
            failure(Kind.PROTOCOL) { query() }
        }
        for (invalid in listOf("X-Open2352-Protocol" to "1", "X-Open2352-Complete" to "1",
            "X-Open2352-Snapshot" to "bad,header", "X-Open2352-Snapshot" to "a".repeat(65),
            "Content-Type" to "application/xml; charset=gbk", "Content-Type" to "application/json")) {
            response = mirrorHeaders + invalid
            failure(Kind.PROTOCOL) { query() }
        }
        response = mirrorHeaders
        assertTrue(query().entries.isEmpty())
        for ((status, reason) in listOf(400 to Kind.PROTOCOL, 401 to Kind.NOT_AUTHORIZED, 403 to Kind.NOT_AUTHORIZED,
            413 to Kind.TOO_LARGE, 503 to Kind.SERVER, 429 to Kind.RATE_LIMITED)) {
            code = status
            failure(reason) { query() }
        }
    }

    @Test fun candidateRefusesEvenExactRedirectAndNeverReusesUnknownSnapshot() {
        response += "Cache-Control" to "max-age=600"
        query()
        response += "X-Open2352-Snapshot" to "demo-2"
        body = directXml().toByteArray()
        assertTrue(query().entries.isEmpty())
        assertEquals(2, requests.size)
        for (location in listOf(mirrorUrl, lookupUrl, "https://other.invalid/", "/parity/17.bin")) {
            response = mirrorHeaders + ("Location" to location)
            code = 307
            val before = requests.size
            failure(Kind.PROTOCOL) { query() }
            assertEquals(before + 1, requests.size)
        }
        assertTrue(requests.all { it.url.toString() == mirrorUrl && it.sends == 1 })
    }

    @Test fun operatorAndProtocolChangesInvalidatePersistedConsentAndLiveAccess() {
        val applied = owner.commit(mirrorDraft())!!
        val same = mirrorOwner(temp.root) { error("no media") }
        assertEquals(applied, same.restore())
        val other = mirrorOwner(temp.root, "不同的运营方") { error("wrong owner") }
        assertNull(other.restore())
        assertNull(other.commit(applied))
        failure(Kind.NOT_AUTHORIZED) { other.repository.lookup(directDisc, owner.access()!!) }
        val old = CtdbDirectConsent({ temp.root }, true, false,
            CtdbLookupRepository(offlineClient { error("wrong protocol") }, Executor { it.run() }), Executor { it.run() })
        assertNull(old.restore())
        failure(Kind.NOT_AUTHORIZED) { old.repository.lookup(directDisc, owner.access()!!) }
        assertTrue(requests.isEmpty())
    }
}
