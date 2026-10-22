package org.open2352.player.ui.connection

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.hardware.usb.UsbDevice
import android.os.IBinder
import org.open2352.player.engine.CdPlayer
import org.open2352.player.scsi.Drive
import org.open2352.player.scsi.Toc
import org.open2352.player.ui.PlayerService
import org.open2352.player.ui.ripping.RipCoordinator
import org.open2352.player.ui.playback.PlaybackActions

/** Main-thread service access. The service, never this binding, owns playback lifetime. */
class PlaybackServiceBinding(
    context: Context,
    initialListener: () -> CdPlayer.Listener,
    initialOnBound: () -> Unit
) : RipCoordinator.Playback, PlaybackActions.Port, CdPlayer.Listener {
    // Activity destruction unregisters its bindings before the retained worker terminates.
    private val context: Context = context.applicationContext
    private var listener: (() -> CdPlayer.Listener)? = initialListener
    private var onBound: (() -> Unit)? = initialOnBound
    private var observer: Any? = null

    fun attachObserver(owner: Any, listener: () -> CdPlayer.Listener, onBound: () -> Unit) {
        observer = owner
        this.listener = listener
        this.onBound = onBound
    }

    fun detachObserver(owner: Any) {
        if (observer !== owner) return
        observer = null
        listener = null
        onBound = null
        visible = false
    }

    fun replayBound() {
        if (bound) {
            onBound?.invoke()
            onPlaybackPositionStatus(service?.getPlayer()?.playbackPositionUnverified == true)
        }
    }
    fun ownRip(coordinator: RipCoordinator) { service?.ownRip(coordinator) }
    private fun occupied() = acquisitionPending || leaseService != null || service?.ripDriveOccupied == true
    private var service: PlayerService? = null
    private var leaseService: PlayerService? = null
    private var leaseDrive: Drive? = null
    private var unbindPending = false
    private var visible = false
    private var registered = false
    private var destroyed = false
    private var closing = false
    private var acquisitionPending = false
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    override fun borrowDriveForRipAsync(drive: Drive, completion: (Boolean) -> Unit) {
        val original = service
        if (original == null || leaseService != null || acquisitionPending || destroyed) {
            completion(false); return
        }
        if (!original.prepareRip(drive, visible)) { completion(false); return }
        acquisitionPending = true
        try { Thread({
            val borrowed = try { original.borrowDriveForRip(drive) } catch (_: RuntimeException) { false }
            mainHandler.post {
                acquisitionPending = false
                if (borrowed && !destroyed && service === original) {
                    leaseService = original; leaseDrive = drive; completion(true)
                } else {
                    original.releaseRipDrive(drive)
                    completion(false)
                }
                if (unbindPending && leaseService == null) {
                    unbindPending = false; unbindRegistered()
                }
            }
        }, "rip-drive-handoff").start() } catch (_: RuntimeException) {
            acquisitionPending = false
            original.releaseRipDrive(drive)
            completion(false)
        }
    }

    private fun unbindRegistered() {
        if (!registered) return
        registered = false
        context.unbindService(connection)
    }

    fun setVisible(value: Boolean) {
        visible = value
    }

    override fun borrowDriveForRip(drive: Drive): Boolean {
        val original = service ?: return false
        if (leaseService != null || !original.borrowDriveForRip(drive)) return false
        leaseService = original
        leaseDrive = drive
        return true
    }

    override fun invalidateRipMedia(drive: Drive) {
        if (leaseDrive === drive) leaseService?.invalidateRipMedia(drive)
    }

    override fun updateRipProgress(drive: Drive, trackNumber: Int, trackCount: Int, totalPercent: Int) {
        if (leaseDrive === drive) leaseService?.updateRipProgress(drive, trackNumber, trackCount, totalPercent)
    }

    override fun clearRipProgress(drive: Drive) {
        if (leaseDrive === drive) leaseService?.clearRipProgress(drive)
    }

    override fun releaseRipDrive(drive: Drive) {
        if (leaseDrive !== drive) return
        val original = leaseService
        leaseDrive = null
        leaseService = null
        original?.releaseRipDrive(drive)
        if (unbindPending) {
            unbindPending = false
            unbindRegistered()
        }
    }

    private fun preparePlayback(): Boolean = !occupied() && service?.preparePlayback(visible) == true
    var bound = false
        private set

    data class Snapshot(
        val state: Int,
        val toc: Toc?,
        val currentTrackIndex: Int,
        val positionSeconds: Int
    )

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (destroyed || closing || !registered) return
            service = (binder as PlayerService.LocalBinder?)!!.getService()
            bound = true
            service!!.setUiListener(this@PlaybackServiceBinding)
            replayBound()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service?.setUiListener(null)
            bound = false
            service = null
        }
    }

    fun startAndBind() {
        if (destroyed || registered) return
        registered = context.bindService(Intent(context, PlayerService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    /** Registration survives disconnect; only worker ownership can defer its final unbind. */
    fun onDestroyed() {
        if (destroyed) return
        visible = false
        listener = null
        onBound = null
        observer = null
        if (leaseService != null) {
            closing = true
            bound = false
            unbindPending = true
            return
        }
        destroyed = true
        service?.setUiListener(null)
        leaseService?.setUiListener(null)
        bound = false
        service = null
        if (registered && (leaseService != null || acquisitionPending)) unbindPending = true else unbindRegistered()
    }

    private fun player(): CdPlayer? = if ((bound || closing) && service != null) service!!.getPlayer() else null
    private fun commandPlayer(): CdPlayer? = if (!occupied()) player() else null

    fun snapshot(): Snapshot? {
        val player = player() ?: return null
        return Snapshot(player.state, player.toc, player.currentTrackIndex, player.positionSeconds)
    }

    override fun hasPlayer(): Boolean = player() != null

    /** Capture engine identity only; getters remain live and keep their original read timing. */
    override fun restorationPlayback(): PlaybackActions.RestorationPlayback? {
        val engine = player() ?: return null
        return object : PlaybackActions.RestorationPlayback {
            override val toc: Toc? get() = engine.toc
            override val state: Int get() = engine.state
            override val currentTrackIndex: Int get() = engine.currentTrackIndex
            override val positionSeconds: Int get() = engine.positionSeconds
        }
    }
    fun connectDevice(device: UsbDevice?) {
        if (!occupied()) service?.connectDevice(device)
    }

    fun deviceDetached() {
        service?.deviceDetached()
    }

    override fun readPlayback(): PlaybackActions.Playback? {
        val snapshot = snapshot() ?: return null
        return PlaybackActions.Playback(
            snapshot.state, snapshot.toc, snapshot.currentTrackIndex, snapshot.positionSeconds
        )
    }

    override fun setPlayMode(mode: Int) {
        commandPlayer()?.setPlayMode(mode)
    }

    override fun playTrack(index: Int) {
        if (preparePlayback()) commandPlayer()?.playTrack(index)
    }

    override fun play() {
        if (preparePlayback()) commandPlayer()?.play()
    }

    override fun pause() {
        commandPlayer()?.pause()
    }

    override fun resume() {
        if (preparePlayback()) commandPlayer()?.resume()
    }

    override fun previous() {
        if (preparePlayback()) commandPlayer()?.prev()
    }

    override fun next() {
        val engine = commandPlayer() ?: return
        val toc = engine.toc ?: return
        // CdPlayer.next is a no-op beyond the last track except in shuffle mode.
        // Do not start a playback FGS for a command that cannot start audio.
        if (engine.getPlayMode() != CdPlayer.MODE_SHUFFLE &&
            engine.currentTrackIndex >= toc.trackCount() - 1) return
        if (preparePlayback()) engine.next()
    }

    override fun seekTo(seconds: Int) {
        commandPlayer()?.seekTo(seconds)
    }

    override fun eject() {
        commandPlayer()?.eject()
    }

    override fun speedSnapshot(): org.open2352.player.scsi.DriveSpeedSnapshot? = player()?.speedSnapshot
    override fun state(): Int? = player()?.state
    override fun toc(): Toc? = player()?.toc
    override fun currentTrackIndex(): Int? = player()?.currentTrackIndex
    override fun stopPlayback() {
        commandPlayer()?.stopPlayback()
    }

    override fun publishNowPlaying(meta: org.open2352.player.ui.media.NowPlayingMeta?) {
        service?.setNowPlaying(meta)
    }

    /** Raw drive access exists only for RipCoordinator's focused handoff seam. */
    override fun driveForRip(): Drive? = player()?.drive

    override fun onState(state: Int) { listener?.invoke()?.onState(state) }
    override fun onTrackList(toc: Toc?) { listener?.invoke()?.onTrackList(toc) }
    override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {
        listener?.invoke()?.onProgress(trackIndex, secInTrack, trackTotalSec)
    }
    override fun onTrackChanged(trackIndex: Int) { listener?.invoke()?.onTrackChanged(trackIndex) }
    override fun onError(message: String?) { listener?.invoke()?.onError(message) }
    override fun onPlaybackPositionStatus(unverified: Boolean) { listener?.invoke()?.onPlaybackPositionStatus(unverified) }
}
