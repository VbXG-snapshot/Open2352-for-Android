package org.open2352.player.ui

import android.Manifest
import android.os.Looper
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.rip.RipSummary
import org.open2352.player.ui.ripping.RipCoordinator
import org.robolectric.*
import org.robolectric.annotation.*
import java.util.concurrent.TimeUnit

/** Real Activity lifecycle, coordinator, binding, service and row renderer; USB worker boundary doubled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 37], shadows = [MainActivityFixture.Engine::class,
    MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class,
    MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class BackgroundRipLifecycleTest : MainActivityFixture() {
    @org.junit.Before fun actualBatteryExemptionForBackgroundLifecycle() {
        val app = RuntimeEnvironment.getApplication()
        val power = app.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        Shadows.shadowOf(power).setIgnoringBatteryOptimizations(app.packageName, true)
    }

    private fun owner() = MainActivity::class.java.getDeclaredField("ripCoordinator")
        .apply { isAccessible = true }.get(activity) as RipCoordinator
    private fun row() = list().adapter.getItem(0) as TrackAdapter.Row
    private fun startRip() {
        launch(true); bind()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_rip)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        click(R.id.btn_play)
        assertTrue(owner().ripping)
        handedListener!!.onTrackStart(0, 1)
        handedListener!!.onTrackProgress(0, 25, 25)
    }

    class ThemeActivity : MainActivity() {
        var recreations = 0
        override fun recreate() { recreations++ }
    }

    @Test fun recreationDuringRipKeepsWorkerAndReplaysLatestProgress() {
        startRip()
        val listener = handedListener!!
        val engine = service.getPlayer()
        val offline = org.open2352.player.rip.verification.ctdb.CtdbDirectConsent.shared(activity)
        assertNull(offline.access())
        assertNull(owner().options.ctdbDirect)
        val retained = activity.onRetainNonConfigurationInstance()
        destroy()
        assertEquals("UI destruction must not cancel accepted work", 0, ripCancels)
        listener.onTrackProgress(0, 60, 60)
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create().start().resume(); activity = controller!!.get()
        assertSame(engine, service.getPlayer())
        assertNull(owner().options.ctdbDirect)
        assertFalse(owner().options.verificationEnabled)
        assertNull(offline.access())
        assertEquals(1, connects)
        assertTrue(owner().ripping)
        assertEquals(0.6f, row().frac)
        assertEquals(0.6f, activity.findViewById<BarView>(R.id.seek_bar).getFraction())
        assertFalse(activity.findViewById<View>(R.id.btn_tray).isEnabled)
        listener.onTerminated(RipSummary(0, 0, true))
        assertFalse(owner().driveOccupied)
    }

    @Test fun themeToggleAppliesImmediatelyWhileWorkerOwnsLease() {
        devices.add(device); grant()
        val themeController = Robolectric.buildActivity(ThemeActivity::class.java).create().start().resume()
        @Suppress("UNCHECKED_CAST")
        controller = themeController as org.robolectric.android.controller.ActivityController<MainActivity>
        activity = themeController.get(); bind()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_rip)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        click(R.id.btn_play)
        val listener = handedListener!!
        click(R.id.btn_settings)
        activity.findViewById<View>(R.id.settings_theme).performClick()
        val themeMenu = activity.findViewById<View>(R.id.screen).findViewWithTag<android.widget.ScrollView>("settings-theme-menu")
        (themeMenu.getChildAt(0) as android.widget.LinearLayout).getChildAt(0).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("light", ThemeUtils.loadMode(activity))
        assertEquals(1, (activity as ThemeActivity).recreations)
        assertFalse(text(R.id.toast).contains("抓轨结束后"))
        assertEquals(0, ripCancels)
        listener.onAllDone(1, 0)
        assertEquals("Completion must not recreate again", 1, (activity as ThemeActivity).recreations)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(300, TimeUnit.MILLISECONDS)
        activity.findViewById<View>(R.id.settings_theme).performClick()
        (themeMenu.getChildAt(0) as android.widget.LinearLayout).getChildAt(1).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("dark", ThemeUtils.loadMode(activity))
        controller!!.pause().stop()
        listener.onTerminated(RipSummary(1, 0, false))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals("Background termination must not recreate again", 2, (activity as ThemeActivity).recreations)
        controller!!.start().resume()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(2, (activity as ThemeActivity).recreations)
        assertEquals(0, ripCancels)
    }

    @Test fun usbDetachDuringConfigurationGapCancelsAndReleasesOnlyAfterTermination() {
        startRip()
        val listener = handedListener!!
        activity.onRetainNonConfigurationInstance()
        destroy()
        RuntimeEnvironment.getApplication().sendBroadcast(android.content.Intent(
            android.hardware.usb.UsbManager.ACTION_USB_DEVICE_DETACHED)
            .putExtra(android.hardware.usb.UsbManager.EXTRA_DEVICE, device))
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, ripCancels)
        assertEquals(0, releases)
        listener.onTerminated(RipSummary(0, 0, true))
        assertEquals(1, releases)
    }

    @Test fun readingWithoutAcceptedOutputIsNotLabelledWriting() {
        startRip()
        val listener = handedListener!!
        try {
            listener.onTrackStart(0, 1)
            val rendered = list().adapter.getView(0, null, list())
            assertEquals("读取中", rendered.findViewById<android.widget.TextView>(R.id.track_dur).text.toString())
            listener.onTrackProgress(0, 25, 25)
            list().adapter.getView(0, rendered, list())
            assertEquals("写入中", rendered.findViewById<android.widget.TextView>(R.id.track_dur).text.toString())
        } finally { listener.onTerminated(RipSummary(0, 0, true)) }
    }

    @Test fun ordinaryBackgroundKeepsJobLeaseCallbacksAndVisibleProgressOnReturn() {
        startRip()
        val listener = handedListener!!
        try {
            controller!!.pause().stop()
            assertTrue("Ordinary onStop must not cancel a running extraction", owner().ripping)
            assertEquals(0, ripCancels)
            assertTrue(owner().driveOccupied)
            listener.onTrackProgress(0, 50, 50)
            assertEquals(0.5f, row().frac)
            controller!!.start().resume()
            service.onState(CdPlayer.STATE_READY)
            Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
            assertTrue((list().adapter as TrackAdapter).isRipMode())
            assertEquals(0.5f, activity.findViewById<BarView>(R.id.seek_bar).getFraction())
            val rendered = list().adapter.getView(0, null, list())
            assertEquals(View.VISIBLE, rendered.findViewById<View>(R.id.track_bar_wrap).visibility)
            assertEquals(0.5f, rendered.findViewById<BarView>(R.id.track_bar).getFraction())
            assertFalse(activity.findViewById<View>(R.id.btn_tray).isEnabled)
            assertNotNull("Active rip must retain connected-device foreground ownership", Shadows.shadowOf(service).lastForegroundNotification)
            assertFalse(Shadows.shadowOf(service).isForegroundStopped)
        } finally {
            listener.onTerminated(RipSummary(0, 0, true))
        }
    }

    @Test fun visibleReturnReplaysLatestJobProgressWithoutAnotherWorkerCallback() {
        startRip()
        val listener = handedListener!!
        try {
            controller!!.pause().stop()
            // A renderer reset is not authority to reset the job snapshot.
            activity.findViewById<BarView>(R.id.seek_bar).setFraction(0f)
            controller!!.start().resume()
            assertEquals(0.25f, activity.findViewById<BarView>(R.id.seek_bar).getFraction())
            assertEquals("0:15", text(R.id.elapsed))
            assertEquals("1:00", text(R.id.duration))
        } finally { listener.onTerminated(RipSummary(0, 0, true)) }
    }

    @Test fun realSessionCancellationClearsActiveRowsButHoldsLeaseUntilTermination() {
        startRip()
        val listener = handedListener!!
        owner().cancelSession()
        try {
            assertEquals("Cancelled rows must not remain active/writing", -1f, row().frac)
            assertFalse(owner().ripping)
            assertTrue(owner().driveOccupied)
            listener.onTrackProgress(0, 90, 90)
            assertEquals(-1f, row().frac)
            serviceController!!.destroy(); serviceController = null
            assertEquals("Cancellation cannot close an in-flight worker's drive", 0, releases)
        } finally { listener.onTerminated(RipSummary(0, 0, true)) }
        assertEquals(1, releases)
        assertFalse(owner().driveOccupied)
        listener.onTerminated(RipSummary(0, 0, true))
        assertEquals(1, releases)
    }
}
