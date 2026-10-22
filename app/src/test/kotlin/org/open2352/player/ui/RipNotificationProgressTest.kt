package org.open2352.player.ui

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.rip.RipSummary
import org.open2352.player.ui.ripping.RipCoordinator
import org.robolectric.*
import org.robolectric.annotation.*
import java.util.concurrent.TimeUnit

/** Real coordinator/binding/service notifications; only USB and worker execution are doubled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 37], shadows = [MainActivityFixture.Engine::class,
    MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class,
    MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class RipNotificationProgressTest : MainActivityFixture() {
    private fun owner() = MainActivity::class.java.getDeclaredField("ripCoordinator")
        .apply { isAccessible = true }.get(activity) as RipCoordinator
    private fun notification(): Notification? = Shadows.shadowOf(
        service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).getNotification(2)
    private fun advance() = Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
    private fun startRip() {
        toc = twoTrackDisc()
        launch(true); bind()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_rip); advance(); click(R.id.btn_play)
        assertTrue(owner().ripping)
    }
    private fun assertProgress(total: Int, track: Int) {
        val n = notification()!!
        assertEquals(100, n.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertEquals(total, n.extras.getInt(Notification.EXTRA_PROGRESS))
        assertFalse(n.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        val text = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(text, text.contains("$total%"))
        assertTrue(text, text.contains("$track / 2"))
        assertTrue(n.actions.isNullOrEmpty())
    }

    @Test fun ripHasIndependentChannelIdAndTitleBeforeAnyProgress() {
        startRip()
        try {
            val manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val rip = Shadows.shadowOf(service).lastForegroundNotification!!
            assertNotEquals("playback", rip.channelId)
            assertNotEquals(1, Shadows.shadowOf(service).lastForegroundNotificationId)
            assertEquals("Open2352 抓轨服务", rip.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
            assertEquals("抓轨服务", manager.getNotificationChannel(rip.channelId).name.toString())
            assertEquals("播放服务", manager.getNotificationChannel("playback").name.toString())
            assertTrue(rip.actions.isNullOrEmpty())
            assertNull(Shadows.shadowOf(manager).getNotification(1))
        } finally { handedListener!!.onTerminated(RipSummary(0, 0, true)) }
    }

    @Test fun switchingForegroundIdsRemovesOldNotificationAndRejectsLateRipCallbacks() {
        launch(true); bind()
        val manager = Shadows.shadowOf(service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        assertTrue(service.preparePlayback(true))
        assertEquals("playback", manager.getNotification(1)!!.channelId)
        assertTrue(service.prepareRip(drive, true))
        val ripId = Shadows.shadowOf(service).lastForegroundNotificationId
        assertNotEquals(1, ripId)
        assertNull("Old playback notification must be removed after successful rip promotion", manager.getNotification(1))
        assertNotNull(manager.getNotification(ripId))
        assertTrue(service.borrowDriveForRip(drive))
        service.updateRipProgress(drive, 1, 1, 45)
        service.releaseRipDrive(drive)
        assertTrue(service.preparePlayback(true))
        service.updateRipProgress(drive, 1, 1, 99)
        service.clearRipProgress(drive)
        service.releaseRipDrive(drive)
        advance()
        assertNull("Pending or late rip callbacks must not resurrect its notification", manager.getNotification(ripId))
        val playback = manager.getNotification(1)!!
        assertEquals("playback", playback.channelId)
        assertEquals(3, playback.actions.size)
        assertEquals(0, playback.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertFalse(Shadows.shadowOf(service).isForegroundStopped)
    }

    @Test fun destructionRemovesRipNotificationDespiteOutstandingWorkerLease() {
        startRip()
        val listener = handedListener!!
        val manager = Shadows.shadowOf(service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
        val ripId = Shadows.shadowOf(service).lastForegroundNotificationId
        listener.onTrackProgress(0, 50, 25)
        serviceController!!.destroy(); serviceController = null
        advance()
        assertNull("Destroy must remove the foreground notification even before worker termination", manager.getNotification(ripId))
        listener.onTerminated(RipSummary(0, 0, true))
        advance()
        assertNull(manager.getNotification(ripId))
        assertNull(manager.getNotification(1))
    }

    @Test fun detachedActivityStillUpdatesTotalAndCurrentTrack() {
        startRip()
        val listener = handedListener!!
        try {
            activity.onRetainNonConfigurationInstance(); destroy()
            listener.onTrackStart(1, 2)
            listener.onTrackProgress(1, 50, 63)
            advance()
            assertProgress(63, 2)
        } finally { listener.onTerminated(RipSummary(0, 0, true)) }
    }

    @Test fun burstIsCoalescedAndLatestProgressIsEventuallyPublished() {
        startRip()
        val listener = handedListener!!
        try {
            listener.onTrackStart(0, 2)
            listener.onTrackProgress(0, 20, 10)
            advance()
            assertProgress(10, 1)
            val before = notification()
            for (percent in 11..40) listener.onTrackProgress(0, percent, percent)
            assertSame("A callback burst must not issue notification updates", before, notification())
            advance()
            assertProgress(40, 1)
        } finally { listener.onTerminated(RipSummary(0, 0, true)) }
    }

    @Test fun cancellationClearsProgressWhileKeepingLeaseUntilWorkerTermination() {
        startRip()
        val listener = handedListener!!
        listener.onTrackProgress(0, 50, 25); advance()
        assertProgress(25, 1)
        listener.onTrackProgress(1, 75, 80)
        owner().cancelSession()
        assertTrue(service.ripDriveOccupied)
        assertEquals(0, notification()!!.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        listener.onTrackProgress(1, 99, 99); advance()
        assertEquals(0, notification()!!.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        listener.onTerminated(RipSummary(0, 0, true)); advance()
        assertNull(notification())
    }

    @Test fun completionDropsPendingRefreshAndDoesNotResurrectNotification() {
        startRip()
        val listener = handedListener!!
        listener.onTrackProgress(0, 50, 25); advance()
        assertProgress(25, 1)
        listener.onTrackProgress(1, 100, 100)
        listener.onAllDone(2, 0)
        assertEquals(0, notification()!!.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        listener.onTerminated(RipSummary(2, 0, false)); advance()
        assertNull(notification())
    }

    @Test fun stopButtonClearsProgressWithoutEndingForegroundLeaseEarly() {
        startRip()
        val listener = handedListener!!
        try {
            listener.onTrackProgress(0, 50, 25); advance()
            assertProgress(25, 1)
            assertTrue(owner().stopPressed())
            advance()
            assertTrue(service.ripDriveOccupied)
            assertFalse(Shadows.shadowOf(service).isForegroundStopped)
            assertEquals(0, notification()!!.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        } finally { listener.onTerminated(RipSummary(0, 0, true)) }
    }

    @Test fun blockedExtractionClearsPendingProgress() {
        startRip()
        val listener = handedListener!!
        try {
            listener.onTrackProgress(0, 50, 25); advance()
            assertProgress(25, 1)
            listener.onTrackProgress(1, 80, 90)
            listener.onBlocked(org.open2352.player.rip.secure.TrackQualityReport(2, 12, 0, 0, 1))
            advance()
            assertEquals(0, notification()!!.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
            assertTrue(service.ripDriveOccupied)
        } finally { listener.onTerminated(RipSummary(0, 1, false)) }
    }

    @Test @Config(sdk = [37]) fun deniedNotificationPermissionDoesNotBlockProgressOrRipOwnership() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        startRip()
        val listener = handedListener!!
        try {
            listener.onTrackProgress(0, 50, 25); advance()
            assertTrue(service.ripDriveOccupied)
            assertFalse(Shadows.shadowOf(service).isForegroundStopped)
            // Platform decides drawer visibility; service must still supply a valid FGS notification.
            assertProgress(25, 1)
        } finally { listener.onTerminated(RipSummary(0, 0, true)) }
    }

    @Test fun errorTerminationAndNewSessionCannotReuseOldProgress() {
        startRip()
        val old = handedListener!!
        old.onTrackProgress(0, 60, 30); advance()
        assertProgress(30, 1)
        old.onTrackProgress(1, 99, 99)
        old.onTerminated(RipSummary(0, 1, false)); advance()
        assertNull(notification())
        owner().cancelSession()
        click(R.id.btn_rip); advance(); click(R.id.btn_play)
        val replacement = handedListener!!
        assertNotSame(old, replacement)
        try {
            old.onTrackProgress(1, 100, 100)
            replacement.onTrackStart(0, 2); advance()
            assertProgress(0, 1)
        } finally { replacement.onTerminated(RipSummary(0, 0, true)) }
    }
}
