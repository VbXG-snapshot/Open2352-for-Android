// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.net

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.*
import org.open2352.player.rip.verification.VerificationDatabase.*
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.CancellationException

class VerificationClientTest {
    @get:Rule val folder = TemporaryFolder()
    private val origin = "https://mock.invalid"
    private val token = "a".repeat(32)
    private val layout = VerificationDiscLayout(List(3) { VerificationTrack(it+1, it*300, (it+1)*300, true) }, 900)
    private val lookup = Lookup("job", CTDB, layout)
    private val bytes = "abcdefgh".toByteArray()
    private fun hash(data: ByteArray) = MessageDigest.getInstance("SHA-256").digest(data).joinToString("") { "%02x".format(it) }
    private fun hash(text: String) = hash(text.toByteArray())
    private val upload = Upload("job", 8, hash(bytes), hash("manifest"))
    private val submission by lazy { prepared(folder.root) }
    private val id = hash(hash(token) + ":job")
    private var now = 100L
    private fun mock(exchange: (WireRequest) -> String) = VerificationClient.mock(origin, token, { now }) {
        assertEquals("Bearer $token", it.headers["Authorization"])
        WireResponse(200, exchange(it).toByteArray())
    }
    private fun consent(job: Operation) = Consent.confirm(job, origin, 200)
    private fun session(status: String, offset: Long, sessionId: String = id) =
        """{"version":1,"id":"$sessionId","status":"$status","offset":$offset,"expiresAt":500}"""

    @Test fun retiredAndUnknownDatabaseCannotConstructRequestsOrBeAcceptedAsCtdb() {
        val op = Lookup("job", CTDB, layout)
        for (name in listOf("ACCURATE_RIP", "UNKNOWN", "ctdb")) {
            assertThrows(IllegalArgumentException::class.java) {
                Lookup("job", org.open2352.player.rip.verification.VerificationDatabase.valueOf(name), layout)
            }
            assertThrows(LookupProtocolException::class.java) {
                mock { """{"version":1,"database":"$name","status":"NO_REFERENCE","records":[]}""" }
                    .lookup(op, consent(op))
            }
        }
    }

    @Test fun productionNeverRequestsTokenOrPcm() {
        val client = VerificationClient.https(origin) { error("credential read") }
        fun confirmed(job: Operation) = Consent.confirm(job, origin, System.currentTimeMillis()+60000)
        assertEquals(LookupStatus.NOT_AUTHORIZED, client.lookup(lookup, confirmed(lookup)).status)
        assertEquals(UploadStatus.NOT_AUTHORIZED, client.upload(upload, confirmed(upload), { error("PCM read") }))
        assertEquals(UploadStatus.NOT_AUTHORIZED, client.cancel(upload, confirmed(upload)))
        val queue = SubmissionQueue(folder.root)
        assertEquals(SubmissionState.NOT_AUTHORIZED, queue.enqueue(submission, client, confirmed(submission)))
        assertTrue(queue.states().isEmpty())
        queue.enqueue(submission, mock { error("unexpected") }, consent(submission))
        assertEquals(SubmissionState.NOT_AUTHORIZED, queue.send(submission.key, client, confirmed(submission)))
        assertEquals(SubmissionState.PENDING, queue.states()[submission.key])
    }

    @Test fun consentBindsJobPurposeDigestOriginAndExpiry() {
        val client = mock { error("unexpected request") }
        for (bad in listOf(consent(lookup), consent(Upload("other", 8, hash(bytes), hash("manifest"))),
            consent(Upload("job", 8, hash(bytes), hash("changed"))), Consent.confirm(upload, "https://other.invalid", 200), null)) {
            assertThrows(SecurityException::class.java) { client.upload(upload, bad, { error("opened") }) }
        }
        now = 200
        assertThrows(SecurityException::class.java) { client.lookup(lookup, consent(lookup)) }
        for (bad in listOf("http://mock.invalid", "$origin/x", "https://user@mock.invalid", "$origin?x", "$origin#x")) {
            assertThrows(IllegalArgumentException::class.java) { VerificationClient.https(bad) { token } }
        }
    }

    @Test fun lookupUsesCanonicalDiscAndValidatesReferences() {
        val response = """{"version":1,"database":"CTDB","status":"OK","records":[{"track":0,"checksum":"f1234567","version":1,"confidence":3,"offset":-4}]}"""
        val client = mock {
            assertEquals("/v1/lookup", it.path)
            val expectedId = org.open2352.player.rip.verification.ctdb.Ctdb.tocId(layout)
            assertEquals("""{"version":1,"database":"CTDB","discId":"$expectedId","toc":[0, 300, 600, 900]}""", it.body.decodeToString())
            response
        }
        val record = client.lookup(lookup, consent(lookup)).records.single()
        assertEquals(-4, record.offset)
        assertEquals(0xf1234567L, record.checksum)
        for (bad in listOf(response.replace("CTDB", "OTHER"), response.replace("track\":0", "track\":1"),
            response.replace("version\":1,\"confidence", "version\":2,\"confidence"),
            response + "x", "x".repeat(131073), response.replace("OK", "NOT_AUTHORIZED"))) {
            assertThrows(IOException::class.java) { mock { bad }.lookup(lookup, consent(lookup)) }
        }
    }

    @Test fun resumeReassertsManifestAndAuthenticatesSessionThenSendsOnlySuffix() {
        val methods = mutableListOf<String>()
        val client = mock {
            methods += it.method
            if (it.method != "POST") assertEquals("/v1/uploads/$id", it.path)
            when (it.method) {
                "POST" -> { assertTrue(it.body.decodeToString().contains(hash(bytes))); session("UPLOADING", 4) }
                "GET" -> session("UPLOADING", 4)
                "PUT" -> {
                    assertEquals("4", it.headers["Upload-Offset"])
                    assertEquals(hash("efgh"), it.headers["X-Chunk-SHA256"])
                    assertEquals("efgh", it.body.decodeToString())
                    session("QUEUED", 8)
                }
                "DELETE" -> session("CANCELLED", 8)
                else -> error("unexpected")
            }
        }
        assertEquals(UploadStatus.QUEUED, client.upload(upload, consent(upload), { bytes.inputStream() }))
        assertEquals(UploadStatus.CANCELLED, client.cancel(upload, consent(upload)))
        assertEquals(listOf("POST", "GET", "PUT", "DELETE"), methods)
    }

    @Test fun expiryBetweenChunksStopsTransmission() {
        val pcm = ByteArray(1048580)
        val op = Upload("job", pcm.size.toLong(), hash(pcm), hash("manifest"))
        var puts = 0
        val client = mock {
            if (it.method == "PUT") {
                puts++
                assertEquals(1048576, it.body.size)
                now = 200
                session("UPLOADING", 1048576)
            } else session("UPLOADING", 0)
        }
        assertThrows(SecurityException::class.java) { client.upload(op, consent(op), { pcm.inputStream() }) }
        assertEquals(1, puts)
    }

    @Test fun ctdbNoReferenceAndHttpFailureAreDistinct() {
        val disc = Lookup("job", CTDB, VerificationDiscLayout(listOf(
            VerificationTrack(1, 0, 300, true), VerificationTrack(2, 300, 601, true)), 601))
        val client = mock {
            assertTrue(it.body.decodeToString().contains("j6moIJ7BQ.UbkFim8VxSJQR3110-"))
            """{"version":1,"database":"CTDB","status":"NO_REFERENCE","records":[]}"""
        }
        assertEquals(LookupStatus.NO_REFERENCE, client.lookup(disc, consent(disc)).status)
        val failed = VerificationClient.mock(origin, token, { now }) { WireResponse(302, byteArrayOf()) }
        assertThrows(IOException::class.java) { failed.lookup(disc, consent(disc)) }
    }

    @Test fun completedWorkerStatusesRequireFullUpload() {
        for (status in listOf("READY", "REPAIRED", "REJECTED", "UNCHANGED")) {
            assertEquals(status, Replies.session(session(status, 8), id, 8, now).status.name)
            assertThrows(IOException::class.java) { Replies.session(session(status, 4), id, 8, now) }
        }
    }

    @Test fun badDigestWrongSessionAndChangedPcmNeverSendBytes() {
        val client = mock { check(it.method != "PUT"); session("UPLOADING", 0) }
        assertThrows(IOException::class.java) { client.upload(upload, consent(upload), { ByteArray(8).inputStream() }) }
        var reads = 0
        assertThrows(IOException::class.java) { client.upload(upload, consent(upload), {
            if (reads++ == 0) bytes.inputStream() else ByteArray(8).inputStream()
        }) }
        for (bad in listOf(session("UPLOADING", 0, hash("wrong")), session("UPLOADING", 9), session("UNVERIFIED", 8))) {
            assertThrows(IOException::class.java) { mock { bad }.upload(upload, consent(upload), { bytes.inputStream() }) }
        }
        assertThrows(CancellationException::class.java) { client.upload(upload, consent(upload), { bytes.inputStream() }, { true }) }
    }

    @Test fun uncertaintyIsDurableBeforeExchangeAndNeverAutoRetried() {
        val queue = SubmissionQueue(folder.root)
        val key = submission.key
        assertEquals(SubmissionState.PENDING, queue.enqueue(submission, mock { error("unexpected") }, consent(submission)))
        val client = mock {
            assertEquals("/v1/submissions", it.path)
            assertTrue(it.body.decodeToString().contains(key))
            assertEquals(SubmissionState.UNCERTAIN, SubmissionQueue(folder.root).states()[key])
            throw IOException("lost reply")
        }
        assertEquals(SubmissionState.UNCERTAIN, queue.send(key, client, consent(submission)))
        val restored = SubmissionQueue(folder.root)
        assertTrue(folder.root.resolve("verification-submissions/$key").delete())
        assertEquals(SubmissionState.UNCERTAIN, restored.states()[key])
        assertEquals(SubmissionState.UNCERTAIN, restored.enqueue(submission, mock { error("unexpected") }, consent(submission)))
        assertEquals(SubmissionState.UNCERTAIN, restored.send(key, mock { error("retry") }, consent(submission)))
        assertNull(restored.prepare("job", CTDB))
    }

    @Test fun pendingRestoresRequiresConsentAndAcceptsOnlyServerDenial() {
        SubmissionQueue(folder.root).enqueue(submission, mock { error("unexpected") }, consent(submission))
        val queue = SubmissionQueue(folder.root)
        val key = submission.key
        val client = mock {
            val requestId = hash(hash(token) + ":CTDB:" + key)
            """{"version":1,"status":"NOT_AUTHORIZED","requestId":"$requestId"}"""
        }
        assertThrows(SecurityException::class.java) { queue.send(key, client, consent(upload)) }
        assertEquals(SubmissionState.PENDING, queue.states()[key])
        assertEquals(SubmissionState.NOT_AUTHORIZED, queue.send(key, client, consent(submission)))
        val restored = SubmissionQueue(folder.root)
        assertEquals(SubmissionState.NOT_AUTHORIZED, restored.states()[key])
        assertEquals(hash(hash(token) + ":CTDB:" + key), restored.receipt(key)?.requestId)
        assertEquals(SubmissionState.NOT_AUTHORIZED, restored.send(key, mock { error("duplicate") }, consent(submission)))
    }

    @Test fun enqueueAndDispatchBothRequireLiveConsentAndRespectCancellation() {
        val queue = SubmissionQueue(folder.root)
        val client = mock { error("unexpected") }
        for (bad in listOf(null, consent(lookup), Consent.confirm(submission, origin, now),
            Consent.confirm(submission, "https://other.invalid", 200))) {
            assertThrows(SecurityException::class.java) { queue.enqueue(submission, client, bad) }
        }
        assertThrows(CancellationException::class.java) { queue.enqueue(submission, client, consent(submission)) { true } }
        assertTrue(queue.states().isEmpty())
        queue.enqueue(submission, client, consent(submission))
        assertThrows(CancellationException::class.java) { queue.send(submission.key, client, consent(submission)) { true } }
        now = 200
        assertThrows(SecurityException::class.java) { queue.send(submission.key, client, consent(submission)) }
        assertNotNull(queue.pending(submission.key))
        assertEquals(SubmissionState.CANCELLED, queue.cancel(submission.key))
        assertEquals(SubmissionState.CANCELLED, SubmissionQueue(folder.root).send(submission.key, client, null))
    }

    @Test fun quotaCountsDistinctEvidenceAcrossJobsAndRestarts() {
        val queue = SubmissionQueue(folder.root, capacity = 1)
        val client = mock { error("unexpected") }
        queue.enqueue(submission, client, consent(submission))
        val other = prepared(folder.root)
        val restored = SubmissionQueue(folder.root, capacity = 1)
        assertEquals(SubmissionState.PENDING, restored.enqueue(other, client, consent(other)))
        assertEquals(submission.jobId, restored.pending(other.key)?.jobId)
        val different = prepared(folder.root, 0)
        assertThrows(IOException::class.java) { restored.enqueue(different, client, consent(different)) }
    }

    @Test fun retryOnlyCredentialIoBeforeDispatchAndStopAtThreeAttempts() {
        val queue = SubmissionQueue(folder.root)
        var reads = 0
        var exchanges = 0
        val client = VerificationClient.mock(origin, { reads++; throw IOException() }, { now }) { error("unexpected") }
        queue.enqueue(submission, client, consent(submission))
        assertThrows(IOException::class.java) { queue.send(submission.key, client, consent(submission)) }
        assertEquals(3, reads)
        assertNotNull(queue.pending(submission.key))
        val recovered = VerificationClient.mock(origin, { if (++reads == 4) throw IOException() else token }, { now }) {
            exchanges++
            WireResponse(503, byteArrayOf())
        }
        assertEquals(SubmissionState.UNCERTAIN, queue.send(submission.key, recovered, consent(submission)))
        assertEquals(5, reads)
        assertEquals(1, exchanges)
        assertNull(queue.receipt(submission.key))
        assertEquals(SubmissionState.UNCERTAIN, queue.cancel(submission.key))
    }

    @Test fun unrecognizedOrMismatchedReceiptNeverReplays() {
        for (reply in listOf("UNKNOWN", "NOT_AUTHORIZED")) {
            val dir = folder.newFolder()
            val queue = SubmissionQueue(dir)
            val submission = prepared(dir)
            val client = mock { """{"version":1,"status":"$reply","requestId":"${hash("wrong")}"}""" }
            queue.enqueue(submission, client, consent(submission))
            assertEquals(SubmissionState.UNCERTAIN, queue.send(submission.key, client, consent(submission)))
            assertNull(SubmissionQueue(dir).pending(submission.key))
        }
    }

    @Test fun legacyPendingWithoutCaptureProofCannotBeRestoredOrSent() {
        val payload = hash(bytes)
        val key = hash("${lookup.body}:$payload:-2")
        val checkpoint = "1\nPENDING\njob\nACCURATE_RIP\n0,300,600,900\n-2\n$payload"
        folder.newFolder("verification-submissions").resolve(key).writeText("$checkpoint\n${hash(checkpoint)}")
        val queue = SubmissionQueue(folder.root)
        assertNull(queue.pending(key))
        assertEquals(SubmissionState.UNCERTAIN, queue.send(key, mock { error("unproven request") }, null))
    }

    @Test fun unknownCheckpointCannotReplayOrBlockOtherJobs() {
        val queue = SubmissionQueue(folder.root)
        val client = mock { error("unexpected") }
        val other = prepared(folder.root, 1)
        queue.enqueue(submission, client, consent(submission))
        queue.enqueue(other, client, consent(other))
        val file = folder.root.resolve("verification-submissions/${submission.key}")
        val future = file.readText().substringBeforeLast('\n').replace("PENDING", "FUTURE")
        file.writeText("$future\n${hash(future)}")
        val restored = SubmissionQueue(folder.root)
        assertEquals(SubmissionState.UNCERTAIN, restored.states()[submission.key])
        assertNotNull(restored.pending(other.key))
        folder.root.resolve("verification-submissions/${other.key}.FUTURE").writeText("unknown")
        assertNull(restored.pending(other.key))
        assertNull(restored.pending(submission.key))
        assertEquals(SubmissionState.UNCERTAIN, restored.send(submission.key, client, consent(submission)))
    }

    @Test fun lookupFailuresAreDistinctFromWireStatuses() {
        assertThrows(LookupTransportException::class.java) { mock { throw IOException() }.lookup(lookup, consent(lookup)) }
        val unavailable = VerificationClient.mock(origin, token, { now }) { WireResponse(503, byteArrayOf()) }
        assertEquals(503, assertThrows(LookupTransportException::class.java) {
            unavailable.lookup(lookup, consent(lookup))
        }.httpCode)
        assertThrows(LookupProtocolException::class.java) {
            mock { """{"version":1,"database":"CTDB","status":"NETWORK_ERROR","records":[]}""" }
                .lookup(lookup, consent(lookup))
        }
    }
}
