// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.net.URI
import javax.net.ssl.HttpsURLConnection

/** System trust and hostname verification only, including API 21–23. No evidence
 * currently justifies extending CoverTls's unrelated host-specific trust policy. */
internal object CtdbDirectTls {
    fun configure(connection: HttpsURLConnection) {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        connection.requestMethod = "GET"
        connection.doOutput = false
        connection.setRequestProperty("User-Agent", "Open2352/1.0 (Android)")
    }

    fun validate(uri: URI) {
        val host = uri.host ?: throw CtdbDirectException(CtdbDirectException.Kind.PROTOCOL)
        ctdbRequire(uri.scheme == "https" && uri.rawUserInfo == null && uri.rawFragment == null &&
            (uri.rawAuthority == host || uri.rawAuthority == "$host:443"))
    }

    fun resolve(base: URI, value: String?): URI {
        ctdbRequire(!value.isNullOrBlank() && value.length <= CtdbDirectLimits.ATTRIBUTE_CHARS)
        val next = try { URI(value) } catch (_: java.net.URISyntaxException) {
            throw CtdbDirectException(CtdbDirectException.Kind.PROTOCOL)
        }
        // Check before resolve: URI.resolve would otherwise silently erase traversal.
        ctdbRequire(!value!!.startsWith("//") && !next.isOpaque && next.rawPath.split('/').none { it == "." || it == ".." })
        return base.resolve(next).also(::validate)
    }
}
