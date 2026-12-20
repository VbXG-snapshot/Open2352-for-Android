// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.net.URI
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Exercises per-connection policy and failure propagation, not a live certificate chain. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 22, 23, 24, 25, 29, 37])
class CtdbDirectTlsTest {
    @Test fun v2BadReferenceAppliesOnlyToItsLayoutEvenWithRetryAfter() {
        val mirror = CtdbMirror(fixtureService.host, mirrorOperator) { "test-._~".repeat(4) }
        val access = CtdbDirectAccess(1, mirror.service) { true }
        var opens = 0
        val client = CtdbDirectClient(CtdbDirectTransport.readOnly(mirror, true, { fail("no backoff") }) { url ->
            if (++opens == 1) OfflineHttps(url, 502, headers = mapOf("Content-Type" to "application/json",
                "Retry-After" to "60")).apply {
                errorBody = """{"version":2,"status":"BAD_REFERENCE"}""".byteInputStream()
            } else OfflineHttps(url, headers = mirrorHeaders)
        })
        failure(CtdbDirectException.Kind.PROTOCOL) { client.lookup(directDisc, access) }
        val next = org.open2352.player.rip.secure.VerificationDiscLayout(listOf(
            directDisc.tracks.first().copy(endLbaExclusive = 450000)), 450000)
        assertTrue(client.lookup(next, access).entries.isEmpty())
        assertEquals(2, opens)
    }

    @Test fun platformTrustAndHostnameChecksRemainInPlaceForBothHosts() {
        val factory = HttpsURLConnection.getDefaultSSLSocketFactory()
        val verifier = HttpsURLConnection.getDefaultHostnameVerifier()
        for (address in listOf(lookupUrl, "https://recovery.invalid/parity/1.bin")) {
            val connection = OfflineHttps(URI(address).toURL())
            CtdbDirectTls.configure(connection)
            assertSame(factory, connection.sslSocketFactory)
            assertSame(verifier, connection.hostnameVerifier)
            assertFalse(connection.instanceFollowRedirects)
        }
        assertSame(factory, HttpsURLConnection.getDefaultSSLSocketFactory())
        assertSame(verifier, HttpsURLConnection.getDefaultHostnameVerifier())
        for (problem in listOf(SSLHandshakeException("expired"), SSLHandshakeException("unknown CA"),
            SSLPeerUnverifiedException("wrong hostname"))) {
            var attempts = 0
            val client = offlineClient { url -> attempts++; OfflineHttps(url).apply { onSend = { throw problem } } }
            failure(CtdbDirectException.Kind.TLS) { client.lookup(directDisc, consent()) }
            assertEquals(1, attempts)
        }
    }
}
