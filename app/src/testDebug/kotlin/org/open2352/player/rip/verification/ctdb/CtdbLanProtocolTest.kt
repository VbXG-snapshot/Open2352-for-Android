// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.net.Proxy
import java.net.URI
import java.net.URL
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind

internal val lanHeaders = mapOf("Content-Type" to "text/xml; charset=UTF-8", "X-CTDB-State" to "ready",
    "X-CTDB-Snapshot" to "s1-synthetic", "X-CTDB-Result" to "ok", "Cache-Control" to "no-store",
    "X-CTDB-Last-Sync" to "2026-01-02T03:04:05.678Z")

/** Every send terminates at an in-memory connection, including negative cases. */
class CtdbLanProtocolTest {
    @get:Rule val temp = TemporaryFolder()
    private val sent = mutableListOf<OfflineHttps>()
    private var headers = lanHeaders
    private var xml = directXml(directRecord(11, 70, """trackcrcs="01234567 ffffffff"""") + directRecord(12, 1))
    private var code = 200
    private var clock = 1000L
    private var alter: (OfflineHttps) -> Unit = {}
    private val client = CtdbLanClient({ clock }) { url, proxy ->
        assertSame(Proxy.NO_PROXY, proxy)
        OfflineHttps(url, code, xml.toByteArray(), headers).also { sent += it; alter(it) }
    }
    private val owner by lazy { CtdbDirectConsent({ temp.root }, true, true,
        CtdbLookupRepository(client, Executor { it.run() }), Executor { it.run() }) }
    private fun query(): CtdbDirectLookup {
        if (owner.access() == null) assertNotNull(owner.commit(CtdbDirectChoice.confirmed(CtdbLocalChoices(false, false), client.service)))
        return owner.repository.lookup(directDisc, owner.access()!!)
    }

    @Test fun fixedDirectAnonymousGetNoCacheAndNoRepair() {
        val result = query()
        assertEquals(CtdbSnapshot("s1-synthetic", false), result.snapshot)
        assertEquals(listOf(70, 1), result.entries.map { it.entry.confidence })
        assertEquals(listOf(0x1234567L, 0xffffffffL), result.entries.first().trackCrcs)
        assertEquals(CtdbQueryStatus.PARTIAL_FOUND, CtdbQueryStatus.from(Result.success(result)))
        assertFalse(owner.downloadEnabled)
        val request = sent.single()
        assertEquals("http://192.168.31.241:23520/lookup2.php?version=3&ctdb=1&fuzzy=0&metadata=none&toc=0:300:601", request.url.toString())
        assertEquals("GET", request.requestMethod)
        assertFalse(request.doOutput || request.useCaches || request.instanceFollowRedirects)
        assertTrue(request.connectTimeout in 1..5000 && request.readTimeout in 1..10000)
        assertEquals("no-store", request.getRequestProperty("Cache-Control"))
        assertEquals("text/xml", request.getRequestProperty("Accept"))
        for (name in listOf("Cookie", "Authorization", "Proxy-Authorization", "Range")) assertNull(request.getRequestProperty(name))
        assertEquals(1, request.sends)
        assertEquals(1, request.disconnects)
        headers += "X-CTDB-Snapshot" to "s1-next"
        assertEquals("s1-next", query().snapshot!!.version)
        assertEquals(2, sent.size)
    }

    @Test fun onlyExactOriginOperatorAndProtocolCanBeRestoredAndNoLegacyGrantCanSend() {
        val s = client.service
        for (uri in listOf("http://192.168.31.241/", "http://192.168.31.242:23520/", "http://localhost:23520/",
            "http://192.168.31.241:23520/?foo", "http://u@192.168.31.241:23520/", "http://192.168.31.241:23520/../"))
            failure(Kind.PROTOCOL) { CtdbService(URI(uri), s.operator, s.protocol) }
        failure(Kind.PROTOCOL) { CtdbService(s.origin, "different", s.protocol) }
        failure(Kind.PROTOCOL) { CtdbService(s.origin, s.operator, 2) }
        assertNull(owner.commit(mirrorDraft()))
        failure(Kind.NOT_AUTHORIZED) { owner.repository.lookup(directDisc, consent()) }
        val bad = VerificationDiscLayout(listOf(directDisc.tracks.first().copy(endLbaExclusive = 450001)), 450001)
        failure(Kind.UNSUPPORTED) { client.endpoint(bad) }
        assertTrue(sent.isEmpty())
        query()
        val v2 = mirrorOwner(temp.root) { error("must not send") }
        assertNull(v2.restore())
        val access = owner.access()!!
        owner.commit(null)
        failure(Kind.NOT_AUTHORIZED) { client.query(directDisc, access) }
        assertEquals(1, sent.size)
    }

    @Test fun refusesSubstitutionAmbientHeadersRevocationAndEveryRedirect() {
        for (modify in listOf<(OfflineHttps) -> Unit>(
            { it.changeUrl(URL(it.url.toString().replace("23520/", "23521/"))) },
            { it.changeUrl(URL(it.url.toString().replace("lookup2.php", "submit.php"))) },
            { it.changeUrl(URL(it.url.toString() + "&extra=1")) },
            { it.setRequestProperty("Cookie", "fixture") }, { it.setRequestProperty("Authorization", "fixture") })) {
            alter = modify
            failure(Kind.PROTOCOL) { query() }
            assertEquals(0, sent.last().sends)
        }
        alter = { it.onSend = { owner.commit(null) } }
        failure(Kind.NOT_AUTHORIZED) { query() }
        assertTrue(sent.last().disconnects > 0)
        alter = {}
        code = 307
        headers += "Location" to client.endpoint(directDisc).toString()
        failure(Kind.PROTOCOL) { query() }
        assertEquals(2, sent.sumOf { it.sends })
    }

    @Test fun ambiguousOrUnsupportedEnvelopeAndBadRecordsAreNotMisses() {
        for (key in lanHeaders.keys) {
            headers = lanHeaders - key
            failure(Kind.PROTOCOL) { query() }
            headers = lanHeaders + (key.lowercase() to lanHeaders.getValue(key))
            failure(Kind.PROTOCOL) { query() }
        }
        for (invalid in listOf("X-CTDB-Result" to "error", "X-CTDB-Snapshot" to "a,b", "X-CTDB-State" to "syncing",
            "Content-Type" to "text/html", "Cache-Control" to "max-age=60", "Content-Range" to "bytes 0-3/4",
            "X-CTDB-Last-Sync" to "2026-02-31T23:15:30.456Z", "Location" to "https://other.invalid/")) {
            headers = lanHeaders + invalid
            failure(Kind.PROTOCOL) { query() }
        }
        headers = lanHeaders + ("Content-Length" to "800000")
        failure(Kind.TOO_LARGE) { query() }
        headers = lanHeaders
        for (bad in listOf(directRecord(1) + directRecord(1, 2), directRecord().replace("601", "602"),
            directRecord().replace("e4271471", "1234"), "<entry/>", "")) {
            xml = directXml(bad)
            failure(Kind.PROTOCOL) { query() }
        }
    }

    @Test fun onlyAnExplicitSnapshotBoundMissIsPartialNotAnOfficialVerdict() {
        code = 404
        headers = emptyMap()
        failure(Kind.PROTOCOL) { query() }
        headers = lanHeaders
        failure(Kind.PROTOCOL) { query() }
        headers = lanHeaders + ("X-CTDB-Result" to "not_found")
        val result = query()
        assertEquals(CtdbQueryStatus.PARTIAL_EMPTY, CtdbQueryStatus.from(Result.success(result)))
        assertEquals(CtdbSnapshot("s1-synthetic", false), result.snapshot)
    }

    @Test fun unavailableAndThrottledHaveDistinctBackoffsWithoutImmediateRetries() {
        for ((status, kind) in listOf(503 to Kind.SERVER, 429 to Kind.RATE_LIMITED)) {
            code = status
            headers = mapOf("Retry-After" to "5")
            val before = sent.size
            assertEquals(5000L, failure(kind) { query() }.retryAfterMillis)
            clock += 1000
            assertEquals(4000L, failure(kind) { query() }.retryAfterMillis)
            assertEquals(before + 1, sent.size)
            clock += 4000
        }
    }
}
