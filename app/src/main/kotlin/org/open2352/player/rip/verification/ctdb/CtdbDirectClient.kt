// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.InputStreamReader
import java.net.URI
import java.util.zip.GZIPInputStream
import org.open2352.player.rip.secure.VerificationDiscLayout

/** Worker-only XML lookup. The mirror envelope never applies to offline v3 fixtures. */
internal class CtdbDirectClient(internal val transport: CtdbDirectTransport = CtdbDirectTransport.production) {
    internal fun endpoint(layout: VerificationDiscLayout): URI = transport.lookupEndpoint(layout)

    fun lookup(layout: VerificationDiscLayout, access: CtdbDirectAccess): CtdbDirectLookup =
        query(layout, access).records

    internal class Response(val records: CtdbDirectLookup, val cacheMillis: Long)

    internal fun query(layout: VerificationDiscLayout, access: CtdbDirectAccess): Response {
        transport.authorize(access)
        return transport.lookup(layout, access) { connection, code, check ->
            val snapshot = transport.mirror?.snapshot(connection, code)
            ctdbRequire(code == 200 && connection.singleHeader("Content-Range") == null)
            val encoding = connection.singleHeader("Content-Encoding")?.lowercase() ?: "identity"
            ctdbRequire(encoding == "identity" || encoding == "gzip")
            val length = connection.declaredLength(CtdbDirectLimits.WIRE_BYTES)
            // Local permission and a positive server max-age are both required.
            val age = connection.singleHeader("Cache-Control")?.let {
                Regex("max-age=([0-9]+)", RegexOption.IGNORE_CASE).matchEntire(it)?.groupValues?.get(1)?.toLongOrNull()
            } ?: 0L
            val ttl = minOf(age.coerceAtMost(86400) * 1000, transport.cacheMillis)
            CtdbBoundedStream(connection.inputStream, CtdbDirectLimits.WIRE_BYTES, check).use { wire ->
                val decoded = if (encoding == "gzip") GZIPInputStream(wire) else wire
                val input = CtdbBoundedStream(decoded, CtdbDirectLimits.XML_BYTES, check)
                val xml = InputStreamReader(input, Charsets.UTF_8.newDecoder()).use { reader ->
                    val buffer = CharArray(4096)
                    val text = StringBuilder()
                    while (true) {
                        val n = reader.read(buffer)
                        if (n < 0) break
                        ctdbLimit(n <= CtdbDirectLimits.XML_CHARS - text.length)
                        text.append(buffer, 0, n)
                    }
                    ctdbRequire(length == null || wire.count == length)
                    text.toString().removePrefix("\uFEFF")
                }
                Response(parseCtdbDirectXml(xml, layout, snapshot), ttl)
            }
        }
    }
}
