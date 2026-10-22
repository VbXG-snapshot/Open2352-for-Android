package org.open2352.player.ui

import android.app.*
import android.content.*
import android.hardware.usb.*
import android.os.Looper
import java.lang.reflect.Modifier
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.scsi.Toc
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [PlayerServiceTest.ShadowCdPlayer::class])
class PlayerServiceTest {
    private lateinit var service: PlayerService
    private lateinit var manager: NotificationManager
    companion object {
        private lateinit var activeService: PlayerService
        private val engineEvents = mutableListOf<String>()
        private val engines = mutableListOf<CdPlayer>()
        @Volatile private var releaseEntered: java.util.concurrent.CountDownLatch? = null
        @Volatile private var releaseResume: java.util.concurrent.CountDownLatch? = null
    }
    // Only the hardware/thread-owning engine boundary is replaced; the service remains real.
    @Implements(CdPlayer::class)
    class ShadowCdPlayer {
        @RealObject lateinit var real: CdPlayer
        @Implementation protected fun __constructor__(listener: CdPlayer.Listener?) {
            assertNotNull(listener); engineEvents.add("construct"); engines.add(real)
        }
        @Implementation protected fun setPlaybackReaderFactory(factory: kotlin.jvm.functions.Function3<*, *, *, *>) {
            engineEvents.add("native-playback-configured")
        }
        @Implementation protected fun connect(manager: UsbManager?, device: UsbDevice?) {
            assertNotNull(manager); assertNull(device); engineEvents.add("connect")
        }
        @Implementation protected fun connectAfterRelease(previous: CdPlayer?, manager: UsbManager?, device: UsbDevice?) {
            connect(manager, device)
        }
        // Matches shadowed constructor/release/handoff; real ancestry is tested in CdPlayerTest.
        @Implementation protected fun `bindRetirementDependency$app`(previous: CdPlayer?) { }
        @Implementation protected fun invalidateMedia(drive: org.open2352.player.scsi.Drive) {
            CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }.set(real, null)
        }
        @Implementation protected fun getState(): Int = CdPlayer.STATE_READY
        @Implementation protected fun release() {
            assertFalse("Engine release must not hold service state lock", Thread.holdsLock(activeService))
            engineEvents.add("release")
            releaseEntered?.countDown()
            releaseResume?.let { assertTrue(it.await(5, java.util.concurrent.TimeUnit.SECONDS)) }
        }
    }
    @Before fun create() {
        engineEvents.clear(); engines.clear()
        service = Robolectric.buildService(PlayerService::class.java).create().get()
        activeService = service
        manager = service.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    }
    private fun notification(): Notification? = Shadows.shadowOf(manager).getNotification(1)
    private fun text(resource: Int) {
        assertEquals(service.getString(resource), notification()!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }
    private fun foreground() {
        service.connectDevice(null)
        assertTrue(service.preparePlayback(true))
        val shadow = Shadows.shadowOf(service)
        assertEquals(1, shadow.lastForegroundNotificationId); assertNotNull(shadow.lastForegroundNotification)
        val notification = notification()!!
        assertEquals(service.getString(R.string.notification_title), notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals(android.R.drawable.ic_media_play, notification.icon)
        assertTrue(notification.flags and Notification.FLAG_ONGOING_EVENT != 0); text(R.string.status_ready)
        val intent = Shadows.shadowOf(notification.contentIntent)
        assertEquals(MainActivity::class.java.name, intent.savedIntent.component!!.className)
        assertTrue(intent.flags and PendingIntent.FLAG_UPDATE_CURRENT != 0)
    }
    @Test @Config(sdk = [25]) fun preOForegroundHasNoChannelAndMutableIntent() {
        foreground(); assertEquals(0, Shadows.shadowOf(notification()!!.contentIntent).flags and PendingIntent.FLAG_IMMUTABLE)
    }
    @Test @Config(sdk = [28]) fun oForegroundCreatesLowImportancePlaybackChannel() {
        foreground(); assertEquals("playback", notification()!!.channelId)
        val channel = manager.getNotificationChannel("playback")
        assertNotNull(channel); assertEquals(NotificationManager.IMPORTANCE_LOW, channel.importance)
        assertEquals(service.getString(R.string.notification_channel_name), channel.name)
        assertEquals(0, Shadows.shadowOf(notification()!!.contentIntent).flags and PendingIntent.FLAG_IMMUTABLE)
    }
    @Test @Config(sdk = [31]) fun sForegroundUsesImmutableIntent() {
        foreground(); assertEquals("playback", notification()!!.channelId)
        assertTrue(Shadows.shadowOf(notification()!!.contentIntent).flags and PendingIntent.FLAG_IMMUTABLE != 0)
    }
    @Test fun serviceConfiguresNativePlaybackWithoutLoadingLibraryOnMainThread() {
        service.connectDevice(null)
        assertEquals(listOf("construct", "native-playback-configured", "connect"), engineEvents)
    }
    @Test fun stage3DetachInvalidatesBorrowedMediaBeforeDeferredRelease() {
        service.connectDevice(null)
        val player = service.getPlayer()!!
        val drive = org.open2352.player.scsi.Drive(null)
        val driveField = CdPlayer::class.java.getDeclaredField("drive").apply { isAccessible = true }
        driveField.set(player, drive)
        val speed = CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }
        speed.set(player, org.open2352.player.scsi.DriveSpeedSnapshot(3, 5644, 1411))
        PlayerService::class.java.getDeclaredField("borrowedPlayer").apply { isAccessible = true }.set(service, player)
        PlayerService::class.java.getDeclaredField("borrowedDrive").apply { isAccessible = true }.set(service, drive)
        // Shadowed construction has no engine control monitor; model the invalidation boundary.
        service.deviceDetached()
        assertNull("Detach clears evidence even when backend closure is deferred", speed.get(player))
        assertFalse(engineEvents.contains("release"))
    }
    @Test fun binderStickyAndDisconnectedNullableRuntimeContract() {
        val binder = service.onBind(null) as PlayerService.LocalBinder
        assertSame(binder, service.onBind(Intent())); assertSame(service, binder.getService())
        assertSame(service, service.LocalBinder().getService())
        assertEquals(Service.START_NOT_STICKY, service.onStartCommand(null, 7, 9))
        assertNull(service.getPlayer()); service.setUiListener(null)
        service.onTrackList(null); service.onError(null)
        assertNull(notification())
    }
    @Test fun publicApiAndBinderRemainSubclassable() {
        assertFalse(Modifier.isFinal(PlayerService::class.java.modifiers))
        assertFalse(Modifier.isStatic(PlayerService.LocalBinder::class.java.modifiers))
        assertFalse(Modifier.isFinal(PlayerService.LocalBinder::class.java.modifiers))
        val getter = PlayerService.LocalBinder::class.java.getMethod("getService")
        assertTrue(Modifier.isPublic(getter.modifiers)); assertFalse(Modifier.isFinal(getter.modifiers))
        for (method in PlayerService::class.java.declaredMethods) {
            if (!Modifier.isPublic(method.modifiers) || method.isSynthetic) continue
            assertFalse(method.name, Modifier.isFinal(method.modifiers))
        }
        // Kotlin overrides still protect subclassability; the Binder remains an inner class.
        val derived = object : PlayerService() { override fun getPlayer(): CdPlayer? = null }
        assertNull(derived.getPlayer())
        val derivedBinder = BinderOwner().DerivedBinder(service)
        assertSame(service, derivedBinder.getService())
    }
    private class BinderOwner : PlayerService() {
        inner class DerivedBinder(private val target: PlayerService) : LocalBinder() {
            override fun getService(): PlayerService = target
        }
    }
    @Test fun stateMappingsNotifyBeforeSynchronousMainThreadListener() {
        val states = intArrayOf(0, 1, 2, 3, 4, 5, 6, 7, 999)
        val resources = intArrayOf(R.string.status_idle, R.string.status_connecting, R.string.status_reading_toc,
            R.string.status_ready, R.string.status_playing, R.string.status_paused, R.string.status_error,
            R.string.status_no_disc, R.string.status_idle)
        for (index in states.indices) {
            val expectedState = states[index]; val resource = resources[index]; var called = false
            service.setUiListener(object : Listener() {
                override fun onState(state: Int) {
                    assertEquals(expectedState, state)
                    if (notification() != null) text(resource)
                    assertSame(Looper.getMainLooper(), Looper.myLooper()); called = true
                }
            })
            service.onState(expectedState); assertTrue(called)
        }
    }
    @Test fun callbacksForwardSameNullableValuesSynchronouslyAndCanBeCleared() {
        val calls = mutableListOf<String>()
        service.setUiListener(object : Listener() {
            override fun onTrackList(toc: Toc?) { assertNull(toc); calls.add("toc") }
            override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {
                assertEquals(-2, trackIndex); assertEquals(3, secInTrack); assertEquals(4, trackTotalSec); calls.add("progress")
            }
            override fun onTrackChanged(trackIndex: Int) { assertEquals(6, trackIndex); calls.add("track") }
            override fun onError(message: String?) {
                assertNull(message); assertSame(Looper.getMainLooper(), Looper.myLooper())
                assertNull(notification())
                calls.add("error")
            }
        })
        service.onTrackList(null); service.onProgress(-2, 3, 4); service.onTrackChanged(6); service.onError(null)
        assertEquals(listOf("toc", "progress", "track", "error"), calls)
        service.setUiListener(null); service.onTrackList(null); service.onProgress(0, 0, 0); service.onTrackChanged(0); service.onError("x")
        assertEquals(4, calls.size)
    }
    @Test fun detachDuringBlockedReconnectCannotPublishReplacement() {
        service.connectDevice(null)
        val entered = java.util.concurrent.CountDownLatch(1)
        val resume = java.util.concurrent.CountDownLatch(1)
        releaseEntered = entered; releaseResume = resume
        val failure = java.util.concurrent.atomic.AtomicReference<Throwable>()
        val connecting = Thread { try { service.connectDevice(null) } catch (t: Throwable) { failure.set(t) } }
        connecting.start()
        try { assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)); service.deviceDetached() }
        finally { resume.countDown(); releaseEntered = null; releaseResume = null }
        connecting.join(5000); assertFalse(connecting.isAlive)
        failure.get()?.let { throw AssertionError(it) }
        assertNull("Obsolete reconnect must not resurrect detached service", service.getPlayer())
        assertEquals(1, engines.size)
    }

    @Test fun reconnectReleasesBeforeConstructAndConnectAndDetachClearsEngine() {
        service.connectDevice(null); val first = service.getPlayer(); assertSame(engines[0], first)
        service.connectDevice(null); assertNotSame(first, service.getPlayer())
        assertEquals(listOf("construct", "native-playback-configured", "connect", "release", "construct", "native-playback-configured", "connect"), engineEvents)
        service.deviceDetached(); assertNull(service.getPlayer()); assertNull(notification())
        assertEquals("release", engineEvents[7]); service.deviceDetached(); assertEquals(8, engineEvents.size)
    }
    @Test fun destructionReleasesBeforeStoppingForegroundAndClearsEngine() {
        service.connectDevice(null); service.onDestroy(); assertNull(service.getPlayer())
        assertEquals(listOf("construct", "native-playback-configured", "connect", "release"), engineEvents)
        assertTrue(Shadows.shadowOf(service).isStoppedBySelf || Shadows.shadowOf(service).isForegroundStopped)
        assertNull(notification()); service.onDestroy(); assertEquals(4, engineEvents.size)
    }
    private open class Listener : CdPlayer.Listener {
        override fun onState(state: Int) { }
        override fun onTrackList(toc: Toc?) { }
        override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) { }
        override fun onTrackChanged(trackIndex: Int) { }
        override fun onError(message: String?) { }
    }
}
