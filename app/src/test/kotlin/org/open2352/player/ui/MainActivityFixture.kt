package org.open2352.player.ui

import android.content.*
import android.hardware.usb.*
import android.os.Looper
import android.view.View
import android.widget.ListView
import android.widget.TextView
import org.junit.*
import org.junit.Assert.*
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.meta.*
import org.open2352.player.scsi.*
import org.robolectric.*
import org.robolectric.android.controller.*
import org.robolectric.annotation.*
import org.robolectric.shadow.api.Shadow
import org.robolectric.util.ReflectionHelpers

/** Test-only boundary doubles. Activity/service guards and controlled Binder delivery remain real. */
open class MainActivityFixture {
    var controller: ActivityController<MainActivity>? = null
    var serviceController: ServiceController<PlayerService>? = null
    lateinit var activity: MainActivity
    lateinit var service: PlayerService
    lateinit var device: UsbDevice

    @Before fun resetBoundaries() {
        org.open2352.player.rip.StorageProviderFixture.register()
        val application = RuntimeEnvironment.getApplication()
        val power = application.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        Shadows.shadowOf(power).setIgnoringBatteryOptimizations(application.packageName, true)
        Engine.handoff = null
        Engine.idleProbe = null
        commands.clear()
        modes.clear()
        currentTrackIndex = 0
        positionSeconds = 0
        modeApplied = null
        beforeStop = null
        stopCallback = false
        callbacks.clear()
        engineListeners.clear()
        devices.clear()
        connects = 0
        releases = 0
        stops = 0
        lastStopUptime = 0L
        ripStarts = 0
        ripCancels = 0
        handedDrive = null
        handedToc = null
        handedMeta = null
        handedOutput = null
        handedListener = null
        handedResolver = null
        handedTree = null
        handedTracks = null
        handedSpeed = null
        handedFormat = null
        handedCompress = null
        state = CdPlayer.STATE_READY
        toc = disc()
        drive = Drive(object : ScsiTransport {
            override fun execute(cdb: ByteArray?, dataOut: ByteArray?, dataInLen: Int, timeoutMs: Int): ByteArray? =
                throw AssertionError("No physical drive access permitted")
            override fun resetRecovery() { throw AssertionError("No physical drive recovery permitted") }
            override fun close() { throw AssertionError("Activity must not close service drive") }
        })
        device = usb("characterization-drive")
        serviceController = Robolectric.buildService(PlayerService::class.java).create()
        service = serviceController!!.get()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setUnbindServiceCallsOnServiceDisconnected(false)
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).setComponentNameAndServiceForBindService(
            ComponentName(service, PlayerService::class.java), service.onBind(Intent()))
    }
    @After fun cleanup() {
        if (controller != null) destroy()
        serviceController?.destroy()
    }
    fun launch(permitted: Boolean) {
        devices.add(device)
        if (permitted) grant()
        controller = Robolectric.buildActivity(MainActivity::class.java).create().start().resume()
        activity = controller!!.get()
    }
    fun bind() {
        val connections = Shadows.shadowOf(RuntimeEnvironment.getApplication()).boundServiceConnections
        connections.last().onServiceConnected(ComponentName(activity, PlayerService::class.java), service.onBind(Intent()))
        controller!!.visible()
    }
    fun destroy() {
        controller!!.pause().stop().destroy()
        controller = null
    }
    fun grant() {
        val manager = RuntimeEnvironment.getApplication().getSystemService(Context.USB_SERVICE) as UsbManager
        Shadows.shadowOf(manager).addOrUpdateUsbDevice(device, true)
    }
    fun permission(granted: Boolean) {
        broadcast(
            Intent("org.open2352.player.action.USB_PERMISSION")
                .putExtra(UsbManager.EXTRA_DEVICE, device)
                .putExtra(UsbManager.EXTRA_PERMISSION_GRANTED, granted)
        )
    }

    fun attach(device: UsbDevice) {
        broadcast(Intent(UsbManager.ACTION_USB_DEVICE_ATTACHED).putExtra(UsbManager.EXTRA_DEVICE, device))
    }

    fun detach(device: UsbDevice) {
        broadcast(Intent(UsbManager.ACTION_USB_DEVICE_DETACHED).putExtra(UsbManager.EXTRA_DEVICE, device))
    }
    fun broadcast(intent: Intent) {
        activity.sendBroadcast(intent)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
    }
    fun click(id: Int) {
        assertTrue(activity.findViewById<View>(id).performClick())
        if (Engine.handoff == null) awaitHandoff()
    }
    fun awaitHandoff() {
        val binding = MainActivity::class.java.declaredFields.firstOrNull {
            it.type == org.open2352.player.ui.connection.PlaybackServiceBinding::class.java
        }?.apply { isAccessible = true }?.get(activity) ?: return
        val pending = binding.javaClass.getDeclaredField("acquisitionPending").apply { isAccessible = true }
        val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5)
        while (pending.getBoolean(binding) && System.nanoTime() < deadline) {
            Shadows.shadowOf(Looper.getMainLooper()).idle(); Thread.yield()
        }
        assertFalse("Async handoff deadline", pending.getBoolean(binding))
    }

    // PlaybackScreen now shows a platform Toast instead of writing the legacy overlay.
    fun text(id: Int): String = if (id == R.id.toast) {
        org.robolectric.shadows.ShadowToast.getTextOfLatestToast()?.toString().orEmpty()
    } else activity.findViewById<TextView>(id).text.toString()
    fun list(): ListView = activity.findViewById(R.id.track_list)
    fun albumSession(): org.open2352.player.ui.album.DiscAlbumSession =
        MainActivity::class.java.getDeclaredField("albumSession").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.album.DiscAlbumSession
    fun deliver(index: Int, album: String) {
        val meta = AlbumMeta.empty(toc)
        meta.album = album
        callbacks[index].onResult(meta)
    }
    companion object {
        lateinit var toc: Toc
        lateinit var drive: Drive
        var currentTrackIndex = 0
        var positionSeconds = 0
        var modeApplied: (() -> Unit)? = null
        var beforeStop: (() -> Unit)? = null
        var stopCallback = false
        fun twoTrackDisc(): Toc = Toc.parse(byteArrayOf(
            0, 26, 1, 2,
            0, 0, 1, 0, 0, 0, 0, 0,
            0, 0, 2, 0, 0, 0, 8, 202.toByte(),
            0, 0, 0xaa.toByte(), 0, 0, 0, 26, 94
        ))
        val engineListeners = mutableListOf<CdPlayer.Listener>()
        val commands = mutableListOf<String>()
        val modes = mutableListOf<Int>()
        var state = 0
        var connects = 0
        var releases = 0
        var stops = 0
        var lastStopUptime = 0L
        var ripStarts = 0
        var ripCancels = 0
        var handedDrive: Drive? = null
        var handedToc: Toc? = null
        var handedMeta: AlbumMeta? = null
        var handedOutput: java.io.File? = null
        var handedListener: org.open2352.player.rip.RipEngine.Listener? = null
        var handedResolver: ContentResolver? = null
        var handedTree: android.net.Uri? = null
        var handedTracks: IntArray? = null
        var handedSpeed: Int? = null
        var handedFormat: String? = null
        var handedCompress: Int? = null
        val callbacks = mutableListOf<MetaProvider.Callback>()
        val devices = mutableListOf<UsbDevice>()
        fun usb(name: String): UsbDevice = Shadow.newInstanceOf(UsbDevice::class.java).also { device ->
            ReflectionHelpers.setField(device, "mName", name)
        }
        fun disc(): Toc = Toc.parse(byteArrayOf(0, 18, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, 0xaa.toByte(), 0, 0, 0, 17, 148.toByte()))
    }
    // Replace only the physical drive/writer/thread boundary; Activity settings and callbacks remain real.
    @Implements(org.open2352.player.rip.RipEngine::class)
    class Ripper {
        @Implementation
        protected fun __constructor__(
            drive: Drive?,
            toc: Toc?,
            meta: AlbumMeta?,
            output: java.io.File,
            listener: org.open2352.player.rip.RipEngine.Listener?
        ) {
            handedDrive = drive
            handedToc = toc
            handedMeta = meta
            handedOutput = output
            handedListener = listener
            assertNotNull(meta)
            assertTrue(output.isDirectory)
            assertNotNull(listener)
        }
        @Implementation protected fun setOutputJob(job: org.open2352.player.rip.RipOutputJob) {}
        @Implementation protected fun setCoverFolder(resolver: ContentResolver?, tree: android.net.Uri?) {
            handedResolver = resolver
            handedTree = tree
        }
        @Implementation protected fun setTrackFilter(indexes: IntArray?) {
            handedTracks = indexes?.clone()
            assertNotNull(indexes)
        }
        @Implementation
        protected fun setRipSpeedX(speed: Int) {
            handedSpeed = speed
        }

        @Implementation
        protected fun setFormat(format: String?) {
            handedFormat = format
        }

        @Implementation
        protected fun setCompressLevel(level: Int) {
            handedCompress = level
        }

        @Implementation
        protected fun start() {
            ripStarts++
        }

        @Implementation
        protected fun cancel() {
            ripCancels++
        }
    }
    // Kotlin calls the companion instance; this shadow method is intentionally not static.
    @Implements(className = "org.open2352.player.usb.UsbCdDevice\$Companion", isInAndroidSdk = false)
    class Devices {
        @Implementation protected fun find(manager: UsbManager?): List<UsbDevice> = ArrayList(devices)
    }
    @Implements(MetaProvider::class)
    class Metadata {
        @Implementation protected fun __constructor__(context: Context?) { }
        @Implementation protected fun lookupAsync(disc: Toc?, callback: MetaProvider.Callback) { callbacks.add(callback) }
        @Implementation protected fun lookupReportAsync(disc: Toc, bypassCache: Boolean,
            callback: (org.open2352.player.meta.MetadataResult) -> Unit) {
            callbacks.add(object : MetaProvider.Callback {
                override fun onResult(meta: AlbumMeta?) { callback(org.open2352.player.meta.MetadataResult(meta,
                    org.open2352.player.meta.MetadataReport("test-disc", bypassCache))) }
                override fun onError(message: String?) {
                    val report = org.open2352.player.meta.MetadataReport("test-disc", bypassCache)
                    report.failures.add(org.open2352.player.meta.MetadataFailure("test", "专辑标签",
                        org.open2352.player.meta.FailureKind.OTHER, message.orEmpty()))
                    callback(org.open2352.player.meta.MetadataResult(null, report))
                }
            })
        }
    }
    @Implements(CdPlayer::class)
    class Engine {
        companion object {
            @Volatile var handoff: (() -> Boolean)? = null
            var idleProbe: (((Any) -> Unit) -> Unit)? = null
        }
        @Implementation protected fun `requestIdleSession$app`(expected: Toc, revision: Long,
            complete: (Any) -> Unit): Boolean {
            val request = idleProbe ?: return false
            val field = CdPlayer::class.java.getDeclaredField("idleSessionWorker").apply { isAccessible = true }
            field.set(real, Thread())
            request { proof -> field.set(real, null); complete(proof) }
            return true
        }
        @Implementation protected fun awaitPlaybackStopped(): Boolean = handoff?.invoke() ?: !Thread.currentThread().isInterrupted
        private lateinit var listener: CdPlayer.Listener
        @Implementation protected fun __constructor__(listener: CdPlayer.Listener) {
            this.listener = listener; engineListeners.add(listener)
        }
        @Implementation protected fun connect(manager: UsbManager?, device: UsbDevice?) {
            connects++
            listener.onTrackList(toc)
            listener.onState(state)
        }
        // Constructor shadow owns the mocked lifecycle; no real engine monitors are initialized.
        @Implementation protected fun `bindRetirementDependency$app`(previous: CdPlayer?) { }
        @RealObject lateinit var real: CdPlayer
        @Implementation protected fun invalidateMedia(drive: Drive) {
            CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }.set(real, null)
        }
        @Implementation protected fun release() { releases++ }
        @Implementation protected fun connectAfterRelease(previous: CdPlayer?, manager: UsbManager?, device: UsbDevice?) {
            connect(manager, device)
        }
        @Implementation protected fun getToc(): Toc = toc
        @Implementation protected fun getDrive(): Drive = drive
        @Implementation protected fun getState(): Int = state
        @Implementation protected fun getCurrentTrackIndex(): Int = currentTrackIndex
        @Implementation protected fun getPositionSeconds(): Int = positionSeconds
        @Implementation protected fun setPlayMode(mode: Int) {
            modes.add(mode)
            modeApplied?.invoke()
        }
        @Implementation
        protected fun play() {
            commands.add("play")
        }

        @Implementation
        protected fun pause() {
            commands.add("pause")
        }

        @Implementation
        protected fun resume() {
            commands.add("resume")
        }

        @Implementation
        protected fun prev() {
            commands.add("previous")
        }

        @Implementation
        protected fun next() {
            commands.add("next")
        }

        @Implementation
        protected fun playTrack(index: Int) {
            commands.add("track:$index")
        }

        @Implementation
        protected fun seekTo(seconds: Int) {
            commands.add("seek:$seconds")
        }

        @Implementation
        protected fun eject() {
            commands.add("eject")
        }
        @Implementation protected fun stopPlayback() {
            beforeStop?.invoke()
            stops++
            lastStopUptime = android.os.SystemClock.uptimeMillis()
            state = CdPlayer.STATE_READY
            if (stopCallback) listener.onState(state)
        }
    }
}
