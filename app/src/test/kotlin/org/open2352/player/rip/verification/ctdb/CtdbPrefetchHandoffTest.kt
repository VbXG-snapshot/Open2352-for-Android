// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.secure.CompletedPcmAccess
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.ctdb.CtdbVerdict.Status
import org.open2352.player.scsi.Toc

class CtdbPrefetchHandoffTest {
    @get:Rule val temp = TemporaryFolder()
    private val inline = Executor { it.run() }
    private val raw = "1:16:0|2:16:300|170:16:601"
    private val toc = Toc.parse(byteArrayOf(0,26,1,2,0,16,1,0,0,0,0,0,0,16,2,0,0,0,1,44,0,16,-86,0,0,0,2,89))
    private val pcm = java.util.Random(2352).let { rng -> directDisc.tracks.associate { track ->
        track.number to ByteArray((track.endLbaExclusive - track.beginLba) * 2352).also(rng::nextBytes)
    } }
    private val crc = Ctdb.checksum(directDisc, pcm.mapValues { (_, bytes) -> CompletedPcmAccess { bytes.inputStream() } },
        6) { false }!!.hexCrc()
    private var xml = directXml(directRecord(17)).replace("e4271471", crc)
    private var now = 1_000L
    private var sends = 0
    private val client = offlineClient(cacheMillis = 0, now = { now }) { url ->
        OfflineHttps(url, if (sends == 0) 200 else 404, bytes = xml.toByteArray()).also { it.onSend = { sends++ } }
    }
    private var handoffMillis = 60_000L
    private var network = inline
    private val repository by lazy { CtdbLookupRepository(client, network, handoffMillis = handoffMillis) }
    private val owner by lazy { CtdbDirectConsent({ temp.root }, true, true, repository, inline, { true }) }
    private val draft = fixtureChoice(CtdbLocalChoices(true, true))
    private val grant by lazy { owner.commit(draft)!! }
    private val events by lazy { CtdbPrefetch(owner) {} }
    private val store get() = VerificationJobStore(temp.root)
    private val workflow by lazy { CtdbDirectWorkflow(owner) }

    private fun prefetch(generation: Long? = 7): CtdbCaptureHandoff {
        val choice = grant
        events.media(toc, generation)
        assertEquals(1, sends)
        assertFalse(File(temp.root, "verification-jobs").exists())
        return events.capture(choice)!!
    }

    private fun capture(handoff: CtdbCaptureHandoff, generation: Long = 7, layout: String = raw) =
        store.begin(directDisc.tracks).use { capture ->
            for ((track, bytes) in pcm) {
                capture.beginTrack(track)
                capture.write(bytes)
                capture.published("original.wav", "original")
            }
            handoff.bind(capture, layout)
            capture.commit("v=1;generation=$generation;ar=false;ctdb=true;offset=unknown;mode=SafeLocalConsistency;" +
                "policy=AllowLocalConsistency;source=original;failed=0;layout=$layout")
        }

    private fun verify(id: String): CtdbVerdict? {
        store.acquire(id)!!.use { workflow.report(it) { false } }
        return workflow.read(id)
    }

    @Test fun approvedMirrorHandoffIsOneShotEvenWhenAnotherCaptureUsesTheSameToc() {
        val mirror = mirrorOwner(temp.root, handoffMillis = 60_000) { url ->
            assertEquals(mirrorUrl, url.toString())
            val version = if (++sends == 1) "first" else "later"
            OfflineHttps(url, bytes = xml.toByteArray(), headers = mirrorHeaders +
                ("X-Open2352-Snapshot" to version) + ("Cache-Control" to "no-store"))
        }
        val choice = mirror.commit(mirrorDraft())!!
        val media = CtdbPrefetch(mirror) {}
        media.media(toc, 7)
        val handoff = media.capture(choice)!!
        val a = capture(handoff)
        val b = capture(handoff)
        media.media(null, null)
        val compare = CtdbDirectWorkflow(mirror)
        fun read(job: String) = store.acquire(job)!!.use { compare.report(it) { false } }
        assertTrue(read(a).contains("数据版本 first"))
        assertEquals(1, sends)
        assertTrue(read(b).contains("数据版本 later"))
        assertEquals(2, sends)
    }

    @Test fun completedUncachedPrefetchFeedsTheBoundCaptureAfterUiDetach() {
        val pending = prefetch()
        events.media(null, null)
        val id = capture(pending)
        val dir = File(temp.root, "verification-jobs/$id")
        assertEquals(setOf("1.pcm", "2.pcm", "checkpoint", "ctdb-direct"), dir.list()!!.toSet())
        assertFalse(File(dir, "ctdb-direct").readText().contains(crc))
        val result = verify(id)!!
        assertEquals("Only the prefetch should send", 1, sends)
        assertEquals(Status.MATCHED, result.status)
        assertEquals(17L, result.records.single().reference.recordId)
        assertEquals(6, result.records.single().matchOffset)
        failure(CtdbDirectException.Kind.PROTOCOL) { repository.lookup(directDisc, owner.access()!!) }
        assertEquals(2, sends)
    }

    @Test fun anotherJobOnTheSameMediaCannotStealTheFirstCapturesResult() {
        val handoff = prefetch()
        val first = capture(handoff)
        val second = capture(events.capture(grant)!!)
        assertEquals(Status.FAILED, verify(second)!!.status)
        assertEquals(Status.MATCHED, verify(first)!!.status)
        assertEquals(2, sends)
    }

    @Test fun emptyResultIsEvidenceOfNotListedButNeverAMatch() {
        xml = directXml()
        val result = verify(capture(prefetch()))!!
        assertEquals(Status.NOT_LISTED, result.status)
        assertEquals(1, sends)
    }

    @Test fun generationMismatchCannotUseTheResultEvenForIdenticalLayout() {
        val job = capture(prefetch(), generation = 8)
        assertEquals(Status.FAILED, verify(job)!!.status)
        assertEquals(2, sends)
    }

    @Test fun changedDescriptorDoesNotEvenBindDirectPermission() {
        val job = capture(prefetch(), layout = raw.replace("1:16", "1:17"))
        assertNull(verify(job))
        assertEquals(1, sends)
    }

    @Test fun regrantDoesNotRecoverBoundEvidenceOrAuthorizeTheOldJob() {
        val job = capture(prefetch())
        owner.commit(null)
        owner.commit(draft)
        assertNull(verify(job))
        assertEquals(1, sends)
    }

    @Test fun noServicePermissionMeansStatusOnlyEvenWhileFresh() {
        handoffMillis = 0
        assertEquals(Status.FAILED, verify(capture(prefetch()))!!.status)
        assertEquals(2, sends)
    }

    @Test fun missingGenerationCannotSupplyEvidenceToAGuessedSession() {
        assertEquals(Status.FAILED, verify(capture(prefetch(null)))!!.status)
        assertEquals(2, sends)
    }

    @Test fun consumedReceiptIsNotReplayedToTheSameJobAfterInterruptedReporting() {
        val id = capture(prefetch())
        store.acquire(id)!!.use { lease ->
            var response: CtdbDirectLookup? = null
            repository.prefetch(directDisc, owner.accessFor(lease)!!, lease = lease) { response = it.getOrThrow() }
            assertEquals(17L, response!!.entries.single().recordId)
        }
        assertEquals(1, sends)
        assertEquals(Status.FAILED, verify(id)!!.status)
        assertEquals(2, sends)
    }

    @Test fun responseArrivingAfterBindingCanStillReachItsOnlyJob() {
        val queue = mutableListOf<Runnable>()
        network = Executor { if (sends == 0) queue.add(it) else it.run() }
        val choice = grant
        events.media(toc, 7)
        val id = capture(events.capture(choice)!!)
        queue.single().run()
        assertEquals(Status.MATCHED, verify(id)!!.status)
        assertEquals(1, sends)
    }

    @Test fun joinedLiveJobDoesNotAlsoGetAReceiptForLaterReuse() {
        val queue = mutableListOf<Runnable>()
        network = Executor { if (sends == 0) queue.add(it) else it.run() }
        val choice = grant
        events.media(toc, 7)
        val id = capture(events.capture(choice)!!)
        store.acquire(id)!!.use { lease ->
            var response: CtdbDirectLookup? = null
            repository.prefetch(directDisc, owner.accessFor(lease)!!, lease = lease) { response = it.getOrThrow() }
            queue.single().run()
            assertEquals(17L, response!!.entries.single().recordId)
        }
        assertEquals(Status.FAILED, verify(id)!!.status)
        assertEquals(2, sends)
    }

    @Test fun identicalLayoutAndGenerationAfterReinsertionCannotReuseThePreviousSlot() {
        val old = prefetch()
        events.media(null, null)
        events.media(toc, 7)
        val second = capture(events.capture(grant)!!)
        assertEquals(Status.FAILED, verify(second)!!.status)
        assertEquals(Status.MATCHED, verify(capture(old))!!.status)
        assertEquals(3, sends)
    }

    @Test fun freshnessStartsAtTheResponseAndIsNotRenewedByBinding() {
        val handoff = prefetch()
        now += handoffMillis - 1
        val id = capture(handoff)
        now++
        assertEquals(Status.FAILED, verify(id)!!.status)
        assertEquals(2, sends)
    }
}
