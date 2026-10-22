package org.open2352.player.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Looper
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import java.util.concurrent.TimeUnit

/** Characterize the existing workflow before moving it; never access a physical writer. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class,
    MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class,
    MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityRipTest : MainActivityFixture() {
    private fun ready(granted: Boolean = true) {
        launch(true)
        bind()
        if (granted) {
            Shadows.shadowOf(RuntimeEnvironment.getApplication())
                .grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        } else {
            Shadows.shadowOf(RuntimeEnvironment.getApplication())
                .denyPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
    }

    private fun enter() {
        click(R.id.btn_rip)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
    }

    private fun rows(): MutableList<TrackAdapter.Row> =
        (MainActivity::class.java.getDeclaredField("screen").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.playback.PlaybackScreen).rows

    private fun result(listener: org.open2352.player.rip.RipEngine.Listener, corrected: Set<Int> = emptySet()) {
        val type = runCatching { Class.forName("org.open2352.player.rip.RipJobResult") }.getOrNull()
        assertNotNull("Worker must deliver immutable selected-job evidence", type)
        val evidence = org.open2352.player.rip.secure.AudioErrorEvidence(listOf(0, 1, 1), corrected)
        val value = type!!.getConstructor(org.open2352.player.rip.secure.AudioErrorEvidence::class.java,
            java.lang.Boolean.TYPE).newInstance(evidence, true)
        listener.javaClass.methods.first { it.name == "onJobResult" }.apply { isAccessible = true }.invoke(listener, value)
    }

    @Test fun audioErrorDialogAppearsOnceOnlyAfterWholeJobTermination() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        listener.onTrackQuality(0, org.open2352.player.rip.secure.TrackQualityReport(2, 18, 2, 0, 1))
        assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
        result(listener)
        listener.onFinished(org.open2352.player.rip.RipSummary(0, 1, false))
        assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        assertEquals("发现 2 处错误，已纠错 0/2 处", Shadows.shadowOf(dialog).message.toString())
        dialog.dismiss()
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        assertSame(dialog, org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
        assertFalse(dialog.isShowing)
    }

    private fun interceptPresentation(effect: (String) -> Unit) {
        val owner = coordinator()
        val field = owner.javaClass.getDeclaredField("presentation").apply { isAccessible = true }
        val original = field.get(owner)
        val type = org.open2352.player.ui.ripping.RipCoordinator.Presentation::class.java
        field.set(owner, java.lang.reflect.Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { _, method, args ->
            effect(method.name)
            method.invoke(original, *(args ?: emptyArray()))
        })
    }

    @Test fun audioErrorPresentationObservesReleasedLeaseAndIdleCoordinator() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        val loan = PlayerService::class.java.getDeclaredField("borrowedDrive").apply { isAccessible = true }
        assertNotNull(loan.get(service))
        var calls = 0
        interceptPresentation { name ->
            if (name == "audioErrorSummary") {
                calls++
                assertNull("Presentation must not retain the service lease", loan.get(service))
                assertFalse("Presentation must not retain coordinator ownership", coordinator().driveOccupied)
                assertFalse(coordinator().ripping)
            }
        }
        result(listener)
        listener.onFinished(org.open2352.player.rip.RipSummary(0, 1, false))
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        assertEquals(1, calls)
    }

    @Test fun throwingAudioErrorPresentationCannotStrandLeaseOrRepeatTermination() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        val failure = IllegalStateException("Dialog window rejected")
        var calls = 0
        interceptPresentation { name ->
            if (name == "audioErrorSummary") { calls++; throw failure }
        }
        result(listener)
        listener.onFinished(org.open2352.player.rip.RipSummary(0, 1, false))
        val thrown = assertThrows(IllegalStateException::class.java) {
            listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        }
        assertSame(failure, thrown)
        val loan = PlayerService::class.java.getDeclaredField("borrowedDrive").apply { isAccessible = true }
        assertNull("A dialog exception must not strand the service lease", loan.get(service))
        assertFalse(coordinator().driveOccupied)
        assertFalse(coordinator().ripping)
        assertNull(coordinator().javaClass.getDeclaredField("engine").apply { isAccessible = true }.get(coordinator()))
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        assertEquals(1, calls)
        enter(); click(R.id.btn_play)
        assertEquals("The failed presentation must not block the next loan", 2, ripStarts)
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        assertTrue("Duplicate termination must not release the replacement loan", coordinator().driveOccupied)
        assertNotNull(loan.get(service))
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
    }

    @Test fun mediaReplacedDuringTerminalRefreshCannotShowAudioErrorDialog() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        result(listener)
        listener.onFinished(org.open2352.player.rip.RipSummary(0, 1, false))
        interceptPresentation { name -> if (name == "applyState") toc = disc() }
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        assertFalse(coordinator().driveOccupied)
        assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun cancellationDuringTerminalRefreshCannotShowAudioErrorDialog() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        result(listener)
        listener.onFinished(org.open2352.player.rip.RipSummary(0, 1, false))
        interceptPresentation { name -> if (name == "applyState") coordinator().cancelSession() }
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        assertFalse(coordinator().driveOccupied)
        assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun someCorrectedEvidenceShowsExactCount() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        result(listener, setOf(0))
        listener.onFinished(org.open2352.player.rip.RipSummary(1, 0, false))
        listener.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        assertEquals("发现 2 处错误，已纠错 1/2 处", Shadows.shadowOf(dialog).message.toString())
    }

    @Test fun allCorrectedEvidenceStillShowsDialog() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        result(listener, setOf(0, 1))
        listener.onFinished(org.open2352.player.rip.RipSummary(1, 0, false))
        listener.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        val dialog = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(dialog)
        assertEquals("发现 2 处错误，已纠错 2/2 处", Shadows.shadowOf(dialog).message.toString())
    }

    @Test fun cancelledEvidenceCannotShowDialog() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        result(listener)
        click(R.id.btn_stop)
        listener.onFinished(org.open2352.player.rip.RipSummary(0, 0, true))
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
        assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun replacedMediaEvidenceCannotShowDialog() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        result(listener)
        toc = disc()
        listener.onFinished(org.open2352.player.rip.RipSummary(0, 1, false))
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false))
        assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun explicitlySelectedComparisonStaysUnverifiedDuringProgressAndCompletion() {
        ready(); enter()
        coordinator().commitOptions(org.open2352.player.ui.ripping.RipOptions(
            mode = org.open2352.player.rip.secure.ExtractionMode.ComparisonUnverified))
        click(R.id.btn_play)
        val listener = handedListener!!
        assertTrue(text(R.id.now_by).contains("多遍比较"))
        listener.onTrackStart(0, 1)
        listener.onTrackProgress(0, 50, 50)
        assertTrue(text(R.id.now_by).contains("缓存独立性未验证"))
        val beforeQuality = text(R.id.toast)
        listener.onTrackQuality(0, org.open2352.player.rip.secure.TrackQualityReport(5, 0, 2, 0, 1, true))
        assertEquals(beforeQuality, text(R.id.toast))
        listener.onFinished(org.open2352.player.rip.RipSummary(1, 0, false))
        listener.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        assertTrue(text(R.id.now_by).contains("缓存独立性未验证"))
        assertFalse(text(R.id.toast).contains("多遍比较"))
        assertFalse(coordinator().driveOccupied)
        assertNull(org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog())
    }

    @Test fun acceptedComparisonCompletionKeepsSnapshotAfterCommittedSettingsChange() {
        ready(); enter()
        coordinator().commitOptions(org.open2352.player.ui.ripping.RipOptions(
            format = "WAV", mode = org.open2352.player.rip.secure.ExtractionMode.ComparisonUnverified))
        click(R.id.btn_play)
        val listener = handedListener!!
        assertEquals("WAV", handedFormat)
        coordinator().commitOptions(org.open2352.player.ui.ripping.RipOptions(
            format = "FLAC", mode = org.open2352.player.rip.secure.ExtractionMode.SafeLocalConsistency))
        listener.onTrackDone(0, null, true, null)
        listener.onFinished(org.open2352.player.rip.RipSummary(1, 0, false))
        listener.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        assertEquals("WAV", rows()[0].savedCodec)
        assertTrue(text(R.id.toast), text(R.id.toast).contains("WAV"))
        assertFalse(text(R.id.toast), text(R.id.toast).contains("多遍比较"))
        assertFalse(text(R.id.toast), text(R.id.toast).contains("缓存独立性未验证"))
        assertFalse(coordinator().driveOccupied)
    }

    @Test fun blockedPreconditionPersistsWithoutSuccessToastOrTrackFailure() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        listener.onBlocked(org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1))
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, false))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(3, TimeUnit.SECONDS)
        assertFalse(coordinator().driveOccupied)
        assertFalse(coordinator().ripping)
        assertTrue(text(R.id.now_by).contains("未开始"))
        assertTrue(text(R.id.now_by).contains("缓存"))
        assertFalse("A preflight block cannot claim files were saved", text(R.id.toast).contains("已保存"))
        assertNull(rows()[0].savedCodec)
    }

    private fun screen(): org.open2352.player.ui.playback.PlaybackScreen =
        MainActivity::class.java.getDeclaredField("screen").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.playback.PlaybackScreen

    @Test fun blockedStatusSurvivesReadyAndMetadataRefreshUntilExplicitClear() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        listener.onBlocked(org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1))
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, false))
        val blocked = activity.getString(R.string.rip_blocked_cache)
        currentTrackIndex = -1
        service.onState(CdPlayer.STATE_READY)
        println("H6 ready=${text(R.id.now_by)}")
        assertEquals(blocked, text(R.id.now_by))
        currentTrackIndex = 0
        deliver(0, "Refreshed metadata")
        assertEquals(blocked, text(R.id.now_by))
        screen().blockedStatus(null)
        assertNotEquals(blocked, text(R.id.now_by))
        service.onTrackChanged(0)
        assertNotEquals(blocked, text(R.id.now_by))
    }

    @Test fun blockedTerminationCannotRestoreAfterCancellation() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        listener.onBlocked(org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1))
        coordinator().cancelSession()
        screen().blockedStatus(null)
        activity.findViewById<android.widget.TextView>(R.id.now_by).text = "Cancelled presentation"
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
        println("H7 cancel=${text(R.id.now_by)} occupied=${coordinator().driveOccupied}")
        assertFalse(coordinator().driveOccupied)
        assertEquals("Cancelled presentation", text(R.id.now_by))
    }

    @Test fun blockedTerminationCannotRestoreAfterTocReplacement() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        listener.onBlocked(org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1))
        toc = disc()
        screen().blockedStatus(null)
        activity.findViewById<android.widget.TextView>(R.id.now_by).text = "Replacement media"
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, false))
        assertFalse(coordinator().driveOccupied)
        assertEquals("Replacement media", text(R.id.now_by))
    }

    @Test fun blockedTerminationCannotRestoreAfterRowsReplacement() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        listener.onBlocked(org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1))
        deliver(0, "Replacement rows")
        screen().blockedStatus(null)
        activity.findViewById<android.widget.TextView>(R.id.now_by).text = "Replacement rows"
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, false))
        assertFalse(coordinator().driveOccupied)
        assertEquals("Replacement rows", text(R.id.now_by))
    }

    @Test fun blockedStatusClearsWhenNewJobAcceptedOrMediaInvalidated() {
        ready(); enter(); click(R.id.btn_play)
        handedListener!!.onBlocked(org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1))
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(0, 0, false))
        val blocked = activity.getString(R.string.rip_blocked_cache)
        enter(); click(R.id.btn_play)
        assertNotEquals(blocked, text(R.id.now_by))
        handedListener!!.onBlocked(org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1))
        service.onState(CdPlayer.STATE_NO_DISC)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(0, 0, false))
        assertNotEquals(blocked, text(R.id.now_by))
        assertFalse(coordinator().driveOccupied)
    }

    @Test fun asynchronousLoanCannotStartAfterMediaGenerationChange() {
        ready(); enter(); state = CdPlayer.STATE_PLAYING
        val entered = java.util.concurrent.CountDownLatch(1); val resume = java.util.concurrent.CountDownLatch(1)
        Engine.handoff = { entered.countDown(); assertTrue(resume.await(5,TimeUnit.SECONDS)); true }
        try {
            click(R.id.btn_play); assertTrue(entered.await(5,TimeUnit.SECONDS))
            toc = disc()
            resume.countDown(); awaitHandoff()
            assertEquals(0,ripStarts)
            assertFalse(coordinator().driveOccupied)
        } finally { resume.countDown(); Engine.handoff = null }
    }

    @Test fun asynchronousLoanCannotStartAfterExtractionOptionsChange() {
        ready(); enter(); state = CdPlayer.STATE_PLAYING
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        Engine.handoff = { entered.countDown(); assertTrue(resume.await(5,TimeUnit.SECONDS)); true }
        try {
            click(R.id.btn_play); assertTrue(entered.await(5,TimeUnit.SECONDS))
            val coordinator = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }.get(activity) as org.open2352.player.ui.ripping.RipCoordinator
            coordinator.commitOptions(org.open2352.player.ui.ripping.RipOptions(mode=org.open2352.player.rip.secure.ExtractionMode.FastReadOnly))
            resume.countDown(); awaitHandoff()
            assertEquals(0,ripStarts)
        } finally { resume.countDown(); Engine.handoff = null }
    }

    @Test fun ripStartWaitsForWorkerCompletionRatherThan500ms() {
        ready(); enter(); state = CdPlayer.STATE_PLAYING
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        Engine.handoff = {
            assertNotSame(Looper.getMainLooper(), Looper.myLooper())
            entered.countDown(); assertTrue(resume.await(5, TimeUnit.SECONDS)); true
        }
        try {
            click(R.id.btn_play)
            assertTrue("Handoff must start without a timer", entered.await(2, TimeUnit.SECONDS))
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertEquals("Elapsed time cannot authorize USB ownership", 0, ripStarts)
            resume.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (ripStarts == 0 && System.nanoTime() < deadline) { Shadows.shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
            assertEquals(1, ripStarts)
            handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
        } finally { resume.countDown(); Engine.handoff = null }
    }

    @Test fun staleCancelledCallbacksDoNotChangeToast() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        click(R.id.btn_stop)
        val stopped = text(R.id.toast)
        listener.onTrackQuality(0, org.open2352.player.rip.secure.TrackQualityReport(2, 0, 0, 0, 1))
        listener.onTrackRecovery(0, true)
        listener.onWarning("private-title")
        assertEquals(stopped, text(R.id.toast)); assertNull(rows()[0].savedCodec)
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
        assertFalse(coordinator().driveOccupied)
    }

    @Test fun reviewRecoveryStateIsVisibleAndRejectsCancelledTask() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        listener.onTrackRecovery(0, true)
        assertFalse(text(R.id.toast).contains("正在恢复疑点读取"))
        click(R.id.btn_stop)
        val cancelledMessage = text(R.id.toast)
        listener.onTrackRecovery(0, true)
        assertEquals(cancelledMessage, text(R.id.toast))
    }

    @Test fun progressUsesAbsoluteSelectedRowAndSelectedDuration() {
        // Three actual TOC tracks: 60s, 20s and 40s, with lead-out at sector 9000.
        toc = org.open2352.player.scsi.Toc.parse(byteArrayOf(
            0, 34, 1, 3,
            0, 0, 1, 0, 0, 0, 0, 0,
            0, 0, 2, 0, 0, 0, 17, 148.toByte(),
            0, 0, 3, 0, 0, 0, 23, 112,
            0, 0, 0xaa.toByte(), 0, 0, 0, 35, 40
        ))
        ready()
        assertEquals(3, rows().size)
        assertEquals(60L, rows()[0].seconds)
        assertEquals(20L, rows()[1].seconds)
        assertEquals(40L, rows()[2].seconds)
        enter()
        // Row projections are the existing selection authority, not a second coordinator list.
        rows()[1].pick = false
        click(R.id.btn_play)
        assertArrayEquals(intArrayOf(0, 2), handedTracks)
        assertSame(toc, handedToc)
        assertEquals(3, handedToc!!.trackCount())
        val selectedSeconds = 100L
        handedListener!!.onTrackStart(2, 2)
        assertEquals(0f, rows()[2].frac)
        assertEquals(-1f, rows()[1].frac)
        handedListener!!.onTrackProgress(2, 25, 50)
        assertEquals(0.25f, rows()[2].frac)
        assertEquals(TrackAdapter.formatSeconds(selectedSeconds / 2), text(R.id.elapsed))
        assertEquals(TrackAdapter.formatSeconds(selectedSeconds), text(R.id.duration))
        handedListener!!.onTrackDone(2, null, true, null)
        assertEquals("WAV", rows()[2].savedCodec)
        assertEquals(-1f, rows()[2].frac)
        handedListener!!.onTrackDone(0, null, false, "failed")
        assertNull(rows()[0].savedCodec)
        handedListener!!.onAllDone(1, 1)
        assertEquals(activity.getString(R.string.toast_rip_partial_fmt, 1, 1), text(R.id.toast))
        assertTrue(activity.findViewById<View>(R.id.btn_prev).isEnabled)
    }

    @Test fun cancelBeforeStartExitsModeWithoutStoppingPlayerAgain() {
        ready()
        enter()
        click(R.id.btn_stop)
        assertEquals(0, ripStarts)
        assertEquals(0, ripCancels)
        assertEquals(0, stops)
        assertTrue(activity.findViewById<View>(R.id.btn_prev).isEnabled)
    }

    @Test fun exitReadsPlaybackStateAfterAdapterObserverAdvancesToPlaying() {
        ready()
        enter()
        val adapter = list().adapter as TrackAdapter
        var advanced = false
        val observer = object : android.database.DataSetObserver() {
            override fun onChanged() {
                if (!adapter.isRipMode()) {
                    advanced = true
                    state = CdPlayer.STATE_PLAYING
                }
            }
        }
        adapter.registerDataSetObserver(observer)
        try {
            click(R.id.btn_stop)
            assertTrue(advanced)
            assertEquals(CdPlayer.STATE_PLAYING, state)
            assertEquals(activity.getString(R.string.desc_pause),
                activity.findViewById<View>(R.id.btn_play).contentDescription)
        } finally {
            adapter.unregisterDataSetObserver(observer)
        }
    }

    @Test fun emptySelectionHoldsStartAndPickAllRestoresSelection() {
        ready()
        enter()
        click(R.id.pick_all)
        click(R.id.btn_play)
        assertEquals(0, ripStarts)
        assertEquals(activity.getString(R.string.toast_pick_first), text(R.id.toast))
        assertEquals("0:00", text(R.id.duration))
        click(R.id.pick_all)
        click(R.id.btn_play)
        assertEquals(1, ripStarts)
        assertFalse(activity.findViewById<View>(R.id.btn_prev).isEnabled)
        assertFalse(activity.findViewById<View>(R.id.btn_play).isEnabled)
        assertTrue(activity.findViewById<View>(R.id.btn_stop).isEnabled)
    }

    @Test fun abortRetainsSavedRowsAndIsolatesLateCompletion() {
        ready()
        rows()[0].savedCodec = "FLAC"
        enter()
        click(R.id.pick_all)
        click(R.id.btn_play)
        val listener = handedListener!!
        listener.onTrackProgress(0, 30, 30)
        click(R.id.btn_stop)
        assertEquals(1, ripCancels)
        assertEquals(-1f, rows()[0].frac)
        assertEquals(activity.getString(R.string.toast_rip_stopped_fmt, 1), text(R.id.toast))
        // Cancelled callbacks cannot alter retained row state or the cancellation toast.
        listener.onTrackProgress(0, 80, 80)
        assertEquals(-1f, rows()[0].frac)
        listener.onTrackDone(0, null, true, null)
        assertEquals("FLAC", rows()[0].savedCodec)
        listener.onAllDone(1, 0)
        assertEquals(activity.getString(R.string.toast_rip_stopped_fmt, 1), text(R.id.toast))
        assertEquals(1, ripCancels)
    }

    @Test fun destroyDetachesUiWithoutCancellingAcceptedRip() {
        ready()
        enter()
        click(R.id.btn_play)
        val listener = handedListener!!
        val previousToast = text(R.id.toast)
        destroy()
        assertEquals(0, ripCancels)
        assertEquals(0, releases)
        listener.onWarning("ignored after destroy")
        assertEquals(previousToast, text(R.id.toast))
        listener.onTrackProgress(0, 75, 75)
        assertEquals(-1f, rows()[0].frac)
        listener.onAllDone(1, 1)
        assertEquals(previousToast, text(R.id.toast))
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
        assertFalse(coordinator().driveOccupied)
    }

    @Test fun detachCancelsRipAndIsolatesReplacementRows() {
        ready()
        enter()
        click(R.id.btn_play)
        val listener = handedListener!!
        detach(device)
        assertEquals(1, ripCancels)
        assertEquals("Active rip retains detached backend", 0, releases)
        assertEquals(0, rows().size)
        listener.onTrackProgress(0, 50, 50)
        toc = disc()
        (MainActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.playback.PlaybackActions).onTrackList(toc)
        listener.onTrackDone(0, null, true, null)
        assertNull(rows()[0].savedCodec)
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
    }

    @Test fun replacementDuringAsyncHandoffCannotStartOldRequest() {
        ready()
        enter()
        state = CdPlayer.STATE_PLAYING
        val handoffEntered = java.util.concurrent.CountDownLatch(1)
        val handoffResume = java.util.concurrent.CountDownLatch(1)
        Engine.handoff = { handoffEntered.countDown(); assertTrue(handoffResume.await(5, TimeUnit.SECONDS)); true }
        click(R.id.btn_play)
        assertTrue(handoffEntered.await(5, TimeUnit.SECONDS))
        assertEquals(1, stops)
        assertEquals(0, ripStarts)
        val replacementToc = disc()
        val replacementDrive = org.open2352.player.scsi.Drive(object : org.open2352.player.scsi.ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? =
                throw AssertionError("No hardware")
            override fun resetRecovery() = throw AssertionError("No hardware")
            override fun close() = throw AssertionError("No hardware")
        })
        toc = replacementToc
        drive = replacementDrive
        deliver(0, "Late metadata")
        handoffResume.countDown(); Engine.handoff = null; awaitHandoff()
        assertEquals("Changed media invalidates captured handoff", 0, ripStarts)
        assertNull(handedDrive)
        assertFalse(coordinator().driveOccupied)
    }

    @Test fun stage3FolderContinuationRejectsReplacementRatherThanRecapturingMedia() {
        ready(); enter()
        val owner = coordinator()
        val pending = owner.javaClass.getDeclaredMethod("captureStart").apply { isAccessible = true }.invoke(owner)
        owner.javaClass.getDeclaredField("pendingStart").apply { isAccessible = true }.set(owner, pending)
        owner.javaClass.getDeclaredField("startAllowed").apply { isAccessible = true }.setBoolean(owner, true)
        toc = disc()
        owner.continueBegin(); awaitHandoff()
        assertEquals(0, ripStarts)
    }

    @Test fun stage3StorageGrantRejectsReplacementMediaRatherThanReusingPicks() {
        ready(granted = false); enter(); click(R.id.btn_play)
        toc = disc()
        activity.onRequestPermissionsResult(1001, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        awaitHandoff()
        assertEquals("Permission is not authority for replacement media", 0, ripStarts)
    }

    @Test fun storageGrantAfterModeExitStillStarts() {
        ready(granted = false)
        enter()
        click(R.id.btn_play)
        assertEquals(0, ripStarts)
        click(R.id.btn_stop)
        state = CdPlayer.STATE_PAUSED
        activity.onRequestPermissionsResult(1001, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        // Existing storage continuation has no rip-mode/session guard.
        assertEquals(1, ripStarts)
        assertEquals(1, stops)
    }

    @Test fun delayedStartSurvivesModeExitButDestroyCannotReachPlayer() {
        ready()
        enter()
        state = CdPlayer.STATE_PLAYING
        click(R.id.btn_play)
        click(R.id.btn_stop)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(1, ripStarts)
        handedListener!!.onAllDone(1, 0)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        enter()
        state = CdPlayer.STATE_PLAYING
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        Engine.handoff = { entered.countDown(); assertTrue(resume.await(5, TimeUnit.SECONDS)); true }
        click(R.id.btn_play)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        destroy()
        assertEquals(1, ripStarts)
        assertEquals(0, releases)
        resume.countDown(); Engine.handoff = null
        awaitHandoff()
        assertFalse(coordinator().driveOccupied)
    }

    @Test @Config(sdk = [28, 37])
    fun stoppedActivityInvalidatesHandoffAndExplicitReturnAcquiresAgain() {
        ready(); enter(); state = CdPlayer.STATE_PLAYING
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        Engine.handoff = { entered.countDown(); assertTrue(resume.await(5, TimeUnit.SECONDS)); true }
        click(R.id.btn_play)
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        assertEquals(1, stops); assertEquals(0, ripStarts)
        controller!!.pause().stop()
        resume.countDown(); Engine.handoff = null; awaitHandoff()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(0, ripStarts); assertNull(handedDrive)
        assertFalse(coordinator().driveOccupied)
        val loan = PlayerService::class.java.getDeclaredField("borrowedDrive").apply { isAccessible = true }
        assertNull(loan.get(service))
        controller!!.start().resume()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals("resuming cannot resurrect old request", 0, ripStarts)
        state = CdPlayer.STATE_PLAYING
        enter(); coordinator().begin()
        awaitHandoff()
        assertEquals(1, ripStarts)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
    }

    @Test fun stoppedPermissionRequestCannotAutoStartAfterVisibleReturn() {
        ready(granted = false); enter(); click(R.id.btn_play)
        assertEquals(0, ripStarts)
        controller!!.pause().stop(); controller!!.start().resume()
        state = CdPlayer.STATE_PLAYING
        activity.onRequestPermissionsResult(1001, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(0, ripStarts); assertEquals(0, stops)
        assertNull(handedOutput); assertFalse(coordinator().driveOccupied)
    }

    private fun coordinator(): org.open2352.player.ui.ripping.RipCoordinator =
        MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.ripping.RipCoordinator

    @Test fun permissionContinuationAcquiresWorkerWithoutTimer() {
        ready(granted = false)
        enter()
        click(R.id.btn_play)
        assertEquals(0, ripStarts)
        state = CdPlayer.STATE_PAUSED
        coordinator().onStorageResult(intArrayOf(PackageManager.PERMISSION_GRANTED))
        assertEquals(1, stops)
        awaitHandoff()
        assertEquals(1, ripStarts)
    }

    @Test fun lateDoneUsesCurrentOptionsAndLateAllDoneCanClearNewEngine() {
        ready()
        enter()
        click(R.id.btn_play)
        val oldListener = handedListener!!
        click(R.id.btn_stop)
        coordinator().commitOptions(org.open2352.player.ui.ripping.RipOptions(16, "FLAC", 8))
        enter()
        click(R.id.btn_play)
        assertEquals(1, ripStarts)
        assertTrue(coordinator().driveOccupied)
        oldListener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
        enter()
        click(R.id.btn_play)
        assertEquals(2, ripStarts)
        assertEquals("FLAC", handedFormat)
        oldListener.onTrackDone(0, null, true, null)
        assertNull(rows()[0].savedCodec)
        oldListener.onAllDone(1, 0)
        oldListener.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        assertTrue(coordinator().ripping)
        assertTrue(coordinator().driveOccupied)
        destroy()
        assertEquals(1, ripCancels)
    }

    @Test fun cancelBlocksPlaybackAndRestartUntilWorkerTermination() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        click(R.id.btn_stop)
        assertTrue(coordinator().driveOccupied)
        commands.clear()
        click(R.id.btn_play)
        assertTrue("cancelled worker still owns drive", commands.isEmpty())
        enter(); click(R.id.btn_play)
        assertEquals(1, ripStarts)
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
        assertFalse(coordinator().driveOccupied)
        enter(); click(R.id.btn_play)
        assertEquals(2, ripStarts)
        val newListener = handedListener!!
        listener.onTrackProgress(0, 100, 100)
        listener.onAllDone(1, 0)
        listener.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        assertTrue(coordinator().driveOccupied)
        assertNull(rows()[0].savedCodec)
        newListener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
    }

    @Test fun rowRebuildDoesNotInvalidateJobButTocReplacementRejectsCallbacks() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        deliver(0, "Replacement rows")
        listener.onTrackProgress(0, 40, 40)
        assertEquals(0.4f, rows()[0].frac)
        toc = disc()
        val previousToast = text(R.id.toast)
        listener.onWarning("old warning")
        listener.onTrackStart(0, 1)
        listener.onTrackProgress(0, 90, 90)
        listener.onTrackDone(0, null, true, null)
        listener.onAllDone(1, 0)
        assertEquals(0.4f, rows()[0].frac)
        assertNull(rows()[0].savedCodec)
        assertEquals(previousToast, text(R.id.toast))
        assertTrue(coordinator().driveOccupied)
        listener.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        assertFalse(coordinator().driveOccupied)
    }

    @Test fun activeAndCancelledWorkerBlockTrayUntilTermination() {
        ready(); enter(); click(R.id.btn_play)
        val listener = handedListener!!
        val actions = MainActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.playback.PlaybackActions
        commands.clear(); actions.trayPressed()
        assertFalse("active command must not eject", commands.contains("eject"))
        assertFalse("active rip tray", activity.findViewById<View>(R.id.btn_tray).isEnabled)
        click(R.id.btn_stop)
        assertFalse("cancel-pending tray", activity.findViewById<View>(R.id.btn_tray).isEnabled)
        commands.clear(); actions.trayPressed()
        assertFalse(commands.contains("eject"))
        listener.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
        assertTrue("terminated tray", activity.findViewById<View>(R.id.btn_tray).isEnabled)
        actions.trayPressed()
        assertTrue(commands.contains("eject"))
    }

    @Test fun initialMetadataDuringRipModePreservesSelectedRows() {
        ready()
        enter()
        val original = rows()[0]
        assertTrue(original.pick)
        deliver(0, "Updated metadata")
        assertSame(original, rows()[0])
        assertTrue(rows()[0].pick)
    }
}
