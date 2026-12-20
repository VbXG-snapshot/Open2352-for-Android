// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.net

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.VerificationTrack
import org.open2352.player.rip.verification.VerificationDatabase.*
import org.open2352.player.rip.verification.VerificationJobStore
import java.io.File
import java.util.concurrent.CancellationException

private const val metadata = "v=1;generation=12;ar=false;ctdb=true;offset=-2;mode=SafeLocalConsistency;" +
    "policy=AllowLocalConsistency;source=original;failed=0;layout=1:16:0|2:16:20|170:16:40"
private const val quality = "quality=1, termination=0, reads=4, recoveries=0, reason=-1;" +
    "consistency=NoObservedDiscrepancy;observed=0;corrected=0"

internal fun capture(root: File, manifest: String = metadata, lastQuality: String = quality,
                     selected: List<Int> = listOf(1, 2), published: List<Int> = selected, firstByte: Byte = 1): String {
    val tracks = selected.map { VerificationTrack(it, 20 * (it - 1), 20 * it, true) }
    return VerificationJobStore(root).begin(tracks).use { sink ->
        for (number in published) {
            sink.beginTrack(number)
            sink.write(ByteArray(20 * 2352) { number.toByte() }.also { if (number == 1) it[0] = firstByte })
            sink.published("private-$number.wav", if (number == 2) lastQuality else quality)
        }
        sink.commit(manifest)
    }
}

internal fun prepared(root: File, offset: Int = -2): Submission = checkNotNull(
    SubmissionQueue(root).prepare(capture(root, metadata.replace("offset=-2", "offset=$offset")), CTDB))

class SubmissionEvidenceTest {
    @get:Rule val folder = TemporaryFolder()
    private val root get() = folder.root
    private val queue by lazy { SubmissionQueue(root) }
    private val origin = "https://mock.invalid"
    private val client = VerificationClient.mock(origin, { error("read credential") }, { 1L }) { error("sent") }
    private fun consent(op: Submission) = Consent.confirm(op, origin, 2L)

    @Test fun boundCaptureNeverBecomesSimulatedSubmissionEvidence() {
        val id = capture(root)
        root.resolve("verification-jobs/$id/ar-binding").writeBytes(ByteArray(32))
        assertNull(queue.prepare(id, CTDB))
        assertTrue(queue.states().isEmpty())
    }

    @Test fun retiredQueueEntryCannotReuseEvenAValidCtdbKeyAndConsent() {
        val op = checkNotNull(queue.prepare(capture(root), CTDB))
        val marker = File(root, "verification-submissions/${op.key}")
        marker.parentFile!!.mkdirs()
        val text = "3\nPENDING\n${op.jobId}\nACCURATE_RIP\n${op.key}"
        marker.writeText("$text\n${sha(text)}")
        val restarted = SubmissionQueue(root)
        assertEquals(SubmissionState.UNCERTAIN, restarted.states()[op.key])
        assertNull(restarted.pending(op.key))
        assertEquals(SubmissionState.UNCERTAIN, restarted.send(op.key, client, consent(op)))
        assertEquals("$text\n${sha(text)}", marker.readText())
    }

    @Test fun actualLayoutProtocolOffsetAndAllPcmBindStableEvidenceNotPathsOrJobIds() {
        val id = capture(root, selected = listOf(2, 1))
        val op = checkNotNull(queue.prepare(id, CTDB))
        assertEquals(listOf(0, 20, 40), op.disc.toc)
        assertEquals(-2, op.offset)
        assertFalse(op.body.contains("private-"))
        assertFalse(op.body.contains(id))
        val equivalent = prepared(root)
        assertEquals(op.key, equivalent.key)
        assertThrows(SecurityException::class.java) { queue.enqueue(equivalent, client, consent(op)) }
        assertTrue(op.body.contains("\"database\":\"CTDB\""))
        assertNotEquals(op.key, prepared(root, 0).key)
        // First byte is outside the CTDB checksum window; full SHA-256 still binds it.
        assertNotEquals(op.key, checkNotNull(queue.prepare(capture(root, firstByte = 3), CTDB)).key)
        assertNotEquals(op.key, checkNotNull(queue.prepare(capture(root, lastQuality = quality.replace("reads=4", "reads=5")), CTDB)).key)
    }

    @Test fun onlyOriginalCompleteSelectedProtocolAndCanonicalManifestAreEligible() {
        for (bad in listOf("v=1" to "v=2", "original" to "derived", "original" to "repaired",
            "failed=0" to "failed=1", "generation=12" to "generation=-1", "ar=false" to "ar=true",
            "SafeLocalConsistency" to "FastReadOnly", "SafeLocalConsistency" to "ComparisonUnverified",
            "AllowLocalConsistency" to "other", "offset=-2" to "offset=unknown", "offset=-2" to "offset=+2",
            "offset=-2" to "offset=100001", "offset=-2" to "offset=-5881", "2:16:20" to "2:16:19",
            "170:16:40" to "170:16:41", "170:16:40" to "3:20:40|170:16:50", "1:16:0" to "1:0:0",
            "1:16:0" to "01:16:0", "1:16:0" to "1:+16:0")) {
            assertNull(bad.toString(), queue.prepare(capture(root, metadata.replace(bad.first, bad.second)), CTDB))
        }
        for (manifest in listOf("original", "$metadata;source=original", "$metadata;parent=job", metadata.replace("generation=12;", ""))) {
            assertNull(queue.prepare(capture(root, manifest), CTDB))
        }
        assertNull(queue.prepare(capture(root, metadata.replace("ctdb=true", "ctdb=false")), CTDB))
        assertNull(queue.prepare(capture(root, selected = listOf(1)), CTDB))
        assertNull(queue.prepare(capture(root, published = listOf(1)), CTDB))
        assertNull(queue.prepare("missing", CTDB))
    }

    @Test fun everyTrackNeedsStrictSecureConsistentEvidence() {
        for (bad in listOf("secure", "quality=1", "$quality;corrected=0", quality.replace("quality=1", "quality=5"),
            quality.replace("quality=1", "quality=0"), quality.replace("reads=4", "reads=1"),
            quality.replace("reads=4", "reads=999999999999"), quality.replace("reason=-1", "reason=1"),
            quality.replace("termination=0", "termination=1"), quality.replace("observed=0", "observed=1"),
            quality.replace("NoObservedDiscrepancy", "Unresolved"), quality.replace("corrected=0", "corrected=1"))) {
            assertNull(bad, queue.prepare(capture(root, lastQuality = bad), CTDB))
        }
    }

    @Test fun sameLengthPcmCorruptionFailsBeforeEnqueueAndBeforeRestoredDispatch() {
        fun corrupt(id: String) {
            val pcm = root.resolve("verification-jobs/$id/2.pcm")
            pcm.writeBytes(pcm.readBytes().also { it[it.lastIndex] = 0 })
        }
        val first = prepared(root)
        corrupt(first.jobId)
        assertNull(queue.prepare(first.jobId, CTDB))
        assertEquals(SubmissionState.NOT_AUTHORIZED, queue.enqueue(first, client, consent(first)))
        assertTrue(queue.states().isEmpty())
        val second = prepared(root)
        assertEquals(SubmissionState.PENDING, queue.enqueue(second, client, consent(second)))
        corrupt(second.jobId)
        val restored = SubmissionQueue(root)
        assertNull(restored.pending(second.key))
        assertEquals(SubmissionState.NOT_AUTHORIZED, restored.send(second.key, client, consent(second)))
        assertNull(restored.receipt(second.key))
        assertEquals(SubmissionState.CANCELLED, restored.cancel(second.key))
    }

    @Test fun restoredCheckpointCannotSubstituteAnotherValidCapture() {
        val op = prepared(root)
        queue.enqueue(op, client, consent(op))
        val path = root.resolve("verification-submissions/${op.key}")
        val other = capture(root, firstByte = 42)
        val changed = path.readText().substringBeforeLast('\n').replace(op.jobId, other)
        path.writeText("$changed\n${sha(changed)}")
        assertNull(queue.pending(op.key))
        assertEquals(SubmissionState.NOT_AUTHORIZED, queue.send(op.key, client, consent(op)))
    }

    @Test fun ctdbDenialIsOfflineAndPinnedUntilDispatchCompletes() {
        val job = capture(root)
        val op = checkNotNull(queue.prepare(job, CTDB))
        val token = "m".repeat(32)
        val id = sha("${sha(token)}:CTDB:${op.key}")
        val mock = VerificationClient.mock(origin, token, { 1L }) {
            assertFalse(VerificationJobStore(root).delete(job))
            assertEquals(op.body, it.body.decodeToString())
            WireResponse(200, """{"version":1,"status":"NOT_AUTHORIZED","requestId":"$id"}""".toByteArray())
        }
        queue.enqueue(op, mock, consent(op))
        assertEquals(SubmissionState.NOT_AUTHORIZED, queue.send(op.key, mock, consent(op)))
        assertTrue(VerificationJobStore(root).delete(job))
        val receipt = checkNotNull(SubmissionQueue(root).receipt(op.key))
        assertEquals(id, receipt.requestId)
        assertEquals(SubmissionState.NOT_AUTHORIZED, receipt.status)
        assertEquals(SubmissionReceiptSource.OFFLINE, receipt.source)
    }

    @Test fun deletedCaptureOrCancelledValidationNeverUsesCredentials() {
        val op = prepared(root)
        var checks = 0
        assertThrows(CancellationException::class.java) { queue.prepare(op.jobId, CTDB) { ++checks > 2 } }
        queue.enqueue(op, client, consent(op))
        assertTrue(VerificationJobStore(root).delete(op.jobId))
        assertEquals(SubmissionState.NOT_AUTHORIZED, queue.send(op.key, client, consent(op)))
    }
}
