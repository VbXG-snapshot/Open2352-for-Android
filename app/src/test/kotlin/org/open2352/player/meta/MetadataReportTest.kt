package org.open2352.player.meta

import org.junit.Assert.*
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLException

class MetadataReportTest {
    @Test fun classificationsPreserveOriginalCauseWithoutInventingNetworkDiagnosis() {
        val timeout = MetadataFailure.from("Cover Art Archive", "专辑封面", SocketTimeoutException("read timed out"))
        assertEquals(FailureKind.TIMEOUT, timeout.kind)
        assertTrue(timeout.summary().contains("连接超时"))
        assertEquals("read timed out", timeout.detail)
        assertEquals(FailureKind.DNS, MetadataFailure.from("MB", "专辑标签", UnknownHostException("host")).kind)
        assertEquals(FailureKind.TLS, MetadataFailure.from("MB", "专辑标签", SSLException("certificate")).kind)
        val server = MetadataFailure.from("MB", "专辑标签", MetadataHttpException(503, "url"))
        assertEquals(503, server.code)
        assertFalse(server.summary().contains("检查网络"))
        assertTrue(server.summary().contains("503"))
    }
    @Test fun summaryDisplaysConcreteDetailsAndCodesWithoutStackTraces() {
        for ((kind, code, detail) in listOf(
            Triple(FailureKind.MISSING, 404, "HTTP 404: release absent"),
            Triple(FailureKind.PARSE, 210, "210 follows: missing terminator"),
            Triple(FailureKind.TLS, null, "certificate expired"),
            Triple(FailureKind.CACHE, null, "disk full"))) {
            val failure = MetadataFailure("source", "专辑标签", kind, detail, code, "FULL STACK")
            val summary = failure.summary()
            assertTrue("$kind must display original detail", summary.contains(detail))
            code?.let { assertTrue(summary.contains(it.toString())) }
            assertFalse(summary.contains("FULL STACK"))
        }
    }
    @Test fun requestLogContainsOnlyItsEventsAndOriginalException() {
        val report = MetadataReport("disc", true)
        report.events.add("MusicBrainz GET HTTP 503")
        report.failures.add(MetadataFailure.from("MusicBrainz", "专辑标签", MetadataHttpException(503, "url")))
        val log = report.log("1.0", "Android 29")
        assertTrue(log.contains("Android 29")); assertTrue(log.contains("HTTP 503"))
        assertTrue(log.contains("bypassCache=true")); assertTrue(log.contains("MetadataHttpException"))
        assertFalse(log.contains("logcat"))
    }
}
