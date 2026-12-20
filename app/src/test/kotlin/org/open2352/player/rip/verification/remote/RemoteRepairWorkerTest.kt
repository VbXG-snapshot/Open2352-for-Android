// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.remote

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.RipOutputJob
import org.open2352.player.rip.secure.VerificationDiscLayout
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.bindHistoricalCheckpoint
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.net.*
import org.open2352.player.rip.verification.publication.RepairCopyPublisher
import org.open2352.player.rip.verification.publication.RepairFormat
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.CancellationException
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.zip.CRC32

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RemoteRepairWorkerTest {
    @get:Rule val temp = TemporaryFolder()
    private val origin = "https://fixture.invalid:8443"
    private val token = "t".repeat(32)
    private val tracks = listOf(VerificationTrack(1, 0, 35, true), VerificationTrack(2, 35, 80, true))
    private val toc = Ctdb.tocId(VerificationDiscLayout(tracks, 80))!!
    private val corrected = ByteArray(80 * 2352) { (it % 251).toByte() }
    private val input = corrected.clone().also { it[42 * 2352]++ }
    private val crc = CRC32().apply { update(corrected, 10 * 2352, 60 * 2352) }.value
    private val candidate = Ctdb.Entry(toc, crc, 3)
    private val metadata = "v=1;source=original;failed=0;ctdb=true;ar=false;offset=unknown;layout=1:16:0|2:16:35|170:16:80"
    private val store by lazy { VerificationJobStore(temp.root) }
    private val job by lazy { capture() }
    private val id by lazy { sha("${sha(token)}:$job") }
    private var now = 100L
    private val requests = mutableListOf<WireRequest>()
    private var reply: (WireRequest) -> WireResponse = { error("Unexpected ${it.method}") }
    private val worker by lazy {
        RemoteRepairWorker.mock(temp.root, origin, token, { now }) {
            assertEquals("Bearer $token", it.headers["Authorization"])
            requests += it
            reply(it)
        }
    }

    private fun capture(fields: String = metadata, selection: List<VerificationTrack> = tracks,
                        ready: List<VerificationTrack> = selection) = store.begin(selection).use { capture ->
        for (track in ready.reversed()) {
            capture.beginTrack(track.number)
            capture.write(input.copyOfRange(track.beginLba * 2352, track.endLbaExclusive * 2352))
            capture.published("private/path.wav", "private-device-serial")
        }
        capture.commit(fields)
    }

    private fun session(status: String, offset: Int = input.size, ownerId: String = id) = WireResponse(200,
        """{"version":1,"id":"$ownerId","status":"$status","offset":$offset,"expiresAt":10000}""".toByteArray())

    private fun result(body: ByteArray) = WireResponse(200, mapOf("Content-Type" to "application/octet-stream",
        "Content-Length" to body.size.toString(), "X-Result-SHA256" to sha(body), "Cache-Control" to "no-store"), body.inputStream())

    private fun background(block: () -> Unit) {
        val work = FutureTask { block() }
        Thread(work).start()
        work.get(30, TimeUnit.SECONDS)
    }

    @Test fun offerBindsExactJobMetadataReferenceAndCorrectedImageWithoutDispatch() = background {
        val offer = worker.prepare(job, candidate, sha(corrected), 200)
        assertEquals(origin, offer.endpoint)
        assertEquals("CTDB_REPAIR", offer.purpose)
        assertEquals(200L, offer.expiresAtMillis)
        val manifest = offer.manifest
        assertEquals(job, manifest.jobId)
        assertEquals(sha(metadata), manifest.metadataSha256)
        assertEquals(input.size.toLong(), manifest.size)
        assertEquals(sha(input), manifest.inputSha256)
        assertEquals(toc, manifest.tocId)
        assertEquals(crc, manifest.crc32)
        assertEquals(sha(corrected), manifest.resultSha256)
        fun digest(jobId: String = job, entry: Ctdb.Entry = candidate, hash: String = sha(corrected)) =
            worker.prepare(jobId, entry, hash, 200).manifest.manifestSha256
        assertEquals(manifest.manifestSha256, digest())
        assertNotEquals(manifest.manifestSha256, digest(capture()))
        assertNotEquals(manifest.manifestSha256, digest(entry = Ctdb.Entry(toc, crc xor 1, 3)))
        assertNotEquals(manifest.manifestSha256, digest(hash = sha("different")))
        assertThrows(SecurityException::class.java) { offer.confirm(false) }
        val approved = worker.prepare(job, candidate, sha(corrected), 200)
        val action = approved.confirm(true)
        assertThrows(SecurityException::class.java) { approved.confirm(true) }
        now = 200
        assertThrows(SecurityException::class.java) { action.uploadOrResume() }
        assertThrows(SecurityException::class.java) { action.status() }
        assertThrows(SecurityException::class.java) { action.cancel() }
        assertThrows(SecurityException::class.java) { action.download() }
        assertTrue(requests.isEmpty())
    }

    @Test fun retiredBindingPreventsEvenPreviouslyConfirmedFixtureProcessing() = background {
        val approved = worker.prepare(job, candidate, sha(corrected), 200).confirm(true)
        temp.root.resolve("verification-jobs/$job/checkpoint").bindHistoricalCheckpoint()
        assertThrows(IllegalArgumentException::class.java) { worker.prepare(job, candidate, sha(corrected), 200) }
        assertThrows(IllegalArgumentException::class.java) { approved.uploadOrResume() }
        assertThrows(IllegalArgumentException::class.java) { approved.download() }
        assertTrue(requests.isEmpty())
    }

    @Test fun rejectsIneligibleCaptureAndMissingOrWrongEvidenceBeforeConsent() = background {
        for (bad in listOf(capture("not-a-manifest"), capture(metadata.replace("original", "derived")),
            capture(metadata.replace("ctdb=true", "ctdb=false")), capture(metadata.replace("failed=0", "failed=1")),
            capture(metadata.replace("1:16:0", "1:24:0")), capture(metadata.replace("2:16:35", "2:32:35")),
            capture(selection = tracks.take(1)), capture(ready = tracks.take(1)))) {
            assertThrows(IllegalArgumentException::class.java) { worker.prepare(bad, candidate, sha(corrected), 200) }
        }
        for (bad in listOf(Ctdb.Entry(toc, crc, 1), Ctdb.Entry("other", crc, 3), Ctdb.Entry(toc, -1, 3))) {
            assertThrows(IllegalArgumentException::class.java) { worker.prepare(job, bad, sha(corrected), 200) }
        }
        assertThrows(IllegalArgumentException::class.java) { worker.prepare(job, candidate, "", 200) }
        assertThrows(IllegalArgumentException::class.java) { worker.prepare(job, candidate, sha(corrected), now) }
        assertThrows(IllegalArgumentException::class.java) { RemoteRepairWorker(temp.root, "http://fixture.invalid") }
        assertTrue(requests.isEmpty())
    }

    @Test fun uploadResumesAcrossTracksAndStatusDoesNotUploadOrDownload() = background {
        val offer = worker.prepare(job, candidate, sha(corrected), 200, RepairFormat.WAV)
        val action = offer.confirm(true)
        val offset = 34 * 2352 + 4
        reply = { request ->
            assertFalse(store.delete(job))
            if (request.method == "POST") {
                assertEquals("/v1/uploads", request.path)
                assertEquals(Upload(job, input.size.toLong(), sha(input), offer.manifest.manifestSha256).body,
                    request.body.decodeToString())
            } else assertEquals("/v1/uploads/$id", request.path)
            when (requests.size) {
                1, 2 -> session("UPLOADING", 0)
                3 -> { assertArrayEquals(input, request.body); throw IOException("lost acknowledgement") }
                4, 5 -> session("UPLOADING", offset)
                6 -> {
                    assertEquals(offset.toString(), request.headers["Upload-Offset"])
                    assertArrayEquals(input.copyOfRange(offset, input.size), request.body)
                    session("QUEUED")
                }
                else -> error("Unexpected upload")
            }
        }
        assertThrows(IOException::class.java) { action.uploadOrResume() }
        assertEquals(UploadStatus.QUEUED, action.uploadOrResume())
        reply = { assertEquals("/v1/uploads/$id", it.path); session("REPAIRED") }
        assertEquals(UploadStatus.REPAIRED, action.status())
        reply = {
            assertFalse(store.delete(job))
            if (it.method == "POST") session("REPAIRED") else {
                assertEquals("/v1/uploads/$id/result", it.path)
                result(corrected)
            }
        }
        val out = temp.newFolder()
        val download = action.download(publisher = RepairCopyPublisher { RipOutputJob("copy", out, out, null) })
        assertTrue(download.verified)
        assertNull(download.publication!!.failure)
        assertEquals(setOf(1, 2), download.publication.outputs.keys)
        assertThrows(SecurityException::class.java) {
            action.download(publisher = RepairCopyPublisher { error("confirmation replayed") })
        }
        assertEquals(listOf("POST", "GET", "PUT", "POST", "GET", "PUT", "GET", "POST", "GET"), requests.map { it.method })
        assertTrue(store.delete(job))
    }

    @Test fun bindingAppearingInTheResultResponseStopsPublicationBeforeAllocation() = background {
        val action = worker.prepare(job, candidate, sha(corrected), 200, RepairFormat.WAV).confirm(true)
        val dir = temp.root.resolve("verification-jobs/$job")
        val original = dir.resolve("1.pcm").readBytes()
        reply = { request ->
            if (request.method == "POST") session("REPAIRED") else {
                dir.resolve("checkpoint").bindHistoricalCheckpoint()
                result(corrected)
            }
        }
        val out = temp.newFolder()
        var allocations = 0
        val publisher = RepairCopyPublisher { allocations++; RipOutputJob("copy", out, out, null) }
        assertThrows(IllegalArgumentException::class.java) { action.download(publisher = publisher) }
        assertEquals(listOf("POST", "GET"), requests.map { it.method })
        assertEquals(0, allocations)
        assertTrue(out.list()!!.isEmpty())
        assertArrayEquals(original, dir.resolve("1.pcm").readBytes())
        assertTrue(store.delete(job))
    }

    @Test fun verifyOnlyCannotPublishAndAnUntrustedEdgeCannotOverrideThePin() = background {
        val action = worker.prepare(job, candidate, sha(corrected), 200).confirm(true)
        assertThrows(IllegalArgumentException::class.java) { action.download(publisher = RepairCopyPublisher { error("allocated") }) }
        assertTrue(requests.isEmpty())
        reply = { if (it.method == "POST") session("REPAIRED") else result(corrected.clone().also { it[0]++ }) }
        assertThrows(IOException::class.java) { action.download() }
        reply = { if (it.method == "POST") session("REPAIRED") else result(corrected) }
        val verified = action.download()
        assertTrue(verified.verified)
        assertNull(verified.publication)
        assertTrue(store.delete(job))
    }

    @Test fun statusIsBoundToOwnerAndCancelRemainsAvailableAfterLocalLoss() = background {
        val action = worker.prepare(job, candidate, sha(corrected), 200).confirm(true)
        reply = { session("QUEUED", ownerId = sha("other")) }
        assertThrows(IOException::class.java) { action.status() }
        reply = { WireResponse(200, ByteArray(10000)) }
        assertThrows(IOException::class.java) { action.status() }
        assertTrue(store.delete(job))
        reply = { assertEquals("/v1/uploads/$id", it.path); session("CANCELLED", 0) }
        assertEquals(UploadStatus.CANCELLED, action.cancel())
        assertEquals(listOf("GET", "GET", "DELETE"), requests.map { it.method })
    }

    @Test fun cancellationOrReplacedPcmCannotReachTransportAndLeasesAreReleased() = background {
        val action = worker.prepare(job, candidate, sha(corrected), 200).confirm(true)
        val gate = RipCommitGate().apply { cancel() }
        assertThrows(CancellationException::class.java) { action.uploadOrResume(gate) }
        RandomAccessFile(File(temp.root, "verification-jobs/$job/1.pcm"), "rw").use { it.write(1) }
        assertThrows(IllegalStateException::class.java) { action.uploadOrResume() }
        assertThrows(IllegalStateException::class.java) { action.download() }
        assertTrue(requests.isEmpty())
        assertTrue(store.delete(job))
    }

    @Test fun evenASelfConsistentCheckpointCannotReplaceTheConsentedMetadata() = background {
        val action = worker.prepare(job, candidate, sha(corrected), 200).confirm(true)
        val checkpoint = File(temp.root, "verification-jobs/$job/checkpoint")
        val body = checkpoint.readBytes().let { it.copyOf(it.size - 32) }
        val fields = body.toString(Charsets.ISO_8859_1).indexOf(metadata)
        metadata.replace("unknown", "changed").toByteArray().copyInto(body, fields)
        checkpoint.writeBytes(body + java.security.MessageDigest.getInstance("SHA-256").digest(body))
        store.acquire(job)!!.use { assertNotEquals(metadata, it.metadata) }
        assertThrows(IllegalStateException::class.java) { action.uploadOrResume() }
        assertThrows(IllegalStateException::class.java) { action.download() }
        assertTrue(requests.isEmpty())
        assertTrue(store.delete(job))
    }

    @Test fun expiryDuringUploadStopsBeforeSendingAnyPcm() = background {
        val offer = worker.prepare(job, candidate, sha(corrected), 200)
        val other = worker.prepare(job, candidate, sha(corrected), 200)
        val action = offer.confirm(true)
        reply = { now = 200; session("UPLOADING", 0) }
        assertThrows(SecurityException::class.java) { action.uploadOrResume() }
        assertThrows(SecurityException::class.java) { other.confirm(true) }
        assertEquals(listOf("POST"), requests.map { it.method })
        assertTrue(store.delete(job))
    }

    @Test fun aCancelledSessionCannotStartSendingAgain() = background {
        val action = worker.prepare(job, candidate, sha(corrected), 200).confirm(true)
        reply = { session("CANCELLED", 0) }
        assertEquals(UploadStatus.CANCELLED, action.cancel())
        assertThrows(SecurityException::class.java) { action.uploadOrResume() }
        assertThrows(SecurityException::class.java) { action.download() }
        assertEquals(listOf("DELETE"), requests.map { it.method })
    }

    @Test fun mainThreadBlockedAndNoProductionExchangeExists() {
        val blocked = RemoteRepairWorker(temp.root, origin)
        val expires = System.currentTimeMillis() + 60000
        assertThrows(IllegalStateException::class.java) { blocked.prepare(job, candidate, sha(corrected), expires) }
        background {
            val action = blocked.prepare(job, candidate, sha(corrected), expires).confirm(true)
            assertEquals(UploadStatus.NOT_AUTHORIZED, action.uploadOrResume())
            assertEquals(UploadStatus.NOT_AUTHORIZED, action.status())
            assertEquals(UploadStatus.NOT_AUTHORIZED, action.cancel())
            assertEquals(UploadStatus.NOT_AUTHORIZED, action.download().status)
        }
    }
}
