package org.open2352.player.ui

import android.content.ComponentName
import android.content.Intent
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.rip.RipEngine
import org.open2352.player.rip.RipSummary
import org.open2352.player.scsi.Drive
import org.open2352.player.ui.connection.PlaybackServiceBinding
import org.robolectric.*
import org.robolectric.annotation.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Real service, binding and rip worker; only engine USB ownership and USB read are doubled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class])
@LooperMode(LooperMode.Mode.PAUSED)
class ServiceLeaseReadTest : MainActivityFixture() {
    // The engine listener routes events into PlayerService, not out to the UI.
    private val uiListener = object : org.open2352.player.engine.CdPlayer.Listener {
        override fun onState(state: Int) = Unit
        override fun onTrackList(toc: org.open2352.player.scsi.Toc?) = Unit
        override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) = Unit
        override fun onTrackChanged(trackIndex: Int) = Unit
        override fun onError(message: String?) = Unit
    }

    @org.junit.Before fun authorizedUsbForLease() {
        grant()
        // Real-engine handoff tests inject a player without invoking physical connect.
        PlayerService::class.java.getDeclaredField("connectedDevice")
            .apply { isAccessible = true }.set(service, device)
    }

    @Test @Config(sdk = [31]) fun ripConnectedForegroundSurvivesReadyDetachAndWrongReleaseUntilMatchingTerminal() {
        service.connectDevice(device)
        assertTrue(service.borrowDriveForRip(drive))
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
        val manager = service.getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        val note = Shadows.shadowOf(manager).getNotification(2)!!
        assertTrue(note.flags and android.app.Notification.FLAG_ONGOING_EVENT != 0)
        assertTrue(note.extras.getCharSequence(android.app.Notification.EXTRA_TEXT).toString().contains("抓轨"))
        service.onState(org.open2352.player.engine.CdPlayer.STATE_READY)
        service.deviceDetached()
        service.releaseRipDrive(Drive(null))
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
        assertFalse(Shadows.shadowOf(service).isForegroundStopped)
        service.releaseRipDrive(drive)
        assertTrue(Shadows.shadowOf(service).isForegroundStopped)
    }

    @Test @Config(sdk = [31]) fun missingUsbPermissionRefusesForegroundAndLoanWithoutWakeLock() {
        service.connectDevice(device)
        val manager = service.getSystemService(android.content.Context.USB_SERVICE) as android.hardware.usb.UsbManager
        Shadows.shadowOf(manager).addOrUpdateUsbDevice(device, false)
        assertFalse(service.borrowDriveForRip(drive))
        assertNull(PlayerService::class.java.getDeclaredField("borrowedDrive").apply { isAccessible = true }.get(service))
        assertNull(PlayerService::class.java.getDeclaredField("ripWakeLock").apply { isAccessible = true }.get(service))
        assertNull(Shadows.shadowOf(service).lastForegroundNotification)
    }

    class FailingForegroundService : PlayerService() {
        override fun startForegroundService(intent: Intent): ComponentName? {
            throw SecurityException("foreground denied")
        }
    }
    @Test @Config(sdk = [31]) fun rejectedForegroundPromotionNeverLeaksDriveWakeOrStartedService() {
        val owner = Robolectric.buildService(FailingForegroundService::class.java).create()
        val failed = owner.get()
        try {
            failed.connectDevice(device)
            assertFalse(failed.prepareRip(drive, true))
            assertFalse(failed.borrowDriveForRip(drive))
            assertNull(PlayerService::class.java.getDeclaredField("borrowedDrive").apply { isAccessible = true }.get(failed))
            assertNull(PlayerService::class.java.getDeclaredField("ripWakeLock").apply { isAccessible = true }.get(failed))
            assertTrue(Shadows.shadowOf(failed).isStoppedBySelf)
        } finally { owner.destroy() }
    }

    @Test @Config(sdk = [31]) fun playbackTypeTransitionsToRipThenStopsOnlyAfterRelease() {
        service.connectDevice(device)
        assertTrue(service.preparePlayback(true))
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK, service.foregroundServiceType)
        assertTrue(service.prepareRip(drive, true))
        assertEquals(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE, service.foregroundServiceType)
        service.onState(org.open2352.player.engine.CdPlayer.STATE_READY)
        service.onStartCommand(null, 0, 7)
        assertFalse(Shadows.shadowOf(service).isForegroundStopped)
        assertTrue(service.borrowDriveForRip(drive))
        assertFalse(service.preparePlayback(true))
        service.onDestroy()
        assertFalse("Destroy must not demote a still-running borrowed worker", Shadows.shadowOf(service).isForegroundStopped)
        service.releaseRipDrive(drive)
        assertTrue(Shadows.shadowOf(service).isForegroundStopped)
    }

    @Test fun ripLeaseHoldsCpuOnlyUntilMatchingWorkerRelease() {
        service.connectDevice(device)
        val power = service.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager
        assertTrue(service.borrowDriveForRip(drive))
        val wake = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()
        assertNotNull("Active USB rip must hold a partial CPU wake lock", wake)
        assertTrue(wake.isHeld)
        assertEquals(android.os.PowerManager.PARTIAL_WAKE_LOCK, android.os.PowerManager.WakeLock::class.java.getDeclaredField("mFlags").apply { isAccessible = true }.getInt(wake))
        service.deviceDetached()
        assertTrue("Detached worker must retain CPU until it terminates", wake.isHeld)
        service.releaseRipDrive(Drive(null))
        assertTrue("Unrelated release cannot drop CPU ownership", wake.isHeld)
        service.releaseRipDrive(drive)
        assertFalse(wake.isHeld)
        assertTrue(power.isInteractive)
    }

    @Test fun ripLeaseBindingOutlivesActivityContextCleanup() {
        service.connectDevice(device)
        val app = RuntimeEnvironment.getApplication()
        var activityDestroyed = false
        val activityContext = object : android.content.ContextWrapper(app) {
            override fun unbindService(connection: android.content.ServiceConnection) {
                check(!activityDestroyed) { "Service not registered: Activity already destroyed" }
                super.unbindService(connection)
            }
        }
        val binding = PlaybackServiceBinding(activityContext, { uiListener }, {})
        binding.startAndBind()
        Shadows.shadowOf(app).boundServiceConnections.last().onServiceConnected(
            ComponentName(app, PlayerService::class.java), service.onBind(Intent()))
        assertTrue(binding.borrowDriveForRip(drive))
        binding.onDestroyed()
        activityDestroyed = true
        binding.releaseRipDrive(drive)
        assertTrue(Shadows.shadowOf(app).boundServiceConnections.isEmpty())
    }

    @Test @Config(shadows = []) fun detachDuringBlockedAcquisitionRefusesStaleLoan() {
        val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        val rawDrive = object : Drive(null) { override fun close() {} }
        val callbacks = object : org.open2352.player.engine.CdPlayer.Listener {
            override fun onState(state: Int) {}; override fun onTrackList(toc: org.open2352.player.scsi.Toc?) {}
            override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {}
            override fun onTrackChanged(trackIndex: Int) {}; override fun onError(message: String?) {}
        }
        var closed = 0
        val engine = object : org.open2352.player.engine.CdPlayer(callbacks) {
            override var drive: Drive? = rawDrive
            override var state: Int = STATE_READY
            override fun awaitPlaybackStopped(): Boolean {
                assertFalse(Thread.holdsLock(service)); entered.countDown()
                assertTrue(resume.await(5, TimeUnit.SECONDS)); return true
            }
            override fun release() { closed++ }
        }
        PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }.set(service, engine)
        val accepted = java.util.concurrent.atomic.AtomicBoolean(true)
        val worker = Thread { accepted.set(service.borrowDriveForRip(rawDrive)) }
        worker.start()
        try { assertTrue(entered.await(5, TimeUnit.SECONDS)); service.deviceDetached(); assertEquals(0, closed) }
        finally { resume.countDown() }
        worker.join(5000); assertFalse(worker.isAlive)
        assertFalse("Detach generation must invalidate pending acquisition", accepted.get())
        assertEquals(1, closed)
    }

    @Test fun detachRetainsBorrowedBackendUntilLeaseReturned() {
        service.connectDevice(device)
        assertTrue(service.borrowDriveForRip(drive))
        val old = service.getPlayer()
        service.deviceDetached()
        assertEquals("Detached rip worker still owns backend", 0, releases)
        service.connectDevice(device)
        assertSame(old, service.getPlayer())
        service.releaseRipDrive(drive)
        assertEquals(1, releases)
        assertNull(service.getPlayer())
    }

    @Test fun destroyedBindingDefersUnbindUntilPendingAcquisitionReturns() {
        val entered = CountDownLatch(1); val resume = CountDownLatch(1)
        Engine.handoff = { entered.countDown(); assertTrue(resume.await(5, TimeUnit.SECONDS)); true }
        service.connectDevice(device)
        val context = RuntimeEnvironment.getApplication()
        val binding = PlaybackServiceBinding(context, { uiListener }, {})
        binding.startAndBind()
        val registration = Shadows.shadowOf(context).boundServiceConnections.last()
        registration.onServiceConnected(ComponentName(context, PlayerService::class.java), service.onBind(Intent()))
        binding.setVisible(true)
        var returned: Boolean? = null
        val method = binding.javaClass.methods.first { it.name == "borrowDriveForRipAsync" }
        val callback: (Boolean) -> Unit = { returned = it }
        try {
            method.invoke(binding, drive, callback)
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            binding.onDestroyed()
            assertTrue("Pending lease requires original binding lifetime", Shadows.shadowOf(context).boundServiceConnections.contains(registration))
        } finally { resume.countDown(); Engine.handoff = null }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (returned == null && System.nanoTime() < deadline) { Shadows.shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
        assertEquals(false, returned)
        assertFalse(Shadows.shadowOf(context).boundServiceConnections.contains(registration))
        assertNull(PlayerService::class.java.getDeclaredField("borrowedDrive").apply { isAccessible = true }.get(service))
    }

    @Test fun asynchronousBorrowNeverWaitsOnMainThreadAndReturnsOnMain() {
        val entered = CountDownLatch(1); val unblock = CountDownLatch(1)
        val backend = object : PlayerService() {
            override fun prepareRip(drive: Drive, visible: Boolean): Boolean = true
            override fun borrowDriveForRip(drive: Drive): Boolean {
                assertNotSame(Looper.getMainLooper(), Looper.myLooper())
                entered.countDown(); assertTrue(unblock.await(5, TimeUnit.SECONDS)); return true
            }
            override fun releaseRipDrive(drive: Drive) {}
            override fun preparePlayback(visible: Boolean): Boolean = throw AssertionError("Pending handoff cannot start playback")
            override fun connectDevice(device: android.hardware.usb.UsbDevice?) = throw AssertionError("Pending handoff cannot reconnect")
        }
        val context = RuntimeEnvironment.getApplication()
        val binding = PlaybackServiceBinding(context, { uiListener }, {})
        PlaybackServiceBinding::class.java.getDeclaredField("service").apply { isAccessible = true }.set(binding, backend)
        val method = binding.javaClass.methods.firstOrNull { it.name == "borrowDriveForRipAsync" }
        assertNotNull("Main-thread handoff needs an asynchronous acquisition seam", method)
        var completed = false
        val callback: (Boolean) -> Unit = { assertSame(Looper.getMainLooper(), Looper.myLooper()); assertTrue(it); completed = true }
        try {
            method!!.invoke(binding, drive, callback)
            assertTrue(entered.await(5, TimeUnit.SECONDS)); assertFalse(completed)
            binding.play(); binding.resume(); binding.next(); binding.previous()
            binding.pause(); binding.seekTo(1); binding.eject(); binding.stopPlayback(); binding.connectDevice(device)
        } finally { unblock.countDown() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!completed && System.nanoTime() < deadline) { Shadows.shadowOf(Looper.getMainLooper()).idle(); Thread.yield() }
        assertTrue(completed); binding.releaseRipDrive(drive)
    }

    @Test @Config(sdk = [21, 22, 28]) fun borrowedBindingRejectsEveryPlaybackMutation() {
        service.connectDevice(device)
        val context = RuntimeEnvironment.getApplication()
        val binding = PlaybackServiceBinding(context, { uiListener }, {})
        binding.startAndBind()
        Shadows.shadowOf(context).boundServiceConnections.last().onServiceConnected(
            ComponentName(context, PlayerService::class.java), service.onBind(Intent()))
        binding.setVisible(true)
        assertTrue(binding.borrowDriveForRip(drive))
        commands.clear()
        modes.clear()
        val previousStops = stops
        val previousConnections = connects
        try {
            binding.play(); binding.playTrack(0); binding.resume(); binding.next(); binding.previous()
            binding.pause(); binding.seekTo(1); binding.eject(); binding.stopPlayback()
            binding.setPlayMode(1); binding.connectDevice(device)
            assertTrue("Loan must exclude all playback commands: $commands", commands.isEmpty())
            assertTrue(modes.isEmpty())
            assertEquals(previousStops, stops)
            assertEquals(previousConnections, connects)
        } finally {
            binding.releaseRipDrive(drive)
            binding.onDestroyed()
        }
    }

    // READY is not proof that the previous playback USB operation has completed.
    @Test @Config(shadows = [])
    fun interruptedHandoffCannotBorrowBlockedPlaybackReader() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        val stopped = CountDownLatch(1)
        val rawDrive = object : Drive(null) {
            override fun readCd(lba: Int, sectors: Int): ByteArray {
                entered.countDown()
                assertTrue(resume.await(5, TimeUnit.SECONDS))
                return ByteArray(sectors * 2352)
            }
            override fun close() {}
        }
        val playback = org.open2352.player.engine.CdPlayer(object : org.open2352.player.engine.CdPlayer.Listener {
            override fun onState(state: Int) {}
            override fun onTrackList(toc: org.open2352.player.scsi.Toc?) {}
            override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {}
            override fun onTrackChanged(trackIndex: Int) {}
            override fun onError(message: String?) {}
        })
        fun set(name: String, value: Any?) {
            org.open2352.player.engine.CdPlayer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(playback, value)
        }
        drive = rawDrive
        state = org.open2352.player.engine.CdPlayer.STATE_READY
        set("drive", rawDrive)
        set("state", org.open2352.player.engine.CdPlayer.STATE_READY)
        val reader = Thread({ try { rawDrive.readCd(0, 1) } finally { stopped.countDown() } }, "blocked-playback-reader")
        set("readThread", reader)
        PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }.set(service, playback)
        reader.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            Thread.currentThread().interrupt()
            assertFalse("Interrupted wait must refuse the loan", service.borrowDriveForRip(rawDrive))
            assertTrue(Thread.currentThread().isInterrupted)
            assertEquals(1L, stopped.count)
        } finally {
            Thread.interrupted()
            resume.countDown()
            reader.join(5000)
            assertFalse(reader.isAlive)
            service.releaseRipDrive(rawDrive)
        }
    }

    @Test fun cancellationWhileReadBlockedDefersOriginalReleaseBeyondBindingAndServiceDestroy() {
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        drive = object : Drive(null) {
            override fun setSpeedX(speed: Int) {}
            override fun readCd(lba: Int, sectors: Int): ByteArray {
                entered.countDown()
                assertTrue(resume.await(5, TimeUnit.SECONDS))
                return ByteArray(sectors * 2352)
            }
        }
        service.connectDevice(device)
        val context = RuntimeEnvironment.getApplication()
        val binding = PlaybackServiceBinding(context, { uiListener }, {})
        binding.startAndBind()
        Shadows.shadowOf(context).boundServiceConnections.last().onServiceConnected(
            ComponentName(context, PlayerService::class.java), service.onBind(Intent()))
        assertTrue(binding.borrowDriveForRip(drive))
        var terminations = 0
        val output = File(context.cacheDir, "blocked-read-${System.nanoTime()}").apply { mkdirs() }
        val worker = RipEngine(drive, toc, AlbumMeta.empty(toc), output, object : RipEngine.Listener {
            override fun onTrackStart(index: Int, total: Int) {}
            override fun onTrackProgress(index: Int, trackPercent: Int, totalPercent: Int) {}
            override fun onTrackDone(index: Int, outFile: File?, ok: Boolean, error: String?) {}
            override fun onAllDone(okCount: Int, failCount: Int) {}
            override fun onWarning(message: String?) {}
            override fun onTerminated(summary: RipSummary) {
                terminations++; binding.releaseRipDrive(drive)
            }
        }).apply { setExtractionMode(org.open2352.player.rip.secure.ExtractionMode.FastReadOnly) }
        worker.start()
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            worker.cancel()
            val registration = Shadows.shadowOf(context).boundServiceConnections.last()
            registration.onServiceDisconnected(ComponentName(context, PlayerService::class.java))
            binding.onDestroyed(); binding.onDestroyed()
            assertTrue(Shadows.shadowOf(context).boundServiceConnections.contains(registration))
            registration.onServiceConnected(ComponentName(context, PlayerService::class.java), service.onBind(Intent()))
            assertFalse(binding.bound)
            serviceController!!.destroy(); serviceController = null
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertEquals(0, releases)
            assertEquals(0, terminations)
            assertNotNull(service.getPlayer())
        } finally { resume.countDown() }
        val thread = RipEngine::class.java.getDeclaredField("thread").apply { isAccessible = true }.get(worker) as Thread
        thread.join(5000); assertFalse(thread.isAlive)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, terminations); assertEquals(1, releases)
        assertNull(service.getPlayer())
        assertTrue(Shadows.shadowOf(context).boundServiceConnections.isEmpty())
        binding.releaseRipDrive(drive)
        assertEquals(1, releases)
        output.deleteRecursively()
    }
}
