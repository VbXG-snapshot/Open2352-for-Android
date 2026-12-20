// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind
import org.open2352.player.rip.verification.ctdb.CtdbRecoveryDownload.Candidate
import org.open2352.player.rip.verification.ctdb.CtdbRecoveryDownload.Confirmation
import org.open2352.player.rip.verification.publication.RepairFormat
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29])
class CtdbRecoveryDownloadTest {
    private val raw = ByteArray(188160).apply {
        for (i in 0..7) { this[i * 23520] = (i * 2).toByte(); this[i * 23520 + 1] = (i * 2 + 1).toByte() }
    }
    private fun record(extra: String = directEvidence, id: Long = 1, confidence: Int = 68) =
        parseCtdbDirectXml(directXml(directRecord(id, confidence, extra)), directDisc).entries.single()
    private val candidate = Candidate("job", directDisc, record(), -6, RepairFormat.WAV,
        completeAndPublishable = true, allReferencesMismatched = true)
    private val access = consent()
    private fun grant(c: Candidate = candidate) = Confirmation(c.binding(access.revision), 2000L)
    private fun response(url: URL, code: Int = 200, bytes: ByteArray = raw, range: String? = null,
                         etag: String? = null, length: String = bytes.size.toString(), encoding: String = "identity") =
        OfflineHttps(url, code, bytes, buildMap {
            put("Content-Length", length)
            put("Content-Encoding", encoding)
            range?.let { put("Content-Range", it) }
            etag?.let { put("ETag", it) }
        })
    private fun download(c: Candidate = candidate, open: (URL) -> OfflineHttps): CtdbParity.Matrix =
        CtdbRecoveryDownload(offlineClient(recovery = true, open = open)).download(c, access) { grant(c) }

    @Test fun noUnconfirmedRangeEntryPoint() {
        val sent = mutableListOf<OfflineHttps>()
        val client = offlineClient(recovery = true) { response(it).also(sent::add) }
        // Exercise the lower boundary directly: the wrapper must not be the only gate.
        failure(Kind.NOT_AUTHORIZED) { client.transport.recovery(candidate, access) { null } }
        failure(Kind.NOT_AUTHORIZED) { client.transport.recovery(candidate, access) { grant(candidate.copy(jobId = "other")) } }
        assertTrue(sent.isEmpty())
    }

    @Test fun revokeInsideLastConfirmationCannotDispatchEvenAfterDisconnect() {
        val opened = mutableListOf<OfflineHttps>()
        val service = CtdbRecoveryDownload(offlineClient(recovery = true) { response(it).also(opened::add) })
        val confirmation = grant()
        failure(Kind.NOT_AUTHORIZED) {
            service.download(candidate, access) {
                if (opened.isNotEmpty()) access.revoke()
                confirmation
            }
        }
        assertEquals(0, opened.single().sends)
        assertTrue(opened.single().disconnects > 0)
    }

    @Test fun cancellationOwnsPendingConnectionWhileConfirmationIsBlocked() {
        val entered = CountDownLatch(1)
        val disconnected = CountDownLatch(1)
        val opened = mutableListOf<OfflineHttps>()
        val service = CtdbRecoveryDownload(offlineClient(recovery = true) { url ->
            response(url).apply { onClose = { disconnected.countDown() } }.also(opened::add)
        })
        val confirmation = grant()
        val task = FutureTask {
            failure(Kind.NOT_AUTHORIZED) {
                service.download(candidate, access) {
                    if (opened.isNotEmpty()) {
                        entered.countDown()
                        check(disconnected.await(5, TimeUnit.SECONDS))
                    }
                    confirmation
                }
            }
        }
        Thread(task).start()
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        access.revoke()
        task.get(5, TimeUnit.SECONDS)
        assertEquals(0, opened.single().sends)
    }

    @Test fun revokedTokenPreventsDispatchBeforeItsDisconnectListenerRuns() {
        revokeWhileCheckingClock(chained = false)
    }

    @Test fun revokedParentPreventsDispatchBeforeChildCancellationRuns() {
        revokeWhileCheckingClock(chained = true)
    }

    private fun revokeWhileCheckingClock(chained: Boolean) {
        val clockEntered = CountDownLatch(1)
        val resumeClock = CountDownLatch(1)
        val listenerEntered = CountDownLatch(1)
        val resumeListener = CountDownLatch(1)
        val opened = mutableListOf<OfflineHttps>()
        // Register first: revoke has committed, but neither the child token nor the
        // transport's disconnect callback has yet been notified.
        val earlier = access.onRevoke {
            listenerEntered.countDown()
            resumeListener.await(15, TimeUnit.SECONDS)
        }
        val token = if (chained) access.recoveryTransfer { true } else access
        val forward = if (chained) access.onRevoke(token::revoke) else null
        val service = CtdbRecoveryDownload(offlineClient(recovery = true, now = {
            if (opened.isNotEmpty() && clockEntered.count > 0L) {
                clockEntered.countDown()
                check(resumeClock.await(10, TimeUnit.SECONDS))
            }
            1000L // still before expiry
        }) { response(it).also(opened::add) })
        val grant = grant()
        val task = FutureTask { failure(Kind.NOT_AUTHORIZED) { service.download(candidate, token) { grant } } }
        val worker = Thread(task)
        val revoker = Thread(access::revoke)
        try {
            worker.start()
            assertTrue("final pre-dispatch clock not reached", clockEntered.await(5, TimeUnit.SECONDS))
            revoker.start()
            assertTrue("revocation blocked by clock callback", listenerEntered.await(5, TimeUnit.SECONDS))
            resumeClock.countDown()
            task.get(5, TimeUnit.SECONDS)
            assertEquals("revocation already committed", 0, opened.single().sends)
        } finally {
            resumeClock.countDown()
            resumeListener.countDown()
            worker.join(5000)
            revoker.join(5000)
            forward?.close()
            earlier.close()
        }
    }

    @Test fun unrelatedRevocationDuringFinalCheckDoesNotCancelOrDuplicateDispatch() {
        val other = consent()
        val opened = mutableListOf<OfflineHttps>()
        val client = offlineClient(recovery = true, now = {
            if (opened.isNotEmpty()) other.revoke()
            1000L
        }) { response(it).also(opened::add) }
        val matrix = CtdbRecoveryDownload(client).download(candidate, access) { grant() }
        assertArrayEquals(raw, matrix.bytes)
        assertEquals(1, opened.single().sends)
    }

    @Test fun expiryInsideLastConfirmationCannotDispatch() {
        val opened = mutableListOf<OfflineHttps>()
        var now = 1000L
        val service = CtdbRecoveryDownload(offlineClient(recovery = true, now = { now }) { response(it).also(opened::add) })
        val confirmation = grant()
        failure(Kind.NOT_AUTHORIZED) {
            service.download(candidate, access) {
                if (opened.isNotEmpty()) now = confirmation.expiresAtMillis
                confirmation
            }
        }
        assertEquals(0, opened.single().sends)
    }

    @Test fun revokedAtRedirectRetryOrNextRangeCannotDispatchAnotherGet() {
        for (step in listOf(302, 503, 206)) {
            val token = consent()
            val opened = mutableListOf<OfflineHttps>()
            val service = CtdbRecoveryDownload(offlineClient(recovery = true) { url ->
                val connection = when {
                    opened.isNotEmpty() -> response(url)
                    step == 206 -> response(url, 206, raw.copyOf(2), "bytes 0-1/188160", "\"v1\"")
                    else -> OfflineHttps(url, step, headers = mapOf("Location" to "/parity/next.bin"))
                }
                connection.also(opened::add)
            })
            failure(Kind.NOT_AUTHORIZED) {
                service.download(candidate, token) {
                    if (opened.size == 2) token.revoke()
                    grant()
                }
            }
            assertEquals("step $step", listOf(1, 0), opened.map { it.sends })
        }
    }

    @Test fun reusedMutableConfirmationCannotChangeTrackEvidenceAtDispatch() {
        val opened = mutableListOf<OfflineHttps>()
        val service = CtdbRecoveryDownload(offlineClient(recovery = true) { response(it).also(opened::add) })
        val tracks = requireNotNull(candidate.record.trackCrcs).toMutableList()
        val confirmation = grant().let { it.copy(binding = it.binding.copy(trackCrcs = tracks)) }
        failure(Kind.NOT_AUTHORIZED) {
            service.download(candidate, access) {
                if (opened.isNotEmpty()) tracks[0] = 0
                confirmation
            }
        }
        assertEquals(0, opened.single().sends)
    }

    @Test fun redirectThenResumeSendsStrongTagOnlyToTheFinalResource() {
        val opened = mutableListOf<OfflineHttps>()
        val matrix = download { url ->
            when (opened.size) {
                0 -> OfflineHttps(url, 307, headers = mapOf("Location" to "/parity/object.bin"))
                1 -> response(url, 206, raw.copyOf(100), "bytes 0-99/188160", "\"v1\"")
                else -> response(url, 206, raw.copyOfRange(100, raw.size), "bytes 100-188159/188160", "\"v1\"")
            }.also(opened::add)
        }
        assertArrayEquals(raw, matrix.bytes)
        assertEquals(listOf("/parity/1.bin", "/parity/object.bin", "/parity/object.bin"), opened.map { it.url.path })
        assertEquals(listOf(null, null, "\"v1\""), opened.map { it.getRequestProperty("If-Range") })
    }

    @Test fun revocationBetweenSegmentsStopsBeforeOpeningAnotherConnection() {
        var calls = 0
        failure(Kind.NOT_AUTHORIZED) { download { url ->
            calls++
            response(url, 206, raw.copyOf(2), "bytes 0-1/188160", "\"v1\"").apply { onClose = access::revoke }
        } }
        assertEquals(1, calls)
    }

    @Test fun resumedResponseCannotChangeRedirectedObjectEvenWithMatchingLocatorAndEtag() {
        for (code in listOf(200, 206)) {
            var hops = 0
            failure(Kind.PROTOCOL) { download { url ->
                when (++hops) {
                    1 -> OfflineHttps(url, 302, headers = mapOf("Location" to "/parity/a.bin"))
                    2 -> response(url, 206, raw.copyOf(2), "bytes 0-1/188160", "\"v1\"")
                    3 -> OfflineHttps(url, 302, headers = mapOf("Location" to "/parity/b.bin"))
                    else -> if (code == 200) response(url, etag = "\"v1\"")
                            else response(url, 206, raw.copyOfRange(2, raw.size), "bytes 2-188159/188160", "\"v1\"")
                }
            } }
        }
    }

    @Test fun responseCannotSilentlyChangeTheBoundUrlAfterDispatch() {
        failure(Kind.PROTOCOL) { download { url ->
            response(url).apply { onSend = { changeUrl(java.net.URI("https://db.fixture.invalid/parity/wrong.bin").toURL()) } }
        } }
    }

    @Test fun journeyDeadlineDoesNotRestartAtNextRange() {
        var now = 1000L
        var calls = 0
        val service = CtdbRecoveryDownload(offlineClient(recovery = true, now = { now }) { url ->
            calls++
            if (calls == 1) response(url, 206, raw.copyOf(2), "bytes 0-1/188160", "\"v1\"").apply {
                onClose = { now += 60001L }
            } else response(url)
        })
        failure(Kind.NETWORK) { service.download(candidate, access) { grant().copy(expiresAtMillis = Long.MAX_VALUE) } }
        assertEquals(1, calls)
    }

    @Test fun previewValidatesBothGatesAndRecoveryUrlWithoutOpeningAConnection() {
        val service = CtdbRecoveryDownload(offlineClient(recovery = true) { error("preview must remain offline") })
        assertEquals(188160, service.preview(candidate, access)?.downloadBytes)
        assertEquals(candidate.binding(access.revision), service.preview(candidate, access))
        assertNull(service.preview(candidate.copy(record = record(directEvidence.replace("/parity/", "http://db.fixture.invalid/parity/"))), access))
        assertNull(service.preview(candidate.copy(allReferencesMismatched = false), access))
        assertNull(CtdbRecoveryDownload().preview(candidate, access))
        access.revoke()
        assertNull(service.preview(candidate, access))
    }

    @Test fun noNetworkWithoutBothGatesAndCurrentCandidateSpecificConfirmation() {
        val blocked = CtdbRecoveryDownload(offlineClient { error("disabled") })
        failure(Kind.NOT_AUTHORIZED) { blocked.download(candidate, access) { grant() } }
        val service = CtdbRecoveryDownload(offlineClient(recovery = true) { error("not confirmed") })
        for (confirmation in listOf(null, grant().copy(expiresAtMillis = 1000L), grant(candidate.copy(jobId = "other")),
            grant(candidate.copy(record = record(id = 2))), grant(candidate.copy(offsetFrames = 6)),
            grant(candidate.copy(format = RepairFormat.FLAC)), grant(candidate.copy(record = record(directEvidence.replace("1.bin", "2.bin")))),
            grant().copy(binding = candidate.binding(2)))) {
            failure(Kind.NOT_AUTHORIZED) { service.download(candidate, access) { confirmation } }
        }
        for (c in listOf(candidate.copy(completeAndPublishable = false), candidate.copy(allReferencesMismatched = false),
            candidate.copy(offsetFrames = null), candidate.copy(offsetFrames = 5880), candidate.copy(record = record(confidence = 1)),
            candidate.copy(record = record(extra = "")), candidate.copy(record = record(directEvidence.replace("5880", "11760"))))) {
            assertThrows(CtdbDirectException::class.java) { service.download(c, access) { grant() } }
        }
    }

    @Test fun recoveryRequiresSeparateExactHostPathPolicyAtEveryHop() {
        for (location in listOf("http://db.fixture.invalid/parity/1.bin", "//db.fixture.invalid/parity/1.bin", "https://evil.invalid/parity/1.bin",
            "https://user@db.fixture.invalid/parity/x", "https://db.fixture.invalid:444/parity/x", "https://db.fixture.invalid./parity/x",
            "/parity/../lookup2.php", "/parity/%2e%2e/x", "/parity//a", "/parity/x?y", "/parity/a#b", "/submit.php")) {
            val c = candidate.copy(record = record(directEvidence.replace("/parity/1.bin", location)))
            assertThrows(CtdbDirectException::class.java) { download(c) { error("unsafe $location") } }
            var attempts = 0
            assertThrows(CtdbDirectException::class.java) { download { attempts++; OfflineHttps(it, 302, headers = mapOf("Location" to location)) } }
            assertEquals(location, 1, attempts)
        }
    }

    @Test @Config(sdk = [21, 22, 23, 24, 25, 29, 37])
    fun legacyFullAndSingleRangeAreBoundToTheLocatorAndRecord() {
        for (code in listOf(200, 206)) {
            val sent = mutableListOf<OfflineHttps>()
            val matrix = download { url -> response(url, code, range = if (code == 206) "bytes 0-188159/188160" else null).also(sent::add) }
            assertEquals(1L, matrix.recordId)
            assertArrayEquals(raw, matrix.bytes)
            val get = sent.single()
            assertEquals("https://db.fixture.invalid/parity/1.bin", get.url.toString())
            assertEquals("identity", get.getRequestProperty("Accept-Encoding"))
            assertEquals("bytes=0-188159", get.getRequestProperty("Range"))
            assertFalse(get.doOutput || get.instanceFollowRedirects)
        }
        failure(Kind.PROTOCOL) { download { response(it, bytes = raw.copyOf().apply { this[23520]++ }) } }
    }

    @Test fun segmentsNeedStrongValidatorsAndFullReplacementNeverAppendsToPrefix() {
        for (full in listOf(false, true)) {
            val sent = mutableListOf<OfflineHttps>()
            val matrix = download { url ->
                (if (sent.isEmpty()) response(url, 206, raw.copyOf(100).apply { if (full) this[0]++ }, "bytes 0-99/188160", "\"abc\"")
                else if (full) response(url)
                else response(url, 206, raw.copyOfRange(100, raw.size), "bytes 100-188159/188160", "\"abc\"")).also(sent::add)
            }
            assertEquals(2, sent.size)
            assertEquals("bytes=100-188159", sent.last().getRequestProperty("Range"))
            assertEquals("\"abc\"", sent.last().getRequestProperty("If-Range"))
            assertArrayEquals(raw, matrix.bytes)
        }
        for (etag in listOf(null, "W/\"abc\"", "\"other\"")) {
            var count = 0
            failure(Kind.PROTOCOL) { download { url ->
                if (count++ == 0) response(url, 206, raw.copyOf(100), "bytes 0-99/188160", "\"abc\"")
                else response(url, 206, raw.copyOfRange(100, raw.size), "bytes 100-188159/188160", etag)
            } }
        }
    }

    @Test fun rejectsTruncationOverrunFalseRangeAndChangedConsent() {
        val address = java.net.URI("https://db.fixture.invalid/parity/1.bin").toURL()
        for (bad in listOf(response(address, 206), response(address, 200, range = "bytes 0-188159/188160"),
            response(address, 206, range = "bytes 1-188159/188160"), response(address, 206, range = "bytes 0-188159/188161"),
            response(address, 206, range = "bytes 0-188158/188160"), response(address, 206, raw.copyOf(5), "bytes 0-4/188160"),
            response(address, bytes = raw.copyOf(raw.size - 1), length = "188160"), response(address, bytes = raw + 1, length = "188160"),
            response(address, length = "18446744073709551616"), response(address, encoding = "gzip"))) {
            assertThrows(CtdbDirectException::class.java) { download { bad } }
        }
        var confirmed = true
        val service = CtdbRecoveryDownload(offlineClient(recovery = true) { url -> response(url).apply { onSend = { confirmed = false } } })
        failure(Kind.NOT_AUTHORIZED) { service.download(candidate, access) { if (confirmed) grant() else null } }
    }
}
