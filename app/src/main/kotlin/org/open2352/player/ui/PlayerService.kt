package org.open2352.player.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.scsi.Toc

/**
 * 持有 CdPlayer 引擎；用户播放使用 mediaPlayback，抓轨租约使用 connectedDevice 前台服务，
 * 并把引擎回调转发给绑定的 Activity（bind 方式，不用 AIDL）。
 * 引擎回调已在主线程，转发时无需再切线程。
 */
open class PlayerService : Service(), CdPlayer.Listener {
    private val binder: IBinder = LocalBinder()
    private var player: CdPlayer? = null
    /** Retains retirement even after detach clears the public player identity. */
    private var retiringPlayer: CdPlayer? = null
    private var uiListener: CdPlayer.Listener? = null
    private lateinit var notificationManager: NotificationManager
    private var foreground = false
    private var foregroundNotificationId: Int? = null
    @Volatile private var destroyed = false
    @Volatile private var generation = 0
    private var borrowedPlayer: CdPlayer? = null
    private var borrowedDrive: org.open2352.player.scsi.Drive? = null
    private var releasePending = false
    private var ripWakeLock: android.os.PowerManager.WakeLock? = null
    private var connectedDevice: UsbDevice? = null
    private var ripForegroundDrive: org.open2352.player.scsi.Drive? = null
    private var playbackForeground = false
    private data class RipProgress(val trackNumber: Int, val trackCount: Int, val totalPercent: Int)
    private var ripProgress: RipProgress? = null
    private var ripProgressRefreshPending = false
    private val ripProgressRefresh = Runnable {
        synchronized(this) {
            ripProgressRefreshPending = false
            if (!destroyed && ripProgress != null && ripDriveOccupied) refreshNotification()
        }
    }

    /** Called by the retained rip binding, never by an Activity renderer. */
    @Synchronized
    open fun updateRipProgress(drive: org.open2352.player.scsi.Drive,
        trackNumber: Int, trackCount: Int, totalPercent: Int) {
        if (destroyed || borrowedDrive !== drive || trackCount <= 0) return
        val progress = RipProgress(trackNumber.coerceIn(1, trackCount), trackCount, totalPercent.coerceIn(0, 100))
        if (ripProgress == progress) return
        ripProgress = progress
        // Coalesce bursts, retaining the latest value even if no further callback arrives.
        if (!ripProgressRefreshPending) {
            ripProgressRefreshPending = true
            mainHandler.postDelayed(ripProgressRefresh, 500L)
        }
    }

    @Synchronized
    open fun clearRipProgress(drive: org.open2352.player.scsi.Drive) {
        if (borrowedDrive !== drive && ripForegroundDrive !== drive) return
        resetRipProgress()
        if (!destroyed) refreshNotification()
    }

    /** Caller holds the service monitor when a worker can release the loan. */
    private fun resetRipProgress() {
        mainHandler.removeCallbacks(ripProgressRefresh)
        ripProgressRefreshPending = false
        ripProgress = null
    }
    private var ripCoordinator: org.open2352.player.ui.ripping.RipCoordinator? = null
    private var media: org.open2352.player.ui.media.MediaSessionBridge? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    internal open val mediaBridge: org.open2352.player.ui.media.MediaSessionBridge? get() = media
    /** Same gates as the on-screen buttons; background starts still require an existing playback FGS. */
    private val mediaCommands = object : org.open2352.player.ui.media.MediaSessionBridge.Commands {
        private fun engine(): CdPlayer? = if (ripDriveOccupied || borrowedPlayer != null) null else player
        override fun play() { val p = engine() ?: return; if (preparePlayback(false)) p.play() }
        override fun pause() { engine()?.pause() }
        override fun playPause() {
            val p = engine() ?: return
            if (p.state == CdPlayer.STATE_PLAYING) p.pause() else play()
        }
        override fun next() {
            val p = engine() ?: return
            val toc = p.toc ?: return
            if (p.getPlayMode() != CdPlayer.MODE_SHUFFLE && p.currentTrackIndex >= toc.trackCount() - 1) return
            if (preparePlayback(false)) p.next()
        }
        override fun previous() { val p = engine() ?: return; if (preparePlayback(false)) p.prev() }
        override fun seekTo(seconds: Int) { engine()?.seekTo(seconds) }
        override fun stop() { ripCoordinator?.cancelDeferredStart(); engine()?.pause() }
    }

    open fun setNowPlaying(meta: org.open2352.player.ui.media.NowPlayingMeta?) {
        media?.setMeta(meta)
        syncMedia()
        refreshNotification()
    }

    /** Reads engine position (engine `ctrl` lock): never call while holding this service's monitor. */
    private fun syncMedia(toc: Toc? = player?.toc) {
        // Bridge state is main-thread confined; rip handoff workers re-read fresh state on main.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            mainHandler.post { syncMedia() }
            return
        }
        val ripping = ripDriveOccupied
        // A lent engine belongs to the rip worker; the session is inactive, so never touch its locks.
        val p = if (ripping) null else player
        media?.update(p?.state ?: player?.state ?: CdPlayer.STATE_IDLE, toc, p?.currentTrackIndex ?: -1,
            p?.positionSeconds ?: 0, ripping)
    }
    open val ripDriveOccupied: Boolean get() = synchronized(this) { borrowedDrive != null || ripForegroundDrive != null }
    open fun ownRip(coordinator: org.open2352.player.ui.ripping.RipCoordinator) {
        if (ripCoordinator !== coordinator) ripCoordinator?.ctdbMediaChanged(null)
        ripCoordinator = coordinator
        coordinator.attachSessionOwner(this)
    }

    /** Admission shares the same monitor as rip loans; the engine owns every USB call. */
    @Synchronized internal open fun requestIdleSession(coordinator: org.open2352.player.ui.ripping.RipCoordinator,
        toc: Toc, revision: Long, complete: (org.open2352.player.scsi.SessionProof) -> Unit): Boolean {
        val current = player ?: return false
        if (destroyed || ripCoordinator !== coordinator || borrowedPlayer != null || ripForegroundDrive != null ||
            current.toc !== toc || current.state != CdPlayer.STATE_READY) return false
        return current.requestIdleSession(toc, revision) { proof ->
            if (!destroyed && player === current && ripCoordinator === coordinator) complete(proof)
        }
    }
    private val detachReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val device = intent?.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            if (device.deviceName == connectedDevice?.deviceName) deviceDetached()
        }
    }

    /** Visible user request reserves foreground ownership before asynchronous playback handoff. */
    open fun prepareRip(drive: org.open2352.player.scsi.Drive, visible: Boolean): Boolean {
        val granted = synchronized(this) { prepareRipLocked(drive, visible) }
        // Session deactivation reads engine position, so it runs only after the monitor is released.
        if (granted) syncMedia()
        return granted
    }

    /** Caller must hold this service's monitor. */
    private fun prepareRipLocked(drive: org.open2352.player.scsi.Drive, visible: Boolean): Boolean {
        if (destroyed || !visible || borrowedDrive != null || ripForegroundDrive != null || player?.drive !== drive ||
            player?.state != CdPlayer.STATE_READY || player?.sessionProbeBusy == true) return false
        val device = connectedDevice ?: return false
        val usb = getSystemService(Context.USB_SERVICE) as UsbManager
        try {
            if (!usb.hasPermission(device)) return false
            val intent = Intent(this, PlayerService::class.java).setAction(ACTION_RIP)
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
            resetRipProgress()
            promote(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            ripForegroundDrive = drive
            playbackForeground = false
            return true
        } catch (_: RuntimeException) {
            // Failed start/promotion never grants drive/CPU ownership.
            if (!foreground) stopSelf()
            return false
        }
    }

    /** Borrow and release decisions share one monitor; no USB I/O runs under it. */
    open fun borrowDriveForRip(drive: org.open2352.player.scsi.Drive): Boolean {
        val identity: Int
        val current = synchronized(this) {
            val candidate = player ?: return false
            if (destroyed || borrowedPlayer != null || candidate.drive !== drive ||
                candidate.state != CdPlayer.STATE_READY) return false
            if (ripForegroundDrive !== drive && !prepareRipLocked(drive, true)) return false
            // A bound service does not keep the CPU awake during screen-off USB reads.
            val power = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            val wake = power.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "Open2352:rip")
            wake.setReferenceCounted(false)
            try { wake.acquire() } catch (_: RuntimeException) {
                ripForegroundDrive = null
                demote()
                return false
            }
            ripWakeLock = wake
            borrowedPlayer = candidate
            borrowedDrive = drive
            identity = generation
            candidate
        }
        // Reservation succeeded: deactivate the session outside the monitor (engine position lock).
        syncMedia()
        val stopped = try { current.awaitPlaybackStopped() } catch (failure: Throwable) {
            releaseRipDrive(drive)
            throw failure
        }
        if (!stopped) {
            releaseRipDrive(drive)
            return false
        }
        val valid = synchronized(this) {
            !destroyed && generation == identity && !releasePending && player === current && borrowedDrive === drive
        }
        if (!valid) releaseRipDrive(drive)
        return valid
    }

    open fun invalidateRipMedia(drive: org.open2352.player.scsi.Drive) {
        val current = synchronized(this) {
            if (borrowedDrive !== drive) return
            borrowedPlayer
        }
        current?.invalidateMedia(drive)
    }

    open fun releaseRipDrive(drive: org.open2352.player.scsi.Drive) {
        // null = this drive held no loan (nothing further to release).
        val pending: Boolean? = synchronized(this) {
            if (borrowedDrive === drive || ripForegroundDrive === drive) resetRipProgress()
            if (borrowedDrive !== drive) {
                if (borrowedDrive == null && ripForegroundDrive === drive) {
                    ripForegroundDrive = null
                    demote()
                }
                null
            } else {
                borrowedDrive = null
                borrowedPlayer = null
                ripForegroundDrive = null
                demote()
                ripWakeLock?.let { if (it.isHeld) it.release() }
                ripWakeLock = null
                releasePending
            }
        }
        // Reactivate the session outside the monitor (engine position lock).
        syncMedia()
        if (pending == true) releasePlayer()
    }

    /** Called only by a visible/user-driven playback command, before AudioTrack work. */
    open fun preparePlayback(visible: Boolean): Boolean {
        val current = player ?: return false
        if (destroyed || borrowedPlayer != null || ripForegroundDrive != null || current.sessionProbeBusy || (!visible && !foreground) ||
            current.state !in intArrayOf(CdPlayer.STATE_READY, CdPlayer.STATE_PLAYING, CdPlayer.STATE_PAUSED)) return false
        val intent = Intent(this, PlayerService::class.java).setAction(ACTION_PLAYBACK)
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
            promote(android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            playbackForeground = true
        } catch (_: IllegalStateException) { return false }
          catch (_: SecurityException) { return false }
        return true
    }

    private fun promote(type: Int) {
        val rip = type == android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val id = if (rip) RIP_NOTIFICATION_ID else NOTIFICATION_ID
        val previousId = foregroundNotificationId
        val notification = buildNotification(if (rip) getString(R.string.desc_ripping)
            else stateText(player?.state ?: CdPlayer.STATE_READY), rip)
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(id, notification, type)
        } else startForeground(id, notification)
        foregroundNotificationId = id
        foreground = true
        // Promote first: a denied transition must leave the previous foreground notification intact.
        // Never stopForeground here: that would remove the newly promoted notification.
        if (previousId != null && previousId != id) notificationManager.cancel(previousId)
    }

    private fun demote() {
        if (borrowedDrive != null || ripForegroundDrive != null) return
        playbackForeground = false
        if (foreground) stopForeground(true)
        foregroundNotificationId?.let(notificationManager::cancel)
        foregroundNotificationId = null
        foreground = false
        stopSelf()
    }

    /** 供 Activity 绑定的 Binder。 */
    open inner class LocalBinder : Binder() {
        open fun getService(): PlayerService = this@PlayerService
    }

    override fun onCreate() {
        super.onCreate()
        notificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            notificationManager.createNotificationChannel(channel)
            notificationManager.createNotificationChannel(NotificationChannel(
                RIP_CHANNEL_ID, getString(R.string.notification_rip_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ))
        }
        media = org.open2352.player.ui.media.MediaSessionBridge(this, mediaCommands)
        val filter = android.content.IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(detachReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(detachReceiver, filter)
        // Binding/USB connection alone is not media playback and must not create a fake FGS.
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_MEDIA_PLAY_PAUSE -> mediaCommands.playPause()
            ACTION_MEDIA_NEXT -> mediaCommands.next()
            ACTION_MEDIA_PREVIOUS -> mediaCommands.previous()
        }
        // Never restart an idle playback FGS from a sticky/background restart.
        if (ripForegroundDrive == null && borrowedDrive == null &&
            (intent?.action !in KEEP_ALIVE_ACTIONS || !foreground || !playbackForeground)) stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        synchronized(this) { resetRipProgress() }
        try { unregisterReceiver(detachReceiver) } catch (_: IllegalArgumentException) { /* Already removed by framework teardown. */ }
        ripCoordinator?.cancelSession()
        uiListener = null
        generation++
        releasePlayer()
        demote()
        media?.release()
        media = null
        super.onDestroy()
    }

    /** 连接指定 USB 光驱；若已有连接先释放。 */
    open fun connectDevice(dev: UsbDevice?) {
        val original: CdPlayer?
        val releaseOriginal: Boolean
        val identity = synchronized(this) {
            if (destroyed || borrowedPlayer != null || ripForegroundDrive != null) return
            releaseOriginal = player != null
            original = player ?: retiringPlayer
            if (player != null) retiringPlayer = player
            player = null
            releasePending = false
            connectedDevice = dev
            ++generation
        }
        if (releaseOriginal) original?.release()
        if (synchronized(this) { destroyed || generation != identity || borrowedPlayer != null }) return
        val callbacks = object : CdPlayer.Listener {
            private fun current() = !destroyed && identity == generation
            override fun onState(state: Int) { if (current()) this@PlayerService.onState(state) }
            override fun onTrackList(toc: Toc?) { if (current()) this@PlayerService.onTrackList(toc) }
            override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {
                if (current()) this@PlayerService.onProgress(trackIndex, secInTrack, trackTotalSec)
            }
            override fun onTrackChanged(trackIndex: Int) { if (current()) this@PlayerService.onTrackChanged(trackIndex) }
            override fun onError(message: String?) { if (current()) this@PlayerService.onError(message) }
            override fun onPlaybackPositionStatus(unverified: Boolean) {
                if (current()) this@PlayerService.onPlaybackPositionStatus(unverified)
            }
        }
        val replacement = CdPlayer(callbacks)
        val consent = org.open2352.player.rip.verification.ctdb.CtdbDirectConsent.shared(this)
        if (consent.enabled) {
            // Restore on the consent executor, never in a drive command or a playback handoff.
            consent.io.execute { consent.restore() }
            replacement.setSessionProbe {
                if (destroyed || generation != identity) null else consent.access()?.revision
            }
        }
        replacement.setPlaybackReaderFactory { drive, toc, mediaGeneration ->
            org.open2352.player.rip.secure.NativePlaybackReader(drive, toc, mediaGeneration) {
                if (replacement.drive === drive && replacement.toc === toc)
                    replacement.speedSnapshot?.generation ?: mediaGeneration else -1L
            }
        }
        replacement.bindRetirementDependency(original)
        val installed = synchronized(this) {
            if (destroyed || generation != identity || borrowedPlayer != null) false
            else { player = replacement; true }
        }
        if (installed) replacement.connectAfterRelease(original, getSystemService(Context.USB_SERVICE) as UsbManager, dev)
        else replacement.release()
    }

    /** 设备拔出：停止播放、释放引擎，回到空闲。 */
    open fun deviceDetached() {
        connectedDevice = null
        ripCoordinator?.cancelSession()
        // Physical removal invalidates the loan immediately; late completion cannot affect a replacement.
        val loan = synchronized(this) {
            generation++
            if (borrowedPlayer != null) releasePending = true
            Pair(borrowedPlayer, borrowedDrive)
        }
        // Identity-only invalidation is safe while the loan worker still owns USB I/O.
        if (loan.first != null && loan.second != null) loan.first!!.invalidateMedia(loan.second!!)
        releasePlayer()
        demote()
        // Late engine callbacks are filtered by the generation bump, so clear the session here.
        // Runs outside the monitor (syncMedia reads engine position under the engine lock).
        media?.setMeta(null)
        syncMedia()
    }

    /** 当前引擎实例；未连接时为 null。 */
    open fun getPlayer(): CdPlayer? = player

    /** 设置/清除界面回调（Activity 绑定/解绑时调用）。 */
    open fun setUiListener(listener: CdPlayer.Listener?) {
        uiListener = listener
        listener?.onPlaybackPositionStatus(player?.playbackPositionUnverified == true)
    }

    private fun releasePlayer() {
        val original = synchronized(this) {
            if (borrowedPlayer != null) { releasePending = true; return }
            releasePending = false
            val previous = player ?: return
            retiringPlayer = previous
            generation++
            player = null
            previous
        }
        original.release()
    }

    // CdPlayer.Listener：更新通知并转发给界面。
    override fun onState(state: Int) {
        // The service remains the observer during a configuration gap. A detached
        // Activity must not keep a pre-rip subscription alive after eject.
        if (state == CdPlayer.STATE_NO_DISC) ripCoordinator?.ctdbMediaChanged(null)
        if (state != CdPlayer.STATE_PLAYING && state != CdPlayer.STATE_PAUSED) demote()
        syncMedia()
        updateNotification(stateText(state))
        uiListener?.onState(state)
        uiListener?.onPlaybackPositionStatus(player?.playbackPositionUnverified == true)
    }

    override fun onTrackList(toc: Toc?) {
        if (toc == null) ripCoordinator?.ctdbMediaChanged(null)
        // Any TOC change (removal or new disc) invalidates the previous disc's titles/cover;
        // the UI republishes its own meta after receiving this event.
        media?.setMeta(null)
        // The callback's TOC is authoritative for this event (engine clears its field before posting null).
        syncMedia(toc)
        refreshNotification()
        uiListener?.onTrackList(toc)
    }

    override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {
        syncMedia()
        uiListener?.onProgress(trackIndex, secInTrack, trackTotalSec)
    }

    override fun onTrackChanged(trackIndex: Int) {
        syncMedia()
        refreshNotification()
        uiListener?.onTrackChanged(trackIndex)
    }

    override fun onPlaybackPositionStatus(unverified: Boolean) {
        uiListener?.onPlaybackPositionStatus(unverified)
    }

    override fun onError(message: String?) {
        updateNotification(getString(R.string.status_error_fmt, message))
        uiListener?.onError(message)
    }

    private fun stateText(state: Int): String = getString(when (state) {
        CdPlayer.STATE_CONNECTING -> R.string.status_connecting
        CdPlayer.STATE_READING_TOC -> R.string.status_reading_toc
        CdPlayer.STATE_READY -> R.string.status_ready
        CdPlayer.STATE_PLAYING -> R.string.status_playing
        CdPlayer.STATE_PAUSED -> R.string.status_paused
        CdPlayer.STATE_ERROR -> R.string.status_error
        CdPlayer.STATE_NO_DISC -> R.string.status_no_disc
        else -> R.string.status_idle
    })

    private fun mediaIntent(action: String, code: Int): PendingIntent {
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) flags = flags or PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(this, code, Intent(this, PlayerService::class.java).setAction(action), flags)
    }

    /** Reads only cached bridge fields; must not touch engine locks (called under the service monitor). */
    @Suppress("DEPRECATION")
    private fun buildNotification(text: String, rip: Boolean): Notification {
        val open = Intent(this, MainActivity::class.java)
        var flags = PendingIntent.FLAG_UPDATE_CURRENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags = flags or PendingIntent.FLAG_IMMUTABLE
        }
        val contentIntent = PendingIntent.getActivity(this, 0, open, flags)
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, if (rip) RIP_CHANNEL_ID else CHANNEL_ID)
        } else {
            Notification.Builder(this)
        }
        builder.setSmallIcon(android.R.drawable.ic_media_play)
            .setContentIntent(contentIntent)
            .setOngoing(true)
        val bridge = media
        val token = bridge?.token
        if (rip || bridge == null || token == null) {
            val progress = if (rip) ripProgress else null
            val content = progress?.let {
                getString(R.string.notification_rip_progress, it.trackNumber, it.trackCount, it.totalPercent)
            } ?: text
            if (progress != null) builder.setProgress(100, progress.totalPercent, false)
            return builder.setContentTitle(getString(if (rip) R.string.notification_rip_title else R.string.notification_title))
                .setContentText(content).setOnlyAlertOnce(true).build()
        }
        val playing = player?.state == CdPlayer.STATE_PLAYING
        builder.setContentTitle(bridge.title ?: getString(R.string.notification_title))
            .setContentText(bridge.subtitle ?: text)
            .setLargeIcon(bridge.art)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_previous,
                getString(R.string.desc_prev), mediaIntent(ACTION_MEDIA_PREVIOUS, 1)).build())
            .addAction(Notification.Action.Builder(
                if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play,
                getString(if (playing) R.string.desc_pause else R.string.desc_play),
                mediaIntent(ACTION_MEDIA_PLAY_PAUSE, 2)).build())
            .addAction(Notification.Action.Builder(android.R.drawable.ic_media_next,
                getString(R.string.desc_next), mediaIntent(ACTION_MEDIA_NEXT, 3)).build())
            .setStyle(Notification.MediaStyle().setMediaSession(token).setShowActionsInCompactView(0, 1, 2))
        return builder.build()
    }

    private fun updateNotification(text: String) {
        if (!foreground || destroyed) return
        val id = foregroundNotificationId ?: return
        val rip = id == RIP_NOTIFICATION_ID
        notificationManager.notify(id, buildNotification(
            if (rip) getString(R.string.desc_ripping) else text, rip))
    }

    private fun refreshNotification() = updateNotification(stateText(player?.state ?: CdPlayer.STATE_IDLE))

    private companion object {
        private const val ACTION_RIP = "org.open2352.player.action.RIP"
        private const val ACTION_PLAYBACK = "org.open2352.player.action.PLAYBACK"
        private const val ACTION_MEDIA_PLAY_PAUSE = "org.open2352.player.action.MEDIA_PLAY_PAUSE"
        private const val ACTION_MEDIA_NEXT = "org.open2352.player.action.MEDIA_NEXT"
        private const val ACTION_MEDIA_PREVIOUS = "org.open2352.player.action.MEDIA_PREVIOUS"
        private val KEEP_ALIVE_ACTIONS = setOf(ACTION_PLAYBACK, ACTION_MEDIA_PLAY_PAUSE, ACTION_MEDIA_NEXT, ACTION_MEDIA_PREVIOUS)
        private const val CHANNEL_ID = "playback"
        private const val NOTIFICATION_ID = 1
        private const val RIP_CHANNEL_ID = "ripping"
        private const val RIP_NOTIFICATION_ID = 2
    }
}
