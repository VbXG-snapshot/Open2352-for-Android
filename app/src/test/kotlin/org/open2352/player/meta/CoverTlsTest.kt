package org.open2352.player.meta

import org.junit.Assert.*
import org.junit.Test
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

class CoverTlsTest {
    @Test fun supplementalTrustIsLimitedToLegacyExactCoverHost() {
        val conn = Connection("https://coverartarchive.org/release/id/front-250")
        val originalFactory = conn.sslSocketFactory
        val originalVerifier = conn.hostnameVerifier
        CoverTls.configure(conn, 23)
        assertNotSame(originalFactory, conn.sslSocketFactory)
        assertSame(originalVerifier, conn.hostnameVerifier)
        assertSame(originalFactory, HttpsURLConnection.getDefaultSSLSocketFactory())
        for (url in listOf("https://musicbrainz.org/", "https://archive.org/", "https://evil.coverartarchive.org/",
            "https://coverartarchive.org.evil.test/", "https://coverartarchive.org:444/", "https://user@coverartarchive.org/")) {
            val unrelated = Connection(url)
            CoverTls.configure(unrelated, 23)
            assertSame(url, originalFactory, unrelated.sslSocketFactory)
        }
        val modern = Connection("https://coverartarchive.org/")
        CoverTls.configure(modern, 24)
        assertSame(originalFactory, modern.sslSocketFactory)
    }

    @Test fun archiveImageNodeUsesSupplementalTrustWithoutSuffixSpoofing() {
        val node = Connection("https://dn721907.ca.archive.org/0/items/test.jpg")
        val original = node.sslSocketFactory
        CoverTls.configure(node, 23)
        assertNotSame(original, node.sslSocketFactory)
        for (host in listOf("dn721907.ca.archive.org.evil.test", "evilarchive.org", "evil.archive.org")) {
            val other = Connection("https://$host/")
            CoverTls.configure(other, 23)
            assertSame(original, other.sslSocketFactory)
        }
    }

    @Test fun bundledRootMatchesPublishedFingerprintAndIsSelfSignedCa() {
        val root = CoverTls.rootCertificate()
        val digest = MessageDigest.getInstance("SHA-256").digest(root.encoded).joinToString("") { "%02X".format(it) }
        assertEquals("96BCEC06264976F37460779ACF28C5A7CFE8A3C0AAE11A8FFCEE05C0BDDF08C6", digest)
        assertTrue(root.basicConstraints >= 0)
        root.checkValidity()
        root.verify(root.publicKey)
    }

    @Test fun supplementalManagerValidatesCertificatesRatherThanTrustingAll() {
        val root = CoverTls.rootCertificate()
        val supplemental = manager(root)
        supplemental.checkServerTrusted(arrayOf(root), "RSA")
        val unrelated = systemManager().acceptedIssuers.first { it.subjectX500Principal != root.subjectX500Principal }
        assertThrows(CertificateException::class.java) { supplemental.checkServerTrusted(arrayOf(unrelated), "RSA") }
    }

    @Test fun combinedManagerPreservesSystemTrustAndOnlyFallsBackForServerTrust() {
        val root = CoverTls.rootCertificate()
        val unrelated = systemManager().acceptedIssuers.first { it.subjectX500Principal != root.subjectX500Principal }
        val system = manager(unrelated)
        val combined = CoverTls.SystemThenSupplemental(system, manager(root))
        combined.checkServerTrusted(arrayOf(unrelated), unrelated.publicKey.algorithm)
        combined.checkServerTrusted(arrayOf(root), "RSA")
        assertThrows(CertificateException::class.java) { combined.checkClientTrusted(arrayOf(root), "RSA") }
        val third = systemManager().acceptedIssuers.first {
            it.subjectX500Principal != root.subjectX500Principal && it.subjectX500Principal != unrelated.subjectX500Principal
        }
        assertThrows(CertificateException::class.java) { combined.checkServerTrusted(arrayOf(third), third.publicKey.algorithm) }
        assertTrue(combined.acceptedIssuers.contains(unrelated))
        assertTrue(combined.acceptedIssuers.contains(root))
    }

    private fun systemManager(): X509TrustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).also {
        it.init(null as KeyStore?)
    }.trustManagers.filterIsInstance<X509TrustManager>().single()

    private fun manager(root: X509Certificate): X509TrustManager {
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).also { it.load(null, null); it.setCertificateEntry("root", root) }
        return TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).also { it.init(store) }
            .trustManagers.filterIsInstance<X509TrustManager>().single()
    }

    private class Connection(url: String) : HttpsURLConnection(URL(url)) {
        override fun getCipherSuite(): String = "unused"
        override fun getLocalCertificates(): Array<java.security.cert.Certificate>? = null
        override fun getServerCertificates(): Array<java.security.cert.Certificate> = emptyArray()
        override fun disconnect() {}
        override fun usingProxy(): Boolean = false
        override fun connect() {}
    }
}
