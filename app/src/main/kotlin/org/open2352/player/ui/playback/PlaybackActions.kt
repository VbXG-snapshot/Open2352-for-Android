package org.open2352.player.ui.playback

import android.content.Context
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.os.Handler
import android.view.View
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.scsi.Toc
import org.open2352.player.ui.TrackAdapter
import org.open2352.player.ui.album.DiscAlbumSession
import org.open2352.player.ui.ripping.RipCoordinator

/**
 * Main-thread decisions and transient playback state. The port exposes commands and a value
 * read, never an engine or Drive. Disc and rip truth remain with their existing owners.
 * Eject fallback and late callbacks intentionally have no destroyed/session gate.
 */
class PlaybackActions(
    private val context: Context,
    private val prefs: SharedPreferences,
    private val playback: Port,
    private val album: DiscAlbumSession,
    private val screen: PlaybackScreen,
    private val handler: Handler,
    private val lookup: DiscAlbumSession.Lookup,
    private val scanDevices: () -> Unit,
    private val hasDevice: () -> Boolean
) : CdPlayer.Listener, RipCoordinator.Presentation {
    data class Playback(
        val state: Int,
        val toc: Toc?,
        val currentTrackIndex: Int,
        val positionSeconds: Int
    )

    interface Port {
        fun readPlayback(): Playback?
        fun restorationPlayback(): RestorationPlayback?
        fun hasPlayer(): Boolean
        fun state(): Int?
        fun currentTrackIndex(): Int?
        fun setPlayMode(mode: Int)
        fun playTrack(index: Int)
        fun play()
        fun pause()
        fun resume()
        fun previous()
        fun next()
        fun seekTo(seconds: Int)
        fun eject()
        fun stopPlayback()
        fun publishNowPlaying(meta: org.open2352.player.ui.media.NowPlayingMeta?) {}
    }

    /**
     * Read-only live handle for one restoration pass. Each getter reads when called, not at
     * capture time; the binding keeps the original engine identity without exposing that engine.
     */
    interface RestorationPlayback {
        val toc: Toc?
        val state: Int
        val currentTrackIndex: Int
        val positionSeconds: Int
    }

    /** Only UI/card effects are connected after assembly; no mutable Activity host is exposed. */
    interface Cards {
        fun edit(track: Boolean, index: Int, anchor: View?)
        fun closeEditor()
        fun openRipSettings(anchor: View?)
        fun returnToAlbumAfterRip()
    }

    private lateinit var rip: RipCoordinator
    private lateinit var cards: Cards
    private var playMode = prefs.getInt("play_mode", CdPlayer.MODE_SEQUENCE)
    private var tracking = false
    private var positionSec = 0
    private var connecting = false
    private var ejecting = false

    fun attach(rip: RipCoordinator, cards: Cards) {
        this.rip = rip
        this.cards = cards
    }

    /** Captured for each render; never retained as a second source of playback/rip truth. */
    fun display(state: Int): PlaybackScreen.Display {
        return PlaybackScreen.Display(
            state = state,
            connecting = connecting,
            ejecting = ejecting,
            busy = busy(),
            discPresent = album.discPresent,
            hasDevice = hasDevice(),
            currentTrackIndex = playback.currentTrackIndex() ?: -1,
            albumName = album.albumName(),
            ripMode = rip.ripMode,
            ripping = rip.ripping,
            pickedCount = rip.pickedCount(),
            selectedSeconds = rip.selectedSeconds()
        )
    }

    /** Each read stays after the preceding view effect; observers may change owner data. */
    private fun renderingData(renderedState: Int): PlaybackScreen.RenderData = object : PlaybackScreen.RenderData {
        override val state: Int = renderedState
        override val connecting: Boolean get() = this@PlaybackActions.connecting
        override val ejecting: Boolean get() = this@PlaybackActions.ejecting
        override val busy: Boolean get() = busy()
        override val ripDriveOccupied: Boolean get() = rip.driveOccupied
        override val discPresent: Boolean get() = album.discPresent
        override val hasDevice: Boolean get() = hasDevice()
        override val currentTrackIndex: Int get() = playback.currentTrackIndex() ?: -1
        override val albumName: String get() = album.albumName()
        override val ripMode: Boolean get() = rip.ripMode
        override val ripping: Boolean get() = rip.ripping
        override val pickedCount: Int get() = rip.pickedCount()
        override val selectedSeconds: Long get() = rip.selectedSeconds()
    }

    /** Assembly installs a presentation-only retry after all form owners exist. */
    var stateApplied: (() -> Unit)? = null
    override fun applyState(state: Int) {
        screen.applyState(renderingData(state))
        screen.cardHost.refreshPresentation()
        stateApplied?.invoke()
    }

    fun busy(): Boolean {
        val state = playback.state() ?: CdPlayer.STATE_IDLE
        return connecting || ejecting || rip.driveOccupied ||
            state == CdPlayer.STATE_CONNECTING || state == CdPlayer.STATE_READING_TOC
    }

    private fun guardDrive(): Boolean {
        if (busy()) {
            screen.toast(context.getString(R.string.toast_drive_busy))
            return false
        }
        if (!album.discPresent) {
            screen.toast(context.getString(R.string.toast_no_disc))
            return false
        }
        return true
    }

    fun playPressed() {
        if (rip.ripMode) {
            rip.begin()
            return
        }
        if (!guardDrive()) return
        val player = playback.readPlayback() ?: return
        when (player.state) {
            CdPlayer.STATE_PLAYING -> playback.pause()
            CdPlayer.STATE_PAUSED -> playback.resume()
            else -> startPlayback(playback::play)
        }
    }

    private fun startPlayback(command: () -> Unit) {
        if (!rip.deferUntilSessionEnds { if (guardDrive()) command() }) command()
    }

    fun previousPressed() {
        if (guardDrive() && playback.readPlayback() != null) startPlayback(playback::previous)
    }

    fun nextPressed() {
        if (guardDrive() && playback.readPlayback() != null) startPlayback(playback::next)
    }

    fun rowPressed(index: Int) {
        if (rip.ripping) return
        if (rip.ripMode) {
            rip.togglePick(index)
            return
        }
        if (guardDrive() && playback.readPlayback() != null) startPlayback { playback.playTrack(index) }
    }

    fun pickPressed(index: Int) {
        if (!rip.ripping) rip.togglePick(index)
    }

    fun editPressed(track: Boolean, index: Int, anchor: View?) {
        cards.edit(track, index, anchor)
    }

    fun pickAllPressed() {
        rip.toggleAll()
    }

    fun ripPressed(anchor: View?) {
        if (rip.requestSettings()) {
            cards.closeEditor()
            cards.openRipSettings(anchor)
        }
    }

    fun stopPressed() {
        val settingsPresented = screen.cardHost.isPresented(screen.ripScrim)
        if (rip.stopPressed() || settingsPresented) {
            cards.returnToAlbumAfterRip()
            return
        }
        if (!album.discPresent) {
            screen.toast(context.getString(R.string.toast_no_disc))
            return
        }
        screen.stopNameScrolling()
        if (playback.readPlayback() != null) playback.stopPlayback()
    }

    fun trayPressed() {
        if (rip.driveOccupied) {
            screen.toast(context.getString(R.string.toast_drive_busy))
            return
        }
        if (!album.discPresent) {
            scanDevices()
            screen.toast(context.getString(if (!hasDevice()) R.string.status_no_device else R.string.toast_no_disc))
            return
        }
        val player = playback.readPlayback() ?: return
        ejecting = true
        rip.ctdbMediaChanged(null)
        applyState(player.state)
        playback.eject()
        // Preserve 1.5s fallback, including delivery after destroy or against a later disc.
        handler.postDelayed({
            if (ejecting) {
                ejecting = false
                album.clearDisc()
                resetDiscViews()
                applyState(CdPlayer.STATE_IDLE)
                screen.toast(context.getString(R.string.toast_ejected))
            }
        }, 1500)
    }

    /** A rejected release deliberately leaves tracking unchanged, as the original listener did. */
    fun seek(ratio: Float, down: Boolean, up: Boolean) {
        if (rip.ripMode || !album.discPresent || busy()) return
        // No current track = no timeline. Never seek into void time.
        val track = currentTrack() ?: return
        if (down) tracking = true
        positionSec = Math.round(ratio * track.durationSeconds())
        screen.showElapsed(positionSec)
        if (up) {
            tracking = false
            if (playback.readPlayback() != null) playback.seekTo(positionSec)
        }
    }

    private fun currentTrack(): Toc.Track? {
        if (!playback.hasPlayer()) return null
        val toc = album.toc ?: return null
        val index = playback.currentTrackIndex() ?: return null
        return if (index >= 0 && index < toc.trackCount()) toc.getTrack(index) else null
    }

    fun cyclePlayMode() {
        if (busy() || rip.ripMode) {
            screen.toast(context.getString(R.string.toast_drive_busy))
            return
        }
        playMode = when (playMode) {
            CdPlayer.MODE_SEQUENCE -> CdPlayer.MODE_REPEAT_ALL
            CdPlayer.MODE_REPEAT_ALL -> CdPlayer.MODE_REPEAT_ONE
            CdPlayer.MODE_REPEAT_ONE -> CdPlayer.MODE_SHUFFLE
            else -> CdPlayer.MODE_SEQUENCE
        }
        prefs.edit().putInt("play_mode", playMode).apply()
        screen.paintLoopIcon(playMode)
        applyPlayModeToPlayer()
        screen.toast(screen.modeLabel(playMode))
    }

    fun paintPlayMode() {
        screen.paintLoopIcon(playMode)
    }

    fun applyPlayModeToPlayer() {
        if (playback.hasPlayer()) playback.setPlayMode(playMode)
    }

    fun connectingChanged(value: Boolean) {
        connecting = value
        if (value) applyState(-1)
    }

    fun deviceDetached() {
        album.clearDisc()
        connecting = false
        resetDiscViews()
        applyState(CdPlayer.STATE_IDLE)
    }

    override fun onState(state: Int) {
        if (state == CdPlayer.STATE_NO_DISC) {
            album.clearDisc()
            ejecting = false
            connecting = false
            resetDiscViews()
        } else if (state != CdPlayer.STATE_READING_TOC && state != CdPlayer.STATE_CONNECTING) {
            connecting = false
        }
        applyState(state)
    }

    override fun onTrackList(toc: Toc?) {
        if (toc == null) {
            album.onTrackList(null)
            album.clearDisc()
            ejecting = false
            connecting = false
            resetDiscViews()
            applyState(CdPlayer.STATE_NO_DISC)
            // No publish here: PlayerService.onTrackList(null) already cleared the session before
            // forwarding, and a re-sync from inside this event would read the engine's live TOC.
            return
        }
        album.clearCustomCover()
        cards.closeEditor()
        album.onTrackList(toc)
        rip.ctdbMediaChanged(toc)
        ejecting = false
        connecting = false
        screen.resetMetaViews()
        screen.rebuildRows(album.toc, album.meta)
        requestMetadata(toc)
        publishNowPlaying()
        applyState(CdPlayer.STATE_READY)
        screen.toast(context.getString(R.string.toast_read_done_fmt, toc.trackCount()))
    }

    override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {
        if (tracking || rip.ripMode) return
        positionSec = secInTrack
        val duration = currentTrack()?.durationSeconds()?.toLong() ?: trackTotalSec.toLong()
        screen.progress(if (duration > 0) secInTrack / duration.toFloat() else 0f, secInTrack.toLong(), duration)
    }

    override fun onTrackChanged(trackIndex: Int) {
        screen.trackChanged(trackIndex, { album.discPresent }, { album.trackArtist(trackIndex) })
    }

    override fun onPlaybackPositionStatus(unverified: Boolean) {
        screen.playbackPositionStatus(unverified)
    }

    override fun onError(message: String?) {
        screen.toast(context.getString(R.string.status_error_fmt, message))
    }

    private fun resetDiscViews() {
        rip.ctdbMediaChanged(null)
        album.clearCustomCover()
        cards.closeEditor()
        positionSec = 0
        screen.resetDiscViews()
    }

    fun restoreAlbumViews() {
        screen.rebuildRows(album.toc, album.meta)
        screen.paintWordmark(album.albumName())
        album.meta?.let(::showMetadataCover)
    }

    fun metadataChanged() {
        screen.cardHost.refreshPresentation()
        screen.updateMetadataRows(album.toc, album.meta)
        screen.paintWordmark(album.albumName())
        paintCurrentTrack()
        album.meta?.let(::showMetadataCover)
        rip.replayUi()
        publishNowPlaying()
    }

    var metadataUpdated: (() -> Unit)? = null
    private fun requestMetadata(toc: Toc?) {
        album.requestMetadata(toc, lookup, metadataUpdated ?: ::metadataChanged)
    }

    private fun publishNowPlaying() {
        val meta = album.meta
        playback.publishNowPlaying(if (album.discPresent && meta != null)
            org.open2352.player.ui.media.NowPlayingMeta.from(meta) else null)
    }

    private fun showMetadataCover(meta: AlbumMeta) {
        val art = meta.coverArt
        if (art != null && art.isNotEmpty()) {
            screen.showCover(BitmapFactory.decodeByteArray(art, 0, art.size))
        }
    }

    fun paintCurrentTrack() {
        val index = playback.currentTrackIndex() ?: -1
        screen.paintNowPlaying(index, { album.discPresent }, { album.trackArtist(index) })
    }

    fun editorSaved(track: Boolean) {
        if (track) screen.rowsChanged() else screen.paintWordmark(album.albumName())
        paintCurrentTrack()
        screen.toast(context.getString(if (track) R.string.toast_track_saved else R.string.toast_album_saved))
        publishNowPlaying()
    }

    /**
     * Restore using one captured engine identity, with live reads interleaved with rendering.
     * Mode application, adapter notifications and text watchers can advance engine values;
     * do not eagerly snapshot these getters or combine the two separate state reads.
     */
    fun refreshFromService() {
        val player = playback.restorationPlayback()
        if (player == null) {
            rip.ctdbMediaChanged(null)
            applyState(CdPlayer.STATE_IDLE)
            return
        }
        applyPlayModeToPlayer()
        val toc = player.toc
        if (album.restoreFromService(toc)) {
            screen.rebuildRows(album.toc, album.meta)
            screen.paintWordmark(album.albumName())
            val art = album.meta!!.coverArt
            if (art != null && art.isNotEmpty()) {
                val bitmap = BitmapFactory.decodeByteArray(art, 0, art.size)
                if (bitmap != null) screen.showCover(bitmap)
            }
        }
        if (toc != null && toc !== album.toc) {
            album.onTrackList(toc)
            screen.resetMetaViews()
            screen.paintWordmark(album.albumName())
            screen.rebuildRows(album.toc, album.meta)
            requestMetadata(toc)
        }
        rip.ctdbMediaChanged(toc)
        // A retained same-disc session can bind after this new screen was assembled empty.
        // Do not rebuild projections already populated by track-list/metadata/restoration delivery.
        if (toc != null && album.toc === toc && !screen.hasRowsFor(toc)) restoreAlbumViews()
        screen.restoreCurrentIndex(player.currentTrackIndex)
        screen.restorePlaying(player.state == CdPlayer.STATE_PLAYING)
        applyState(player.state)
        val index = player.currentTrackIndex
        if (album.discPresent && toc != null && index >= 0 && index < toc.trackCount()) {
            screen.paintNowPlaying(index, { album.discPresent }, { album.trackArtist(index) })
            onProgress(index, player.positionSeconds, toc.getTrack(index).durationSeconds())
        }
        // A fresh Activity has no meta until lookup returns; keep the service's snapshot meanwhile.
        if (album.meta != null) publishNowPlaying()
    }

    override fun enteredMode() {
        screen.enteredRipMode(renderingData(CdPlayer.STATE_READY))
    }

    override fun restoredMode() {
        screen.restoredRipMode(renderingData(CdPlayer.STATE_READY))
    }

    override fun exitedMode() {
        // Capture availability after mode effects, then read state after the adapter notification.
        // Keep that engine identity; this is not an atomic playback snapshot.
        var player: RestorationPlayback? = null
        screen.exitedRipMode(
            currentTrackIndex = {
                player = playback.restorationPlayback()
                player?.currentTrackIndex
            },
            display = { renderingData(player?.state ?: CdPlayer.STATE_IDLE) }
        )
        val track = currentTrack()
        if (track != null) {
            val duration = track.durationSeconds().toLong()
            screen.progress(if (duration > 0) positionSec / duration.toFloat() else 0f, positionSec.toLong(), duration)
        }
    }
    override fun cancelledMode() = screen.cancelledRipMode()
    override fun selectionChanged() {
        screen.selectionChanged(renderingData(CdPlayer.STATE_IDLE))
    }

    override fun rowsChanged() = screen.rowsChanged()
    override fun scrollToTrack(index: Int) = screen.scrollToTrack(index)
    override fun progress(fraction: Float, elapsedSeconds: Long, totalSeconds: Long) {
        screen.progress(fraction, elapsedSeconds, totalSeconds)
    }
    override fun started(state: Int) = screen.startedRip(renderingData(state))
    override fun blockedStatus(message: String?) = screen.blockedStatus(message)
    override fun audioErrorSummary(observed: Int, corrected: Int) {
        android.app.AlertDialog.Builder(context)
            .setMessage(context.getString(R.string.rip_audio_errors_fmt, observed, corrected))
            .setPositiveButton(android.R.string.ok, null)
            .show().also {
                org.open2352.player.ui.Fonts.bindDialog(it)
                screen.dialogShown(it)
            }
    }
    override fun toast(message: String?) = screen.toast(message)
}
