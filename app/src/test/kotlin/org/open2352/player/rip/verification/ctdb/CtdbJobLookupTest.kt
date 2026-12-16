// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.util.concurrent.CancellationException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.ctdb.CtdbDirectException.Kind

/** Real capture, consent and retry paths, with a held lookup executor and synthetic HTTPS only. */
class CtdbJobLookupTest {
    @get:Rule val temp = TemporaryFolder()
    private val inline = Executor { it.run() }
    private val raw = "1:16:0|2:16:300|170:16:601"
    private val store get() = VerificationJobStore(temp.root)
    private val sent = mutableListOf<OfflineHttps>()
    private val stop = AtomicBoolean()
    private var execute: (Runnable) -> Unit = { it.run() }
    private var code = 404
    private var atSend: () -> Unit = {}
    private var backoff: () -> Unit = {}
    @Volatile private var now = System.currentTimeMillis()
    private var preSendReads: Int? = null
    private var lastRead = 0
    private var finalClock: (() -> Long)? = null
    private val client = offlineClient(now = {
        // Calibrate from the initial failed request, rather than relying on the number of
        // intermediate checks. On retry, change state at the very last clock read before GET.
        val index = preSendReads?.plus(1)
        preSendReads = index
        if (index == lastRead) finalClock?.invoke() ?: now else now
    }, wait = { backoff() }) { url ->
        preSendReads = 0
        OfflineHttps(url, code, headers = mapOf("Location" to lookupUrl)).apply {
            onSend = {
                if (sent.isEmpty()) lastRead = checkNotNull(preSendReads).also { check(it > 0) }
                preSendReads = null
                sent.add(this)
                atSend()
            }
            onClose = { preSendReads = null }
        }
    }
    private val repository = CtdbLookupRepository(client, Executor { execute(it) })
    private val owner = CtdbDirectConsent({ temp.root }, true, true, repository, inline, { true })
    private val workflow by lazy { CtdbDirectWorkflow(owner) }
    private val draft = CtdbDirectChoice.confirmed(CtdbLocalChoices(true, false, true))

    private fun failedJob(expiry: Long = System.currentTimeMillis() + 60_000): CtdbVerdict {
        val grant = owner.commit(draft)!!
        val id = store.begin(directDisc.tracks, expiresAtMillis = expiry).use { capture ->
            for (track in directDisc.tracks) {
                capture.beginTrack(track.number)
                capture.write(ByteArray((track.endLbaExclusive - track.beginLba) * 2352))
                capture.published("original.wav", "original")
            }
            CtdbDirectStateV1.bind(temp.root, capture, raw, grant.revision, CtdbQueryStatus.PENDING)
            capture.commit("v=1;generation=7;ar=false;ctdb=true;offset=unknown;mode=SafeLocalConsistency;" +
                "policy=AllowLocalConsistency;source=original;failed=0;layout=$raw")
        }
        store.acquire(id)!!.use { workflow.report(it) { false } }
        assertEquals(1, sent.size)
        code = 200
        return workflow.read(id)!!.also { assertTrue(it.retryable) }
    }

    @Test fun retryHeldUntilCaptureExpiresMustNotSendTheLayout() {
        val expiry = now + 60_000L
        val failed = failedJob(expiry)
        now = expiry - 1
        val held = LinkedBlockingQueue<Runnable>()
        execute = { held.add(it) }
        val retry = FutureTask { workflow.retry(failed, stop::get) }
        val worker = Thread(retry).apply { start() }
        try {
            val request = checkNotNull(held.poll(5, TimeUnit.SECONDS))
            now = expiry
            request.run()
            val result = retry.get(5, TimeUnit.SECONDS)
            assertEquals("Expired in the executor", 1, sent.size)
            assertEquals(Kind.NOT_AUTHORIZED, result.failure)
        } finally { worker.interrupt(); worker.join(5000) }
    }

    @Test fun leaseExpiringOnFinalClockReadPreventsDispatchEvenIfTheClockRollsBack() {
        val failed = failedJob()
        now = failed.expiresAtMillis - 1
        var sampled = false
        finalClock = { sampled = true; failed.expiresAtMillis }
        val result = workflow.retry(failed, stop::get)
        assertTrue(sampled)
        assertEquals("The final sample is binding", 1, sent.size)
        assertEquals(Kind.NOT_AUTHORIZED, result.failure)
    }

    @Test fun cancellationDuringFinalClockReadPreventsDispatch() {
        val failed = failedJob()
        finalClock = { stop.set(true); now }
        assertThrows(CancellationException::class.java) { workflow.retry(failed, stop::get) }
        assertTrue(stop.get())
        assertEquals(1, sent.size)
    }

    @Test fun cancellationOnFinalRedirectClockPreventsAnotherSend() = cancelNextHop(302)

    @Test fun cancellationOnFinalRetryClockPreventsAnotherSend() = cancelNextHop(503)

    private fun cancelNextHop(status: Int) {
        val failed = failedJob()
        code = status
        val before = sent.size
        atSend = { code = 200 }
        finalClock = { if (sent.size > before) stop.set(true); now }
        assertThrows(CancellationException::class.java) { workflow.retry(failed, stop::get) }
        assertEquals("HTTP $status", before + 1, sent.size)
    }

    @Test fun expiredSubscriberCannotReceiveItsLivePeersResultAfterClockRollback() {
        val failed = failedJob()
        now = failed.expiresAtMillis - 1
        var live: CtdbDirectLookup? = null
        execute = { work ->
            repository.prefetch(directDisc, owner.access()!!) { live = it.getOrThrow() }
            work.run()
        }
        finalClock = { failed.expiresAtMillis }
        val result = workflow.retry(failed, stop::get)
        assertNotNull(live)
        assertEquals(2, sent.size)
        assertEquals(Kind.NOT_AUTHORIZED, result.failure)
    }

    @Test fun cancellationDuringFinalClockStillAllowsOneIndependentSubscriber() {
        val failed = failedJob()
        var live: CtdbDirectLookup? = null
        execute = { work ->
            repository.prefetch(directDisc, owner.access()!!) { live = it.getOrThrow() }
            work.run()
        }
        finalClock = { stop.set(true); now }
        assertThrows(CancellationException::class.java) { workflow.retry(failed, stop::get) }
        assertNotNull(live)
        assertEquals(2, sent.size)
        assertEquals(failed, workflow.read(failed.jobId))
    }

    @Test fun previouslyCancelledSubscriberCannotAuthorizeALaterHopWhenItsPeerStops() {
        val failed = failedJob()
        var peer = true
        execute = { work ->
            repository.prefetch(directDisc, owner.access()!!, eligible = { peer }) {}
            work.run()
        }
        code = 302
        finalClock = { if (peer) stop.set(true); now }
        atSend = {
            // This hop was authorized by the peer only. Neither subscription can be
            // revived by resetting a flag in a callback before following Location.
            peer = false
            stop.set(false)
            code = 200
        }
        val result = workflow.retry(failed, stop::get)
        assertEquals(2, sent.size)
        assertEquals(Kind.NOT_AUTHORIZED, result.failure)
    }

    @Test fun parentRevokedInFinalClockBlocksAllSubscribers() {
        val failed = failedJob()
        var denied: Throwable? = null
        val access = owner.access()!!
        execute = { work ->
            repository.prefetch(directDisc, access) { denied = it.exceptionOrNull() }
            work.run()
        }
        finalClock = { access.revoke(); now }
        assertEquals(Kind.NOT_AUTHORIZED, workflow.retry(failed, stop::get).failure)
        assertEquals(Kind.NOT_AUTHORIZED, (denied as CtdbDirectException).kind)
        assertEquals(1, sent.size)
    }

    @Test fun finalClockAtTotalDeadlineBlocksEvenALongerLivedJob() {
        val failed = failedJob(now + 120_000L)
        finalClock = { now + 60_000L }
        assertEquals(Kind.NETWORK, workflow.retry(failed, stop::get).failure)
        assertEquals(1, sent.size)
    }

    @Test fun cancellationAtExecutorReleaseIsCheckedEvenBeforeTheWaiterCanPoll() {
        val failed = failedJob()
        execute = { stop.set(true); it.run() }
        assertThrows(CancellationException::class.java) { workflow.retry(failed, stop::get) }
        assertEquals(1, sent.size)
    }

    @Test fun cancellingTheFirstSubscriberDoesNotCancelAnIndependentLiveListener() {
        val failed = failedJob()
        var answer: CtdbDirectLookup? = null
        execute = { work ->
            repository.prefetch(directDisc, owner.access()!!) { answer = it.getOrThrow() }
            stop.set(true)
            work.run()
        }
        assertThrows(CancellationException::class.java) { workflow.retry(failed, stop::get) }
        assertNotNull(answer)
        assertEquals(2, sent.size)
        assertEquals(failed, workflow.read(failed.jobId))
    }

    @Test fun invalidSubscriberCannotBorrowSuccessFromAnIndependentLiveWaiter() {
        val access = consent()
        val queue = mutableListOf<Runnable>()
        execute = { queue.add(it) }
        code = 200
        var result: Result<CtdbDirectLookup>? = null
        var live: CtdbDirectLookup? = null
        repository.prefetch(directDisc, access, eligible = { !stop.get() }) { result = it }
        repository.prefetch(directDisc, access) { live = it.getOrThrow() }
        stop.set(true)
        queue.single().run()
        assertEquals(1, sent.size)
        assertNotNull(live)
        assertEquals(Kind.NOT_AUTHORIZED, (result!!.exceptionOrNull() as CtdbDirectException).kind)
    }

    @Test fun cancellationDuringRedirectBlocksTheNextHop() {
        val failed = failedJob()
        code = 302
        atSend = { stop.set(true); code = 200 }
        assertThrows(CancellationException::class.java) { workflow.retry(failed, stop::get) }
        assertEquals(2, sent.size)
    }

    @Test fun cancellationDuringBackoffBlocksTheNextAttempt() {
        val failed = failedJob()
        code = 503
        backoff = { stop.set(true); code = 200 }
        assertThrows(CancellationException::class.java) { workflow.retry(failed, stop::get) }
        assertEquals(2, sent.size)
    }

    @Test fun revokingParentDuringDispatchClaimDoesNotWaitForClockOrChildDisconnect() {
        val clock = CountDownLatch(1)
        val resumeClock = CountDownLatch(1)
        val revoked = CountDownLatch(1)
        val resumeListener = CountDownLatch(1)
        val access = consent()
        val opened = mutableListOf<OfflineHttps>()
        val earlier = access.onRevoke {
            revoked.countDown()
            resumeListener.await(10, TimeUnit.SECONDS)
        }
        val repo = CtdbLookupRepository(offlineClient(now = {
            if (opened.isNotEmpty()) {
                clock.countDown()
                check(resumeClock.await(10, TimeUnit.SECONDS))
            }
            1000L
        }) { OfflineHttps(it).also(opened::add) }, inline)
        val lookup = FutureTask { failure(Kind.NOT_AUTHORIZED) { repo.lookup(directDisc, access) } }
        val worker = Thread(lookup)
        val revoker = Thread(access::revoke)
        try {
            worker.start()
            assertTrue(clock.await(5, TimeUnit.SECONDS))
            revoker.start()
            assertTrue(revoked.await(5, TimeUnit.SECONDS))
            resumeClock.countDown()
            lookup.get(5, TimeUnit.SECONDS)
            assertEquals(0, opened.single().sends)
        } finally {
            resumeClock.countDown(); resumeListener.countDown()
            worker.join(5000); revoker.join(5000)
            earlier.close()
        }
    }

    @Test fun revocationAndReenableWhileQueuedCannotReviveEitherSubscriber() {
        val failed = failedJob()
        var denied: Throwable? = null
        execute = { work ->
            repository.prefetch(directDisc, owner.access()!!) { denied = it.exceptionOrNull() }
            owner.commit(null)
            owner.commit(draft)
            work.run()
        }
        assertEquals(Kind.NOT_AUTHORIZED, workflow.retry(failed, stop::get).failure)
        assertEquals(Kind.NOT_AUTHORIZED, (denied as CtdbDirectException).kind)
        assertEquals(1, sent.size)
    }
}
