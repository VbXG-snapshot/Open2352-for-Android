// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.scsi

import java.io.File
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.ctdb.*

/** Scripted optical responses only. No USB, network, Android framework or physical media. */
class CtdbSessionTest {
    @get:Rule val folder = TemporaryFolder()
    private val formatted = byteArrayOf(0,26,1,2, 0,16,1,0,0,0,0,0, 0,16,2,0,0,0,0,5, 0,16,-86,0,0,0,0,11)
    private val session = byteArrayOf(0,10,1,1, 0,16,1,0,0,0,0,0)
    private val disc = Toc.parse(formatted)
    private val queued = mutableListOf<Runnable>()
    private val inline = Executor { it.run() }
    private val local = CtdbLocalChoices(false, true, true)
    private fun consent(lookup: Boolean = true, download: Boolean = true) = CtdbDirectConsent(
        { folder.root }, lookup, download, CtdbLookupRepository(offlineClient { error("No send") },
            Executor { queued.add(it) }), inline, trustedSession = { false })

    private class Script(vararg val replies: Any?) : ScsiTransport {
        val commands = mutableListOf<ByteArray>()
        val timeouts = mutableListOf<Int>()
        var after: (Int) -> Unit = {}
        var nanos = 0L
        val drive = Drive(this, { nanos }, { fail("No retry") })
        override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? {
            assertNull(dataOut)
            assertEquals(dataInLen, ((cdb!![7].toInt() and 255) shl 8) or (cdb[8].toInt() and 255))
            commands.add(cdb.clone()); timeouts.add(timeoutMs)
            val next = replies[commands.lastIndex]
            after(commands.size)
            if (next is ScsiException) throw next
            return next as ByteArray?
        }
        override fun resetRecovery() = fail("No implicit reset")
        override fun close() = fail("No drive ownership transfer")
    }

    @Test fun ordinaryFormatZeroNeverProbesOrAuthorizes() {
        val script = Script(formatted)
        val toc = script.drive.beforeSnapshotInstalled { script.drive.readToc() }
        val owner = consent()
        val choice = owner.commit(CtdbDirectChoice.confirmed(local))!!
        val events = CtdbPrefetch(owner) { fail() }
        events.media(toc, 19)
        assertNull(events.capture(choice))
        assertTrue(queued.isEmpty())
        assertArrayEquals(byteArrayOf(0x43,0,0,0,0,0,0,3,36,0), script.commands.single())
        assertNotNull(events.preparePreflight(choice, toc, 19))
        assertEquals(1, script.commands.size)
    }

    private fun Script.probe(current: () -> Boolean = { true }, allowed: () -> Boolean = { true }) =
        drive.probeSingleSession(disc.discSnapshot, current, allowed)

    @Test fun exactLbaSessionCommandAndCompleteLayoutCheckShareOneDeadline() {
        val script = Script(session, formatted)
        script.after = { script.nanos += 500_000_000L }
        assertEquals(SessionProof.SINGLE, script.probe())
        assertArrayEquals(byteArrayOf(0x43,0,1,0,0,0,0,0,12,0), script.commands[0])
        assertArrayEquals(byteArrayOf(0x43,0,0,0,0,0,0,3,36,0), script.commands[1])
        assertEquals(listOf(3000, 2500), script.timeouts)
    }

    @Test fun malformedOrMultiSessionIsNeverProofAndDoesNotCauseFallbackIo() {
        val malformed = listOf(null, session.copyOf(11), session.copyOf(13), session.copyOf().apply { this[1] = 9 },
            session.copyOf().apply { this[2] = 0 }, session.copyOf().apply { this[3] = 0 },
            session.copyOf().apply { this[4] = 1 }, session.copyOf().apply { this[7] = 1 },
            session.copyOf().apply { this[5] = 0 }, session.copyOf().apply { this[2] = 2; this[3] = 2 })
        for (raw in malformed) {
            val script = Script(raw)
            assertEquals(SessionProof.MALFORMED, script.probe())
            assertEquals(1, script.commands.size)
        }
        assertEquals(SessionProof.MULTIPLE, Script(session.copyOf().apply { this[3] = 2; this[6] = 2 }).probe())
        for (raw in listOf(formatted.copyOf(25), formatted.copyOf(30), formatted.copyOf().apply { this[1] = 18 }))
            assertEquals(SessionProof.MALFORMED, Script(session, raw).probe())
    }

    @Test fun staleIdentityOrConsentStopsAtEachDispatchBoundary() {
        for (at in 0..2) {
            val stale = Script(session, formatted)
            assertEquals(SessionProof.STALE, stale.probe(current = { stale.commands.size != at }))
            assertEquals(at, stale.commands.size)
            val revoked = Script(session, formatted)
            assertEquals(SessionProof.SKIPPED, revoked.probe(allowed = { revoked.commands.size != at }))
            assertEquals(at, revoked.commands.size)
        }
        for (index in listOf(5, 6, 11)) {
            val conflict = session.copyOf().apply { this[index] = (this[index] + 1).toByte() }
            assertEquals(SessionProof.STALE, Script(conflict).probe())
        }
        for (index in listOf(13, 19, 27)) {
            val different = formatted.copyOf().apply { this[index] = (this[index] + 1).toByte() }
            assertEquals(SessionProof.STALE, Script(session, different).probe())
        }
        val dataOnly = formatted.copyOf().apply { this[5] = 20; this[13] = 20 }
        assertEquals(SessionProof.STALE, Script(session, dataOnly).probe())
        val expired = Script(session)
        expired.after = { expired.nanos += 3_000_000_000L }
        assertEquals(SessionProof.SKIPPED, expired.probe())
        assertEquals(1, expired.commands.size)
    }

    @Test fun cancelledRecheckDistinguishesContradictionFromOrdinaryCancellation() {
        for (changed in listOf(true, false)) {
            val raw = formatted.clone().apply { if (changed) this[27]++ }
            val script = Script(session, raw)
            script.after = { if (it == 2) Thread.currentThread().interrupt() }
            try {
                if (changed) assertEquals(SessionProof.STALE, script.probe())
                else assertEquals(ScsiFault.CANCELLED, assertThrows(ScsiException::class.java) { script.probe() }.fault)
                assertTrue(Thread.currentThread().isInterrupted)
            } finally { Thread.interrupted() }
        }
    }

    @Test fun noUnitAttentionRetryOrMaskingOfMediaAndTransportFailures() {
        fun sense(key: Int, asc: Int) = ScsiException("sense", 2, byteArrayOf(0x72,key.toByte(),asc.toByte(),0,0,0,0,0))
        for (failure in listOf(sense(6, 0x28), sense(6, 0x29), sense(6, 0x45), sense(2, 0x3a),
                ScsiException("unknown", 2, byteArrayOf(0x70)), ScsiException("gone", fault = ScsiFault.REMOVED),
                ScsiException("BOT", fault = ScsiFault.TRANSPORT), ScsiException("timeout", fault = ScsiFault.DEADLINE),
                ScsiException("cancelled", fault = ScsiFault.CANCELLED))) {
            for (step in 1..2) {
                val script = if (step == 1) Script(failure) else Script(session, failure)
                assertSame(failure, assertThrows(ScsiException::class.java) { script.probe() })
                assertEquals(step, script.commands.size)
            }
        }
        for (asc in listOf(0x20, 0x24)) assertEquals(SessionProof.UNSUPPORTED, Script(sense(5, asc)).probe())
        val denied = Script(sense(3, 0x11))
        assertEquals(SessionProof.FAILED, denied.probe())
        val init = Script()
        assertEquals(SessionProof.SKIPPED, init.drive.beforeSnapshotInstalled { init.probe() })
        assertTrue(init.commands.isEmpty())
    }

    @Test fun optInProofUnlocksOneAsyncLookupAndOneBoundCaptureOnlyForItsMedia() {
        val owner = consent()
        val events = CtdbPrefetch(owner) { fail() }
        val choice = owner.commit(CtdbDirectChoice.confirmed(local))!!
        events.media(disc, 19)
        assertNull(events.capture(choice))
        assertNull(events.preparePreflight(choice, Toc.parse(formatted), 19))
        assertNull(events.preparePreflight(choice, disc, 20))
        val probe = events.preparePreflight(choice, disc, 19)!!
        val store = VerificationJobStore(folder.root)
        fun bind(): Boolean = store.begin(disc.discSnapshot.layout!!.tracks).use { sink ->
            probe.handoff.bind(sink, "1:16:0|2:16:5|170:16:11")
            File(folder.root, "verification-jobs/${sink.jobId}/ctdb-direct").exists()
        }
        assertFalse(bind())
        val script = Script(session, formatted)
        assertEquals(SessionProof.SINGLE, probe.run(script.drive) { true })
        assertEquals(1, queued.size)
        assertNotNull(events.capture(choice))
        assertNull(events.preparePreflight(choice, disc, 19))
        events.media(disc, 20)
        assertNull(events.capture(choice))
        assertTrue(bind()) // Already handed off under the earlier identity; not a grant for the new one.
        owner.commit(null)
        assertFalse(bind())
    }

    @Test fun revokedStaleOrDisabledOptInCannotTriggerUsbOrPublishProof() {
        for (owner in listOf(consent(false, true), consent(true, false), consent(false, false))) {
            val events = CtdbPrefetch(owner) { fail() }
            val choice = owner.commit(CtdbDirectChoice.confirmed(local))
            events.media(disc, 19)
            assertNull(events.preparePreflight(choice, disc, 19))
        }
        val owner = consent()
        val events = CtdbPrefetch(owner) { fail() }
        val choice = owner.commit(CtdbDirectChoice.confirmed(local))!!
        events.media(disc, 19)
        val first = events.preparePreflight(choice, disc, 19)!!
        val script = Script(session)
        script.after = { events.media(disc, 20) }
        assertNotEquals(SessionProof.SINGLE, first.run(script.drive) { true })
        assertNull(events.capture(choice))
        val second = events.preparePreflight(choice, disc, 20)!!
        owner.commit(null)
        assertEquals(SessionProof.SKIPPED, second.run(Script().drive) { true })
        assertTrue(queued.isEmpty())
    }
}
