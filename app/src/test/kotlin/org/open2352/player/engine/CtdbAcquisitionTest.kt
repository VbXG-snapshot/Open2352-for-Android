// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.engine

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Looper
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.open2352.player.rip.verification.ctdb.*
import org.open2352.player.scsi.*
import org.open2352.player.ui.PlayerService
import org.open2352.player.usb.BotTransport
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [CtdbAcquisitionTest.Boundary::class])
@LooperMode(LooperMode.Mode.PAUSED)
class CtdbAcquisitionTest {
    @get:Rule val dir = TemporaryFolder()
    private val queued = mutableListOf<Runnable>()
    private val owner = CtdbDirectConsent({ dir.root }, true, true,
        CtdbLookupRepository(offlineClient { error("No real network") }, Executor { queued.add(it) }), Executor { it.run() })
    private val draft = CtdbDirectChoice.confirmed(CtdbLocalChoices(false, false, false))
    private val seen = mutableListOf<Toc>()
    private val events = CtdbPrefetch(owner) { fail("Should not execute network") }
    private lateinit var player: CdPlayer

    @Implements(BotTransport::class)
    class Boundary {
        @Implementation protected fun __constructor__(manager: UsbManager?, device: UsbDevice?) {}
        @Implementation protected fun close() {}
        @Implementation protected fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
            check(Looper.myLooper() != Looper.getMainLooper())
            val op = cdb!![0].toInt() and 255
            check(op != 0xbe && dataOut == null)
            if (op == 0x00 && initialEmpty) {
                initialEmpty = false
                throw sense(2, 0x3a)
            }
            if (op == 0x12) return ByteArray(36)
            if (op != 0x43) return ByteArray(dataInLen)
            val format = cdb[2].toInt()
            commands.add("${Thread.currentThread().name}:$format")
            if (format == 0) return toc.clone().also { if (changed && commands.size >= 3) it[19]++ }
            check(format == 1 && dataInLen == 12 && timeoutMs in 1..3000)
            duringProbe()
            fault?.let { throw it }
            return session
        }
        companion object {
            val toc = byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,55)
            val commands = Collections.synchronizedList(mutableListOf<String>())
            var session = byteArrayOf(0,10,1,1,0,16,1,0,0,0,0,0)
            var initialEmpty = false
            var changed = false
            var fault: ScsiException? = null
            var duringProbe: () -> Unit = {}
            fun sense(key: Int, asc: Int) = ScsiException("optical", 2, byteArrayOf(0x72,key.toByte(),asc.toByte(),0,0,0,0,0))
        }
    }

    @Before fun setup() {
        Boundary.commands.clear(); Boundary.initialEmpty = false; Boundary.changed = false
        Boundary.duringProbe = {}; Boundary.fault = null
        Boundary.session = byteArrayOf(0,10,1,1,0,16,1,0,0,0,0,0)
        player = CdPlayer(object : CdPlayer.Listener {
            override fun onState(state: Int) {}
            override fun onTrackList(toc: Toc?) {
                if (toc != null) seen.add(toc)
                events.media(toc, player.speedSnapshot?.generation)
            }
            override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {}
            override fun onTrackChanged(trackIndex: Int) {}
            override fun onError(message: String?) {}
        })
    }
    private fun field(target: CdPlayer, name: String) = CdPlayer::class.java.getDeclaredField(name)
        .apply { isAccessible = true }.get(target)
    private fun await(target: CdPlayer = player) {
        for (worker in (field(target, "connectWorkers") as List<*>).filterIsInstance<Thread>()) {
            worker.join(5000); assertFalse(worker.isAlive)
        }
        (field(target, "discWatchThread") as? Thread)?.let { it.join(5000); assertFalse(it.isAlive) }
        (field(target, "idleSessionWorker") as? Thread)?.let { it.join(5000); assertFalse(it.isAlive) }
        assertTrue("USB worker must not start prefetch", queued.isEmpty())
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
    @After fun cleanup() {
        player.release()
        (field(player, "releaseThread") as? Thread)?.join(5000)
    }

    @Test fun authorizedConnectionPublishesProofBeforePlaybackOnlyCallback() {
        verifyAcquisition(false)
    }

    @Test fun insertionWatcherPublishesIndependentProofAndDoesNotProbeAgainAtRipStart() {
        verifyAcquisition(true)
    }

    private fun verifyAcquisition(insert: Boolean) {
        val choice = owner.commit(draft)!!
        player.setSessionProbe { owner.access()?.revision }
        Boundary.initialEmpty = insert
        player.connect(null, null); await()
        val worker = if (insert) "cd-discwatch" else "cd-connect"
        assertEquals(listOf("$worker:0", "$worker:1", "$worker:0"), Boundary.commands)
        val toc = seen.single()
        val generation = player.speedSnapshot!!.generation
        assertSame(player.toc, toc)
        assertTrue(toc.hasSingleSessionProof(generation, choice.revision))
        assertFalse(toc.hasSingleSessionProof(generation + 1, choice.revision))
        assertFalse(toc.hasSingleSessionProof(generation, choice.revision + 1))
        assertFalse(Toc.parse(Boundary.toc).hasSingleSessionProof(generation, choice.revision))
        assertEquals(1, queued.size)
        assertNotNull(events.capture(choice))
        assertNull(events.preparePreflight(choice, toc, generation))
        events.media(toc, generation)
        assertEquals(1, queued.size)
        player.invalidateMedia(player.drive!!)
        assertFalse(toc.hasSingleSessionProof(generation, choice.revision))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(events.capture(choice))
    }

    @Test fun serviceDefaultsToOfflineAndDoesNotScheduleOptionalCommands() {
        val service = Robolectric.buildService(PlayerService::class.java).create()
        try {
            service.get().connectDevice(null)
            val target = service.get().getPlayer()!!
            await(target)
            assertEquals(CdPlayer.STATE_READY, target.state)
            assertEquals(listOf("cd-connect:0"), Boundary.commands)
        } finally { service.destroy() }
    }

    @Test fun reconnectAndReleaseDoNotLeaveRetainedTocEvidence() {
        val choice = owner.commit(draft)!!
        player.setSessionProbe { owner.access()?.revision }
        player.connect(null, null); await()
        val original = seen.single()
        val generation = player.speedSnapshot!!.generation
        assertTrue(original.hasSingleSessionProof(generation, choice.revision))
        queued.clear()
        player.connect(null, null); await()
        assertFalse(original.hasSingleSessionProof(generation, choice.revision))
        val replacement = seen.last()
        assertNotSame(original, replacement)
        val fresh = player.speedSnapshot!!.generation
        assertTrue(replacement.hasSingleSessionProof(fresh, choice.revision))
        player.release()
        assertFalse(replacement.hasSingleSessionProof(fresh, choice.revision))
    }

    @Test fun acquiredProofDoesNotSurviveRevocationAndReenable() {
        val choice = owner.commit(draft)!!
        player.setSessionProbe { owner.access()?.revision }
        player.connect(null, null); await()
        val first = seen.single()
        val generation = player.speedSnapshot!!.generation
        owner.commit(null)
        val next = owner.commit(draft)!!
        assertFalse(first.hasSingleSessionProof(generation, choice.revision))
        assertFalse(first.hasSingleSessionProof(generation, next.revision))
        events.media(first, generation)
        assertNull(events.capture(next))
        assertEquals(1, queued.size)
    }

    @Test fun missingConsentAndLateEnableDoNotTouchTheDrive() {
        player.setSessionProbe { owner.access()?.revision }
        player.connect(null, null); await()
        val toc = seen.single()
        val choice = owner.commit(draft)!!
        events.media(toc, player.speedSnapshot!!.generation)
        assertNull(events.capture(choice))
        assertTrue(queued.isEmpty())
        assertEquals(listOf("cd-connect:0"), Boundary.commands)
    }

    @Test fun idleGrantCanGetProofWithoutTakingOverTheAudioReader() {
        player.setSessionProbe { owner.access()?.revision }
        player.connect(null, null); await()
        val toc = seen.single()
        val choice = owner.commit(draft)!!
        val generation = player.speedSnapshot!!.generation
        assertFalse(toc.hasSingleSessionProof(generation, choice.revision))
        val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        Boundary.duringProbe = { entered.countDown(); check(resume.await(5, TimeUnit.SECONDS)) }
        val results = mutableListOf<SessionProof>()
        assertTrue(player.requestIdleSession(toc, choice.revision) { result ->
            assertSame(Looper.getMainLooper(), Looper.myLooper())
            results.add(result); events.media(toc, generation)
        })
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            assertTrue(player.sessionProbeBusy)
            assertFalse(player.requestIdleSession(toc, choice.revision) { fail() })
            player.play()
            assertEquals(CdPlayer.STATE_READY, player.state)
            assertNull(field(player, "readThread"))
        } finally { resume.countDown() }
        await()
        assertEquals(listOf(SessionProof.SINGLE), results)
        assertFalse(player.sessionProbeBusy)
        assertTrue(toc.hasSingleSessionProof(generation, choice.revision))
        assertNotNull(events.capture(choice))
        assertEquals(1, queued.size)
        assertEquals(listOf("cd-connect:0", "cd-session:1", "cd-session:0"), Boundary.commands)
    }

    @Test fun busyOrStaleIdleRequestNeverSendsACommand() {
        player.setSessionProbe { owner.access()?.revision }
        player.connect(null, null); await()
        val toc = seen.single()
        val revision = owner.commit(draft)!!.revision
        assertFalse(player.requestIdleSession(Toc.parse(Boundary.toc), revision) { fail() })
        assertFalse(player.requestIdleSession(toc, revision + 1) { fail() })
        val state = CdPlayer::class.java.getDeclaredField("state").apply { isAccessible = true }
        for (busy in listOf(CdPlayer.STATE_PLAYING, CdPlayer.STATE_PAUSED, CdPlayer.STATE_READING_TOC)) {
            state.setInt(player, busy)
            assertFalse(player.requestIdleSession(toc, revision) { fail() })
        }
        state.setInt(player, CdPlayer.STATE_READY)
        assertEquals(listOf("cd-connect:0"), Boundary.commands)
    }

    @Test fun staleIdleProbeInvalidatesOriginalButNeverAReplacement() {
        player.setSessionProbe { owner.access()?.revision }
        player.connect(null, null); await()
        val toc = seen.single()
        val revision = owner.commit(draft)!!.revision
        Boundary.changed = true
        val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        val generation = player.speedSnapshot!!.generation
        Boundary.duringProbe = {
            if (Thread.currentThread().name == "cd-discwatch") {
                entered.countDown(); check(resume.await(5, TimeUnit.SECONDS))
            }
        }
        assertTrue(player.requestIdleSession(toc, revision) { fail("stale notification") })
        try {
            assertTrue("missing replacement watcher", entered.await(3, TimeUnit.SECONDS))
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertNull(player.toc); assertNull(player.speedSnapshot)
            assertEquals(CdPlayer.STATE_NO_DISC, player.state)
            assertFalse(player.sessionProbeBusy)
            assertFalse(player.requestIdleSession(toc, revision) { fail() })
            assertTrue(queued.isEmpty())
        } finally { resume.countDown() }
        await()
        assertEquals(CdPlayer.STATE_READY, player.state)
        assertNotSame(toc, player.toc)
        assertEquals(56, player.toc!!.getTrack(0).endLba)
        assertTrue(player.speedSnapshot!!.generation > generation)
        assertEquals(listOf("cd-connect:0", "cd-session:1", "cd-session:0", "cd-discwatch:0",
            "cd-discwatch:1", "cd-discwatch:0"), Boundary.commands)
        assertEquals(1, queued.size)
    }

    @Test fun releaseDuringReplacementWatchSuppressesPublicationAndFurtherReads() {
        player.setSessionProbe { owner.access()?.revision }
        player.connect(null, null); await()
        val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        Boundary.changed = true
        Boundary.duringProbe = {
            if (Thread.currentThread().name == "cd-discwatch") {
                entered.countDown(); check(resume.await(5, TimeUnit.SECONDS))
            }
        }
        assertTrue(player.requestIdleSession(seen.single(), owner.commit(draft)!!.revision) { fail() })
        try { assertTrue(entered.await(5, TimeUnit.SECONDS)); player.release() }
        finally { resume.countDown() }
        (field(player, "releaseThread") as? Thread)?.join(5000)
        await()
        assertEquals(1, seen.size)
        assertEquals(listOf("cd-connect:0", "cd-session:1", "cd-session:0", "cd-discwatch:0",
            "cd-discwatch:1"), Boundary.commands)
    }

    @Test fun cancelledIdleCommandNeverStartsAWatcher() {
        player.setSessionProbe { owner.access()?.revision }
        player.connect(null, null); await()
        Boundary.fault = ScsiException("cancelled", fault = ScsiFault.CANCELLED)
        val results = mutableListOf<SessionProof>()
        assertTrue(player.requestIdleSession(seen.single(), owner.commit(draft)!!.revision) { results.add(it) })
        await()
        assertEquals(listOf(SessionProof.SKIPPED), results)
        assertSame(seen.single(), player.toc)
        assertNull(field(player, "discWatchThread"))
        assertEquals(listOf("cd-connect:0", "cd-session:1"), Boundary.commands)
    }

    @Test fun releaseDuringIdleContradictionNeverStartsWatcher() {
        player.setSessionProbe { owner.access()?.revision }
        player.connect(null, null); await()
        val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        Boundary.session[6] = 2
        Boundary.duringProbe = { entered.countDown(); check(resume.await(5, TimeUnit.SECONDS)) }
        assertTrue(player.requestIdleSession(seen.single(), owner.commit(draft)!!.revision) { fail() })
        try { assertTrue(entered.await(5, TimeUnit.SECONDS)); player.release() }
        finally { resume.countDown() }
        await()
        assertNull(field(player, "discWatchThread"))
        assertEquals(listOf("cd-connect:0", "cd-session:1"), Boundary.commands)
    }

    @Test fun revocationDuringOptionalReadKeepsLocalDiscButNoProof() {
        val choice = owner.commit(draft)!!
        player.setSessionProbe { owner.access()?.revision }
        Boundary.duringProbe = { owner.commit(null) }
        player.connect(null, null); await()
        assertSame(player.toc, seen.single())
        assertEquals(CdPlayer.STATE_READY, player.state)
        assertFalse(player.toc!!.hasSingleSessionProof(player.speedSnapshot!!.generation, choice.revision))
        assertEquals(listOf("cd-connect:0", "cd-connect:1"), Boundary.commands)
        assertTrue(queued.isEmpty())
    }

    @Test fun unsupportedDriveStillPublishesLocalToc() {
        val choice = owner.commit(draft)!!
        player.setSessionProbe { owner.access()?.revision }
        Boundary.fault = Boundary.sense(5, 0x24)
        player.connect(null, null); await()
        assertSame(player.toc, seen.single())
        assertEquals(CdPlayer.STATE_READY, player.state)
        assertNull(events.capture(choice))
        assertTrue(queued.isEmpty())
    }

    @Test fun changedLayoutDoesNotPublishAnObsoleteConnection() {
        owner.commit(draft)
        player.setSessionProbe { owner.access()?.revision }
        Boundary.changed = true
        player.connect(null, null); await()
        assertNull(player.toc); assertNull(player.speedSnapshot)
        assertTrue(seen.isEmpty() && queued.isEmpty())
        assertEquals(CdPlayer.STATE_ERROR, player.state)
    }

    @Test fun removalDuringWatcherProbeInvalidatesAndDoesNotPublish() {
        owner.commit(draft)
        player.setSessionProbe { owner.access()?.revision }
        Boundary.initialEmpty = true
        Boundary.fault = ScsiException("removed", fault = ScsiFault.REMOVED)
        player.connect(null, null); await()
        assertNull(player.toc); assertNull(player.speedSnapshot)
        assertTrue(seen.isEmpty() && queued.isEmpty())
        assertEquals(listOf("cd-discwatch:0", "cd-discwatch:1"), Boundary.commands)
    }

    @Test fun releasedWhileProbeIsInFlightNeverPublishesOrRechecksTheOldDrive() {
        owner.commit(draft)
        player.setSessionProbe { owner.access()?.revision }
        val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        Boundary.duringProbe = { entered.countDown(); check(resume.await(5, TimeUnit.SECONDS)) }
        player.connect(null, null)
        try { assertTrue(entered.await(5, TimeUnit.SECONDS)); player.release() }
        finally { resume.countDown() }
        await()
        assertNull(player.toc)
        assertTrue(seen.isEmpty() && queued.isEmpty())
        assertEquals(listOf("cd-connect:0", "cd-connect:1"), Boundary.commands)
    }
}
