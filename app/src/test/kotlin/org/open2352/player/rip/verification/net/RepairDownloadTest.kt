// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.net

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.RipCommitGate
import org.open2352.player.rip.RipOutputJob
import org.open2352.player.rip.secure.*
import org.open2352.player.rip.verification.ctdb.Ctdb
import org.open2352.player.rip.verification.publication.*
import java.io.*
import java.util.concurrent.CancellationException
import java.util.zip.CRC32

class RepairDownloadTest {
    @get:Rule val folder = TemporaryFolder()
    private val origin = "https://fixture.invalid"
    private val token = "t".repeat(32)
    @get:Rule val captures = TemporaryFolder()
    private val job by lazy {
        val store = org.open2352.player.rip.verification.VerificationJobStore(captures.root)
        val jobId = store.begin(layout.tracks).use { sink ->
            for (track in layout.tracks) {
                sink.beginTrack(track.number)
                sink.write(pcm.copyOfRange(track.beginLba * 2352, track.endLbaExclusive * 2352))
                sink.published("original-${track.number}.wav", "local")
            }
            sink.commit("v=1;source=original;failed=0;ctdb=true;ar=false;layout=1:16:0|2:16:35|170:16:80")
        }
        checkNotNull(store.acquire(jobId))
    }
    @org.junit.After fun releaseCapture() { job.close() }
    private val id by lazy { sha("${sha(token)}:${job.jobId}") }
    private val pcm = ByteArray(80 * 2352) { (it * 7).toByte() }
    private val layout = VerificationDiscLayout(listOf(VerificationTrack(1, 0, 35, true), VerificationTrack(2, 35, 80, true)), 80)
    private val crc = CRC32().apply { update(pcm, 10 * 2352, 60 * 2352) }.value
    private val manifest = sha("local manifest")
    private val upload by lazy { Upload(job.jobId, pcm.size.toLong(), sha(pcm), manifest) }
    private val consent by lazy { Consent.confirm(upload, origin, 600000) }
    private val gate = RipCommitGate()
    private var now = 100L
    private var status = "READY"
    private var requests = 0
    private var allocations = 0
    private val headers = mapOf("Content-Type" to "application/octet-stream", "Content-Length" to pcm.size.toString(),
        "X-Result-SHA256" to sha(pcm), "Cache-Control" to "no-store")
    private fun expected(hash: String = sha(pcm), checksum: Long = crc, binding: String = manifest) =
        ExpectedRepair(layout, Ctdb.Entry(Ctdb.tocId(layout)!!, checksum, 3), binding, hash)
    private fun client(response: () -> WireResponse) = VerificationClient.mock(origin, token, { now }) {
        requests++
        assertEquals("Bearer $token", it.headers["Authorization"])
        if (it.method == "POST") {
            assertEquals("/v1/uploads", it.path)
            assertEquals(upload.body, it.body.decodeToString())
            WireResponse(200, """{"version":1,"id":"$id","status":"$status","offset":${pcm.size},"expiresAt":500000}""".toByteArray())
        } else {
            assertEquals("GET", it.method)
            assertEquals("/v1/uploads/$id/result", it.path)
            assertEquals("application/octet-stream", it.headers["Accept"])
            response()
        }
    }
    private fun publish() = RepairPublication(RepairCopyPublisher {
        allocations++
        RipOutputJob("copy", folder.newFolder("stage"), folder.newFolder("published"), null)
    }, setOf(1, 2), true, RepairFormat.WAV, job)

    @Test fun authenticatesSplitsVerifiesThenPublishesAndCleansPrivateFiles() {
        val scratch = folder.newFolder("private")
        val result = client { WireResponse(200, headers, pcm.inputStream()) }
            .downloadResult(upload, consent, expected(), scratch, gate, publish())
        assertEquals(2, requests)
        assertTrue(result.verified)
        assertNull(result.publication!!.failure)
        assertEquals(setOf(1, 2), result.publication.outputs.keys)
        assertTrue(scratch.list()!!.isEmpty())
    }

    @Test fun verifyOnlyDoesNotAllocate() {
        val result = client { WireResponse(200, headers, pcm.inputStream()) }
            .downloadResult(upload, consent, expected(), folder.root, gate)
        assertTrue(result.verified)
        assertNull(result.publication)
        assertTrue(folder.root.list()!!.isEmpty())
    }

    @Test fun rejectsBadMetadataBodyAndIndependentEvidenceBeforeAllocation() {
        fun reject(meta: Map<String,String> = headers, body: ByteArray = pcm, evidence: ExpectedRepair = expected(), code: Int = 200) {
            assertThrows(IOException::class.java) {
                client { WireResponse(code, meta, body.inputStream()) }
                    .downloadResult(upload, consent, evidence, folder.root, gate, publish())
            }
            assertEquals(0, allocations)
            assertTrue(folder.root.list()!!.isEmpty())
        }
        reject(code = 302)
        reject(headers + ("Content-Type" to "audio/wav"))
        reject(headers + ("Content-Length" to "4"))
        reject(headers - "X-Result-SHA256")
        reject(body = pcm.copyOf(pcm.size - 1))
        reject(body = pcm + 1.toByte())
        val changed = pcm.clone().also { it[0]++ } // CTDB excludes this edge.
        reject(body = changed)
        reject(headers + ("X-Result-SHA256" to sha(changed)), changed)
        reject(evidence = expected(checksum = crc xor 1))
    }

    @Test fun checksClosedPrivateFilesEvenAtEdgesOutsideCtdbWindow() {
        status = "REPAIRED"
        val input = object : ByteArrayInputStream(pcm) {
            override fun close() {
                val dir = folder.root.listFiles()!!.single()
                RandomAccessFile(File(dir, "1.pcm"), "rw").use { it.write(1) }
            }
        }
        assertThrows(IOException::class.java) {
            client { WireResponse(200, headers, input) }.downloadResult(upload, consent, expected(), folder.root, gate, publish())
        }
        assertTrue(folder.root.list()!!.isEmpty())
        assertEquals(0, allocations)
    }

    @Test fun cancellationAndExpiryDuringReadCloseStreamAndRemovePartials() {
        for (cancel in listOf(false, true)) {
            now = 100
            var closed = false
            val input = object : ByteArrayInputStream(pcm) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    assertTrue(len <= 65536)
                    if (cancel) gate.cancel() else now = 500000
                    return super.read(b, off, len)
                }
                override fun close() { closed = true }
            }
            assertThrows(if (cancel) CancellationException::class.java else IOException::class.java) {
                client { WireResponse(200, headers, input) }.downloadResult(upload, consent, expected(), folder.root, gate, publish())
            }
            assertTrue(closed)
            assertTrue(folder.root.list()!!.isEmpty())
            assertEquals(0, allocations)
        }
    }

    @Test fun noDispatchWithoutMatchingManifestOrConsentAndNoProductionCredentials() {
        val blocked = VerificationClient.https(origin) { error("credentials") }
        assertEquals(UploadStatus.NOT_AUTHORIZED, blocked.downloadResult(upload, Consent.confirm(upload, origin, Long.MAX_VALUE),
            expected(), folder.root, gate).status)
        val mock = client { error("unexpected") }
        assertThrows(SecurityException::class.java) { mock.downloadResult(upload, null, expected(), folder.root, gate) }
        assertThrows(IllegalArgumentException::class.java) {
            mock.downloadResult(upload, consent, expected(binding = sha("other")), folder.root, gate)
        }
        assertEquals(0, requests)
        status = "QUEUED"
        assertFalse(mock.downloadResult(upload, consent, expected(), folder.root, gate).verified)
        assertEquals(1, requests)
    }
}
