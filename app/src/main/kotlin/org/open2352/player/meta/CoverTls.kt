package org.open2352.player.meta

import java.net.HttpURLConnection
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Per-connection legacy cover trust; never changes global TLS or hostname verification. */
internal object CoverTls {
    private const val ROOT_SHA256 = "96BCEC06264976F37460779ACF28C5A7CFE8A3C0AAE11A8FFCEE05C0BDDF08C6"

    fun configure(connection: HttpURLConnection, sdk: Int) {
        val url = connection.url
        // Each redirect gets a new connection and is checked independently. Archive/CDN
        // destinations retain system trust unless separately verified and explicitly added.
        if (sdk > 23 || connection !is HttpsURLConnection ||
            !url.protocol.equals("https", ignoreCase = true) ||
            !(url.host.equals("coverartarchive.org", ignoreCase = true) ||
                url.host.equals("dn721907.ca.archive.org", ignoreCase = true)) ||
            (url.port != -1 && url.port != 443) || url.userInfo != null) return
        connection.sslSocketFactory = socketFactory
    }

    private val socketFactory by lazy {
        val system = trustManager(null)
        val store = KeyStore.getInstance(KeyStore.getDefaultType()).also {
            it.load(null, null)
            it.setCertificateEntry("isrg-root-x1", rootCertificate())
        }
        SSLContext.getInstance("TLS").also {
            it.init(null, arrayOf(SystemThenSupplemental(system, trustManager(store))), null)
        }.socketFactory
    }

    fun rootCertificate(): X509Certificate {
        // Official HTTPS source: https://letsencrypt.org/certs/isrgrootx1.pem
        // Published DER SHA-256 is checked both here and in the offline regression test.
        val root = CoverTls::class.java.getResourceAsStream("/org/open2352/player/meta/isrgrootx1.pem")
            ?.use { CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate }
            ?: throw CertificateException("Missing bundled ISRG Root X1")
        val expected = ROOT_SHA256.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        if (!MessageDigest.isEqual(expected, MessageDigest.getInstance("SHA-256").digest(root.encoded))) {
            throw CertificateException("Bundled ISRG Root X1 fingerprint mismatch")
        }
        return root
    }

    private fun trustManager(store: KeyStore?): X509TrustManager =
        TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).also { it.init(store) }
            .trustManagers.filterIsInstance<X509TrustManager>().first()

    internal class SystemThenSupplemental(
        private val system: X509TrustManager,
        private val supplemental: X509TrustManager
    ) : X509TrustManager {
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
            try {
                system.checkServerTrusted(chain, authType)
            } catch (systemFailure: CertificateException) {
                try {
                    supplemental.checkServerTrusted(chain, authType)
                } catch (supplementalFailure: CertificateException) {
                    supplementalFailure.addSuppressed(systemFailure)
                    throw supplementalFailure
                }
            }
        }
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) =
            system.checkClientTrusted(chain, authType)
        override fun getAcceptedIssuers(): Array<X509Certificate> =
            system.acceptedIssuers + supplemental.acceptedIssuers
    }
}
