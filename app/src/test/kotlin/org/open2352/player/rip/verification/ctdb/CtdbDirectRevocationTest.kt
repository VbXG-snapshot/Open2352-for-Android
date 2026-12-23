// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.verification.DiscSnapshot
import org.open2352.player.scsi.Toc

class CtdbDirectRevocationTest {
    @get:Rule val dir = TemporaryFolder()
    private val inline = Executor { it.run() }
    private val work = mutableListOf<Runnable>()
    private val network = mutableListOf<Runnable>()
    private var sends = 0
    private var duringSend: () -> Unit = {}
    private val repository = CtdbLookupRepository(offlineClient(cacheMillis = 0) { url ->
        OfflineHttps(url).also { it.onSend = { sends++; duringSend() } }
    }, Executor { network.add(it) })
    private val draft = fixtureChoice(CtdbLocalChoices(false, false))
    private fun owner(io: Executor = inline, trust: (DiscSnapshot) -> Boolean = { true }) =
        CtdbDirectConsent({ dir.root }, true, true, repository, io, trust)

    @Test fun offInAnUnconfiguredOrDisabledBuildInvalidatesBothRecordsAcrossRestarts() {
        for (disabled in listOf(unconfiguredRepository(), repository)) {
            val grant = owner().commit(draft)!!
            val offline = CtdbDirectConsent({ dir.root }, disabled !== repository, true, disabled, inline,
                revokeIo = Executor { work.add(it) })
            assertFalse(offline.enabled)
            assertNull(offline.restore())
            assertNull(offline.commit(draft))
            assertNull(offline.commit(grant))
            val results = mutableListOf<Result<CtdbDirectChoice?>>()
            offline.commitAsync(null) { results.add(it) }
            assertTrue("Off cannot succeed before the revoke worker runs", results.isEmpty())
            assertEquals(grant, owner().restore())
            work.removeAt(0).run()
            assertNull(results.single().getOrThrow())
            for (name in listOf("ctdb-direct-consent", "ctdb-direct-active"))
                assertNull(name, File(dir.root, name).readDirectRecord())
            val restarted = owner()
            assertNull(restarted.restore())
            CtdbPrefetch(restarted) { fail() }.media(disc(), 2)
            assertTrue(network.isEmpty())
        }
    }

    @Test fun disabledOffRetriesUnreadableStorageWithoutAssumingAbsence() {
        val original = owner().commit(draft)!!
        var readable = false
        val offline = CtdbDirectConsent({ if (!readable) throw java.io.IOException() else dir.root },
            false, false, repository, inline)
        val results = mutableListOf<Result<CtdbDirectChoice?>>()
        offline.commitAsync(null) { results.add(it) }
        assertTrue(results.single().isFailure)
        assertEquals(original, owner().restore())
        readable = true
        offline.commitAsync(null) { results.add(it) }
        assertNull(results.last().getOrThrow())
        assertNull(owner().restore())
    }

    @Test fun retryAfterStartupStorageOutageRestoresOnlyLocalFlagsWithoutGrantingAccess() {
        owner().commit(draft)!!
        var readable = false
        val pending = CtdbDirectConsent({ if (!readable) throw java.io.IOException() else dir.root },
            true, false, repository, inline)
        assertNull(pending.restore())
        pending.revokeAsync { result, _ -> assertTrue(result.isFailure) }
        readable = true
        var local: CtdbLocalChoices? = null
        pending.revokeAsync { result, previous ->
            assertNull(result.getOrThrow())
            local = previous
        }
        assertEquals(draft.previous, local)
        assertNull(pending.access())
        assertNull(owner().restore())
    }

    @Test fun cleanOfflineSettingsNeedNeitherConsentFilesNorAnotherWorkerAfterStartup() {
        val offline = CtdbDirectConsent({ dir.root }, false, false, repository, inline,
            revokeIo = Executor { work.add(it) })
        assertNull(offline.restore())
        val results = mutableListOf<Result<CtdbDirectChoice?>>()
        offline.commitAsync(null) { results.add(it) }
        assertNull(results.single().getOrThrow())
        assertTrue(work.isEmpty())
        assertTrue(dir.root.list()!!.isEmpty())
    }

    @Test fun disablingRevokesListenersWithoutWaitingForTheLookupWorker() {
        owner().commit(draft)
        val direct = owner(Executor { work.add(it) })
        val previous = direct.restore()!!
        val access = direct.access()!!
        var cancelled = false
        access.onRevoke { cancelled = true }
        direct.commit(null)
        assertNull(direct.access())
        assertThrows(CtdbDirectException::class.java) { access.checkActive() }
        assertTrue("An in-flight connection must be cancelled", cancelled)
        assertNull(direct.commit(previous))
    }

    @Test fun restartBeforeLookupWorkerDrainsCannotRestoreAppliedOff() {
        val previous = owner().commit(draft)!!
        val direct = owner(Executor { work.add(it) })
        assertEquals(previous, direct.restore())
        direct.commit(null)
        assertNull(owner().restore())
    }

    @Test fun uiDoesNotReceiveSuccessBeforeTheIndependentRevocationWorkerFinishes() {
        val previous = owner().commit(draft)!!
        val revoke = mutableListOf<Runnable>()
        val direct = CtdbDirectConsent({ dir.root }, true, true, repository, Executor { work.add(it) },
            { true }, revokeIo = Executor { revoke.add(it) })
        assertEquals(previous, direct.restore())
        val access = direct.access()!!
        val acknowledgements = mutableListOf<Result<CtdbDirectChoice?>>()
        direct.commitAsync(null) {
            assertNull(owner().restore())
            acknowledgements.add(it)
        }
        assertNull(direct.access())
        assertThrows(CtdbDirectException::class.java) { access.checkActive() }
        assertTrue(acknowledgements.isEmpty())
        revoke.single().run()
        assertNull(acknowledgements.single().getOrThrow())
        assertNull(owner().restore())
    }

    @Test fun failedDeleteAndReplacementCannotResurrectTheOldGrantWhenStorageRecovers() {
        val direct = owner()
        val previous = direct.commit(draft)!!
        val grant = File(dir.root, "ctdb-direct-consent")
        val intact = grant.readBytes()
        assertTrue(grant.delete())
        assertTrue(grant.mkdir())
        File(grant, "blocked").writeText("cannot delete or replace nonempty directory")
        val failure = runCatching { direct.commit(null) }.exceptionOrNull()
        assertNull(direct.restore())
        assertNull(direct.access())
        assertTrue(grant.deleteRecursively())
        grant.writeBytes(intact)
        assertNull("The old file alone must not be authority", owner().restore())
        assertNotNull("The failed operation must not be acknowledged", failure)
        direct.commit(null) // An unsuccessful disable must be retryable.
        assertNull(owner().restore())
        assertNotEquals(previous, direct.commit(draft))
        assertEquals(direct.choice, owner().restore())
    }

    @Test fun failureInvalidatingActivationStillInvalidatesTheGrantAndReportsFailure() {
        val direct = owner()
        direct.commit(draft)
        val active = File(dir.root, "ctdb-direct-active")
        val old = active.readBytes()
        assertTrue(active.delete())
        assertTrue(active.mkdir())
        File(active, "blocked").writeText("cannot delete or replace nonempty directory")
        val results = mutableListOf<Result<CtdbDirectChoice?>>()
        direct.commitAsync(null) { results.add(it) }
        assertTrue(results.single().isFailure)
        assertNull(direct.access())
        assertTrue(active.deleteRecursively())
        active.writeBytes(old)
        assertNull(owner().restore())
        direct.commitAsync(null) { results.add(it) }
        assertNull(results.last().getOrThrow())
        assertNull(owner().restore())
    }

    @Test fun failedEnableIsNotAcknowledgedOrRestored() {
        val direct = owner()
        direct.commit(draft)
        val part = File(dir.root, "ctdb-direct-consent.part")
        assertTrue(part.mkdir())
        File(part, "blocked").writeText("cannot write")
        val failure = runCatching { direct.commit(draft) }.exceptionOrNull()
        assertNull(direct.access())
        assertNull(owner().restore())
        assertNotNull("An unsaved setting must be reported", failure)
    }

    @Test fun restoringDuringEnableNeverAcknowledgesAStillPendingDraft() {
        val direct = owner(Executor { work.add(it) })
        val pending = direct.commit(draft)!!
        assertNull(direct.restore())
        assertNull(direct.access())
        work.single().run()
        assertEquals(pending, direct.restore())
        assertEquals(pending, owner().restore())
    }

    @Test fun failedInvalidationOfBothRecordsLeavesDurableUncertainty() {
        val direct = owner()
        direct.commit(draft)
        val records = listOf("ctdb-direct-consent", "ctdb-direct-active").associate { name ->
            val record = File(dir.root, name)
            val bytes = record.readBytes()
            assertTrue(record.delete() && record.mkdir())
            File(record, "blocked").writeText("inaccessible")
            record to bytes
        }
        val results = mutableListOf<Result<CtdbDirectChoice?>>()
        direct.commitAsync(null) { results.add(it) }
        assertTrue(results.single().isFailure)
        for ((file, bytes) in records) {
            assertTrue(file.deleteRecursively())
            file.writeBytes(bytes)
        }
        assertNull(owner().restore())
        direct.commit(null)
        assertNull(owner().restore())
        val fresh = direct.commit(draft)!!
        assertEquals(fresh, owner().restore())
    }

    @Test fun queuedEnableCannotPublishAfterOffEvenBetweenWorkerTasks() {
        val direct = owner(Executor { work.add(it) })
        val pending = direct.commit(draft)!!
        direct.commit(null)
        work.removeAt(0).run()
        assertNull(owner().restore())
        assertNull(direct.access())
        assertNull(direct.commit(pending))
        work.forEach { it.run() }
        assertNull(owner().restore())
    }

    @Test fun blockedEnableCannotPublishOverANewerOffOrBlockItsCaller() {
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val worker = Executors.newSingleThreadExecutor()
        val revoke = mutableListOf<Runnable>()
        val direct = CtdbDirectConsent({
            entered.countDown()
            check(unblock.await(5, TimeUnit.SECONDS))
            dir.root
        }, true, true, repository, worker, revokeIo = Executor { revoke.add(it) })
        val enabled = mutableListOf<Result<CtdbDirectChoice?>>()
        val disabled = mutableListOf<Result<CtdbDirectChoice?>>()
        try {
            direct.commitAsync(draft) { enabled.add(it) }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            direct.commitAsync(null) { disabled.add(it) }
            assertNull(direct.access())
            assertNull(direct.restore())
            assertTrue(disabled.isEmpty())
        } finally {
            unblock.countDown()
            worker.shutdown()
            assertTrue(worker.awaitTermination(5, TimeUnit.SECONDS))
        }
        assertTrue(enabled.single().isFailure)
        assertNull(owner().restore())
        revoke.single().run()
        assertNull(disabled.single().getOrThrow())
        assertNull(owner().restore())
    }

    @Test fun rejectedRevocationReportsFailureWithoutLosingTheAbilityToRetry() {
        var rejected = true
        val direct = CtdbDirectConsent({ dir.root }, true, true, repository, inline,
            revokeIo = Executor { if (rejected) throw RejectedExecutionException() else it.run() })
        direct.commit(draft)
        val old = direct.access()!!
        val results = mutableListOf<Result<CtdbDirectChoice?>>()
        direct.commitAsync(null) { results.add(it) }
        assertTrue(results.single().isFailure)
        assertNull(direct.restore())
        assertThrows(CtdbDirectException::class.java) { old.checkActive() }
        rejected = false
        direct.commitAsync(null) { results.add(it) }
        assertNull(results.last().getOrThrow())
        assertNull(owner().restore())
    }

    private fun disc(end: Int = 32, control: Int = 16) = Toc.parse(byteArrayOf(
        0,18,1,1,0,control.toByte(),1,0,0,0,0,0,0,16,-86,0,0,0,0,end.toByte()))

    @Test fun reparseDuringUncachedSendSharesOneFlightAndOneCallback() {
        val direct = owner()
        val choice = direct.commit(draft)!!
        val results = mutableListOf<CtdbQueryStatus>()
        val events = CtdbPrefetch(direct) { results.add(it) }
        events.media(disc(), 7)
        events.media(disc(), 7)
        assertEquals(1, network.size)
        duringSend = { events.media(disc(), 7) }
        network.single().run()
        assertEquals(1, network.size)
        assertEquals(1, sends)
        assertEquals(1, results.size)
        assertNotNull(events.capture(choice))
    }

    @Test fun separatelyBoundProofCoalescesButLostEvidenceInvalidatesEvenOnSameObject() {
        val direct = owner { false }
        val choice = direct.commit(draft)!!
        val events = CtdbPrefetch(direct) { fail("lost proof") }
        var valid = true
        fun bound() = disc().apply { bindSingleSession(7, choice.revision) { valid } }
        val second = bound()
        events.media(bound(), 7)
        events.media(second, 7)
        assertEquals(1, network.size)
        valid = false
        events.media(second, 7)
        assertNull(events.capture(choice))
        network.single().run()
        assertEquals(0, sends)
    }

    @Test fun sameObjectLosingSessionEvidenceDoesNotKeepTheOldSubscription() {
        var trusted = true
        val direct = owner { trusted }
        val choice = direct.commit(draft)!!
        val events = CtdbPrefetch(direct) { fail("lost proof") }
        val toc = disc()
        events.media(toc, 7)
        trusted = false
        events.media(toc, 7)
        assertNull(events.capture(choice))
        network.single().run()
        assertEquals(0, sends)
    }

    @Test fun newGenerationLayoutControlOrUntrustedSessionDropsAlreadyPostedResults() {
        val denied = disc()
        val direct = owner { it !== denied.discSnapshot }
        val choice = direct.commit(draft)!!
        val posted = mutableListOf<Runnable>()
        val events = CtdbPrefetch(direct, Executor { posted.add(it) }) { fail("stale callback") }
        events.media(disc(), 7)
        for ((next, generation) in listOf(disc() to 8L, disc(33) to 8L, disc(33, 17) to 8L,
                disc() to 8L, denied to 8L)) {
            network.removeAt(0).run()
            events.media(next, generation)
            posted.removeAt(0).run()
        }
        assertNull(events.capture(choice))
        assertTrue(network.isEmpty())
    }
}
