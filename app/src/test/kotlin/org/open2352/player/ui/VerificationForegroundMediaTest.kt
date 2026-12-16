// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.ui

import android.Manifest
import android.os.Looper
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.rip.RipJobResult
import org.open2352.player.rip.RipSummary
import org.open2352.player.rip.secure.AudioErrorEvidence
import org.open2352.player.rip.verification.VerificationJobStore
import org.open2352.player.rip.verification.ctdb.*
import org.open2352.player.rip.verification.jobs.VerificationJobs
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.scsi.DriveSpeedSnapshot
import org.open2352.player.scsi.Toc
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import java.util.concurrent.TimeUnit

/** Only the physical rip is shadowed. Complete a real checkpoint with synthetic PCM and an offline lookup. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class VerificationForegroundMediaTest : MainActivityFixture() {
    private val main get() = shadowOf(Looper.getMainLooper())
    private val root get() = RuntimeEnvironment.getApplication().noBackupFilesDir
    private val sent = mutableListOf<OfflineHttps>()
    private val client = offlineClient { OfflineHttps(it).also(sent::add) }
    private val consent = CtdbDirectConsent({ root }, true, true, CtdbLookupRepository(client, { it.run() }), { it.run() })

    private fun generation(value: Long?) {
        val player = service.getPlayer()!!
        CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }
            .set(player, value?.let { DriveSpeedSnapshot(it) })
        assertEquals(value, player.speedSnapshot?.generation)
    }

    private fun launchAndRip(beforeHandoff: () -> Unit = {}): String {
        toc = Toc.parse(byteArrayOf(0, 26, 1, 2, 0, 16, 1, 0, 0, 0, 0, 0,
            0, 16, 2, 0, 0, 0, 1, 44, 0, 16, -86, 0, 0, 0, 2, 89))
        launch(true); bind(); generation(3)
        shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_rip); main.idleFor(1, TimeUnit.SECONDS); click(R.id.rip_confirm)
        main.idleFor(1, TimeUnit.SECONDS); awaitHandoff()
        assertEquals(1, ripStarts)
        val choice = consent.commit(CtdbDirectChoice.confirmed(CtdbLocalChoices(true, false, true)))!!
        val raw = "1:16:0|2:16:300|170:16:601"
        val id = VerificationJobStore(root).begin(directDisc.tracks).use { sink ->
            for (track in directDisc.tracks) {
                sink.beginTrack(track.number)
                sink.write(ByteArray((track.endLbaExclusive - track.beginLba) * 2352))
                sink.published("original-${track.number}.wav", "local")
            }
            CtdbDirectStateV1.bind(root, sink, raw, choice.revision, CtdbQueryStatus.PENDING)
            sink.commit("v=1;generation=3;mode=SafeLocalConsistency;policy=AllowLocalConsistency;source=original;" +
                "offset=unknown;ar=false;ctdb=true;failed=0;layout=$raw")
        }
        handedListener!!.onJobResult(RipJobResult(AudioErrorEvidence(), true, verificationJobId = id))
        handedListener!!.onAllDone(2, 0)
        beforeHandoff()
        handedListener!!.onTerminated(RipSummary(2, 0, false))
        return id
    }

    private fun complete(id: String) {
        assertFalse(VerificationJobs.worker.submit<Boolean> {
            VerificationJobs.drain(consent, { false }, CtdbRecoveryDownload(client))
        }.get(10, TimeUnit.SECONDS))
        assertEquals(listOf(id), VerificationQueue(root).entries().map { it.id })
        assertEquals(1, sent.size)
        assertNull("Paused main looper must defer presentation", ShadowAlertDialog.getLatestAlertDialog())
    }

    private fun expectHistoryOnly(id: String) {
        main.idle()
        assertNull("An old disc must not open a foreground prompt", ShadowAlertDialog.getLatestAlertDialog())
        click(R.id.btn_settings); click(R.id.settings_verification_history)
        VerificationJobs.worker.submit {}.get(10, TimeUnit.SECONDS)
        main.idle()
        val list = ShadowAlertDialog.getLatestAlertDialog().listView
        assertTrue(list.adapter.getItem(0).toString().contains(id))
        list.performItemClick(null, 0, 0L)
        assertResult(id)
    }

    private fun assertResult(id: String) {
        val dialog = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("The current disc should show a verification result", dialog)
        val text = dialog.findViewById<TextView>(android.R.id.message).text.toString()
        assertTrue(text, text.contains(id) && text.contains("未收录"))
        assertEquals("Opening history cannot trigger more requests", 1, sent.size)
    }

    @Test fun livePredicateAndDeliveryRunOnlyOnMainAfterPublication() {
        val id = launchAndRip()
        val checks = mutableListOf<Thread>()
        val deliveries = mutableListOf<Thread>()
        VerificationJobs.observe({ checks += Thread.currentThread(); it == id }) { entry, _ ->
            assertEquals(id, entry.id)
            deliveries += Thread.currentThread()
        }.use {
            complete(id)
            assertTrue("The worker must not invoke the live media predicate: $checks", checks.isEmpty())
            assertTrue(deliveries.isEmpty())
            main.idle()
            assertEquals(listOf(Looper.getMainLooper().thread), checks)
            assertEquals(listOf(Looper.getMainLooper().thread), deliveries)
        }
    }

    @Test fun observerFailuresCannotRetryPublishedReportOrBlockOtherSubscribers() {
        val id = launchAndRip()
        val received = mutableListOf<String>()
        val brokenCheck = VerificationJobs.observe({ error("disconnected") }) { _, _ -> fail() }
        val brokenDelivery = VerificationJobs.observe { _, _ -> error("window gone") }
        val healthy = VerificationJobs.observe { entry, _ -> received += entry.id }
        try {
            complete(id)
            main.idle()
            assertEquals(listOf(id), received)
            assertTrue(VerificationQueue(root).pending().isEmpty())
            assertResult(id)
        } finally {
            brokenCheck.close(); brokenDelivery.close(); healthy.close()
        }
    }

    @Test fun disconnectAfterPublicationDropsPendingDialogButKeepsHistory() {
        val id = launchAndRip()
        complete(id)
        val connection = shadowOf(RuntimeEnvironment.getApplication()).boundServiceConnections.last()
        connection.onServiceDisconnected(android.content.ComponentName(activity, PlayerService::class.java))
        expectHistoryOnly(id)
    }

    @Test fun pauseAndResumeCannotTransferPostedDialogToNewSubscription() {
        val id = launchAndRip()
        complete(id)
        controller!!.pause().stop().start().resume()
        expectHistoryOnly(id)
    }

    @Test fun sameMediaStillReceivesForegroundResultAfterRecreation() {
        val id = launchAndRip()
        controller!!.recreate(); activity = controller!!.get(); bind()
        complete(id); main.idle()
        assertResult(id)
    }

    @Test fun differentDiscBeforeWorkerCompletesKeepsOnlyHistory() {
        val id = launchAndRip()
        toc = disc(); engineListeners.last().onTrackList(toc)
        complete(id)
        expectHistoryOnly(id)
    }

    @Test fun generationChangeBeforeHandoffCannotRebindOldResultToReplacement() {
        val id = launchAndRip { generation(4) }
        complete(id)
        expectHistoryOnly(id)
    }

    @Test fun staleGenerationAtWorkerCallbackCannotQueueADialogForLater() {
        val id = launchAndRip()
        generation(4)
        complete(id)
        generation(3) // Restoring a stale view of the player cannot revive a dropped delivery.
        expectHistoryOnly(id)
    }

    @Test fun sameTocButNewGenerationAfterWorkerCallbackBlocksDeferredDialog() {
        val id = launchAndRip()
        complete(id)
        generation(4) // Player changed before the main looper received its media callback.
        expectHistoryOnly(id)
    }

    @Test fun ejectRevokesPostedResultEvenBeforeDriveReportsRemoval() {
        val id = launchAndRip()
        complete(id)
        click(R.id.btn_tray)
        assertTrue("eject" in commands)
        expectHistoryOnly(id)
    }

    @Test fun invalidatedGenerationCannotAuthorizeDeferredDialog() {
        val id = launchAndRip()
        complete(id)
        generation(null)
        expectHistoryOnly(id)
    }
}
