package org.open2352.player.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.rip.RipSummary
import org.robolectric.*
import org.robolectric.annotation.*
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class,
    MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class,
    MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class PlatformLifecycleTest : MainActivityFixture() {
    private fun startRip() {
        launch(true); bind()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_rip)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        click(R.id.btn_play)
        assertEquals(1, ripStarts)
    }

    @Test @Config(sdk = [31, 33, 35, 37]) fun visiblePlaybackPromotesAndStoppingForRipDemotesWithoutReleasingLoan() {
        launch(true); bind()
        assertFalse(service.preparePlayback(false))
        click(R.id.btn_play)
        assertNotNull(Shadows.shadowOf(service).lastForegroundNotification)
        assertEquals("play", commands.last())
        service.onState(CdPlayer.STATE_PLAYING)
        service.onState(CdPlayer.STATE_READY)
        assertTrue(Shadows.shadowOf(service).isForegroundStopped)
        click(R.id.btn_rip)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        click(R.id.btn_play)
        assertEquals(1, ripStarts)
        assertFalse(service.preparePlayback(true))
        service.onState(CdPlayer.STATE_READY)
        assertEquals(0, releases)
        service.connectDevice(device)
        assertEquals("reconnect must not steal loan", 1, connects)
        handedListener!!.onTerminated(RipSummary(0, 0, true))
        assertEquals(0, releases)
    }

    @Test fun outputPickerStopPreservesUnstartedRipSelectionMode() {
        launch(true); bind()
        click(R.id.btn_rip)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        val coordinator = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.ripping.RipCoordinator
        assertTrue(coordinator.ripMode)
        controller!!.pause().stop()
        assertTrue("folder picker must be able to continue selected job", coordinator.ripMode)
        assertEquals(0, ripCancels)
        controller!!.start().resume()
    }

    @Test fun actionableNextStillPromotesAndDeliversExactlyNextNotPlay() {
        toc = twoTrackDisc(); currentTrackIndex = 0
        launch(true); bind()
        click(R.id.btn_next)
        assertEquals(listOf("next"), commands)
        assertNotNull(Shadows.shadowOf(service).lastForegroundNotification)
    }

    @Test fun nonPlayableStateCannotCreateFakePlaybackForeground() {
        launch(true); bind()
        state = CdPlayer.STATE_NO_DISC
        assertFalse(service.preparePlayback(true))
        assertNull(Shadows.shadowOf(service).lastForegroundNotification)
    }

    @Test fun activityStopKeepsServiceOwnedRipAndLeaseUntilTermination() {
        startRip(); val completion = handedListener!!
        controller!!.pause().stop()
        // Ripping is owned by PlayerService; leaving/recreating the UI must not cancel it.
        assertEquals(0, ripCancels); assertEquals(0, releases)
        // Service teardown cancels, yet the loan is held until the worker actually terminates.
        serviceController!!.destroy(); serviceController = null
        assertEquals(1, ripCancels); assertEquals(0, releases)
        completion.onTerminated(RipSummary(0, 0, true))
        assertEquals(1, releases)
        controller!!.start().resume()
    }

    @Test fun idleBoundServiceNeverClaimsMediaPlaybackForeground() {
        assertNull(Shadows.shadowOf(service).lastForegroundNotification)
        assertEquals(android.app.Service.START_NOT_STICKY, service.onStartCommand(null, 0, 1))
        assertNull(Shadows.shadowOf(service).lastForegroundNotification)
    }

    @Test fun destroyedBindingAndServiceDeferReleaseUntilOriginalWorkerTerminatesOnce() {
        startRip()
        val original = service.getPlayer()
        val completion = handedListener!!
        destroy()
        serviceController!!.destroy(); serviceController = null
        assertEquals(1, ripCancels)
        assertEquals("worker still reading original Drive", 0, releases)
        assertSame(original, service.getPlayer())
        completion.onTerminated(RipSummary(0, 0, true))
        assertEquals(1, releases)
        assertNull(service.getPlayer())
        completion.onTerminated(RipSummary(0, 0, true))
        assertEquals(1, releases)
    }

    @Test fun unrelatedAttachAndDetachCannotHideConnectedLoanDeviceRemoval() {
        startRip(); val completion = handedListener!!
        val original = service.getPlayer()
        val other = usb("other-loan-device")
        val manager = activity.getSystemService(android.content.Context.USB_SERVICE) as android.hardware.usb.UsbManager
        Shadows.shadowOf(manager).addOrUpdateUsbDevice(other, true)
        attach(other); detach(other)
        assertSame(original, service.getPlayer())
        assertEquals(0, ripCancels); assertEquals(0, releases)
        detach(device)
        assertEquals(1, ripCancels); assertEquals(0, releases)
        assertSame("Detached loan remains owned until worker termination", original, service.getPlayer())
        completion.onTerminated(RipSummary(0, 0, true))
        assertEquals(1, releases)
        assertNull(service.getPlayer())
    }

    @Test fun detachInvalidatesImmediatelyAndLateTerminationCannotReleaseNewPlayer() {
        startRip(); val oldCompletion = handedListener!!
        val original = service.getPlayer()
        detach(device)
        assertEquals(1, ripCancels); assertEquals(0, releases)
        attach(device)
        assertSame("Reconnect cannot reopen while old rip owns backend", original, service.getPlayer())
        oldCompletion.onTerminated(RipSummary(0, 0, true))
        assertEquals(1, releases)
        attach(device)
        val replacement = service.getPlayer()
        assertNotNull(replacement)
        val message = activity.findViewById<android.widget.TextView>(R.id.toast).text.toString()
        engineListeners.first().onError("old generation")
        engineListeners.first().onTrackList(null)
        engineListeners.first().onState(CdPlayer.STATE_ERROR)
        assertEquals(message, activity.findViewById<android.widget.TextView>(R.id.toast).text.toString())
        oldCompletion.onTerminated(RipSummary(0, 0, true))
        assertSame(replacement, service.getPlayer()); assertEquals(1, releases)
    }

    @Test @Config(sdk = [33, 35, 37]) fun deniedNotificationsDoNotDenyUsbOrRip() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        launch(true); bind()
        activity.onRequestPermissionsResult(1004, arrayOf(Manifest.permission.POST_NOTIFICATIONS),
            intArrayOf(PackageManager.PERMISSION_DENIED))
        assertEquals(1, connects)
        click(R.id.btn_rip)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        click(R.id.btn_play)
        assertEquals(1, ripStarts); assertEquals(0, ripCancels)
        val request = Shadows.shadowOf(activity).lastRequestedPermission
        assertNotNull(request)
        assertEquals(1004, request.requestCode)
        assertArrayEquals(arrayOf(Manifest.permission.POST_NOTIFICATIONS), request.requestedPermissions)
        handedListener!!.onTerminated(RipSummary(0, 0, true))
    }
}
