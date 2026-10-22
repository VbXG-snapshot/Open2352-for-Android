package org.open2352.player.ui.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.scsi.Toc

/** Service-owned system media session; never active while ripping. */
class MediaSessionBridge(private val context: Context, private val commands: Commands) {
    interface Commands {
        fun play(); fun pause(); fun playPause(); fun next(); fun previous(); fun seekTo(seconds: Int); fun stop()
    }

    internal val callback = object : MediaSession.Callback() {
        override fun onPlay() = commands.play()
        override fun onPause() = commands.pause()
        override fun onSkipToNext() = commands.next()
        override fun onSkipToPrevious() = commands.previous()
        override fun onSeekTo(pos: Long) = commands.seekTo((pos / 1000L).toInt())
        override fun onStop() = commands.stop()
    }

    private val session: MediaSession? = try {
        MediaSession(context, "Open2352").also {
            @Suppress("DEPRECATION")
            it.setFlags(MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS)
            it.setCallback(callback)
        }
    } catch (_: RuntimeException) { null }

    private var meta: NowPlayingMeta? = null
    private var shownToc: Toc? = null
    private var shownTrack = -2
    val token: MediaSession.Token? get() = session?.sessionToken
    var playbackState: PlaybackState? = null; private set
    var metadata: MediaMetadata? = null; private set
    var active = false; private set
    var art: Bitmap? = null; private set
    var title: String? = null; private set
    var subtitle: String? = null; private set

    fun setMeta(value: NowPlayingMeta?) {
        if (released) return
        meta = value
        art = value?.cover?.let(::decodeArt)
        shownTrack = -2
    }

    fun update(state: Int, toc: Toc?, trackIndex: Int, positionSec: Int, ripping: Boolean) {
        if (released) return
        val playable = toc != null && state in intArrayOf(CdPlayer.STATE_READY, CdPlayer.STATE_PLAYING, CdPlayer.STATE_PAUSED)
        val nowActive = playable && !ripping
        val builder = PlaybackState.Builder()
        if (nowActive) {
            val mapped = when (state) {
                CdPlayer.STATE_PLAYING -> PlaybackState.STATE_PLAYING
                CdPlayer.STATE_PAUSED -> PlaybackState.STATE_PAUSED
                else -> PlaybackState.STATE_STOPPED
            }
            builder.setActions(ACTIONS)
                .setState(mapped, positionSec * 1000L, if (state == CdPlayer.STATE_PLAYING) 1f else 0f)
        } else {
            builder.setActions(0L).setState(if (ripping && playable) PlaybackState.STATE_STOPPED else PlaybackState.STATE_NONE, 0L, 0f)
        }
        playbackState = builder.build()
        session?.setPlaybackState(playbackState)
        if (nowActive) {
            val index = if (trackIndex in 0 until toc!!.trackCount()) trackIndex else 0
            if (index != shownTrack || toc !== shownToc) {
                metadata = buildMetadata(toc, index)
                session?.setMetadata(metadata)
                shownTrack = index; shownToc = toc
            }
        } else if (!playable) {
            metadata = null; title = null; subtitle = null
            session?.setMetadata(null)
            shownTrack = -2; shownToc = null
        }
        active = nowActive
        session?.isActive = nowActive
    }

    private var released = false

    fun release() {
        if (released) return
        released = true
        active = false
        session?.isActive = false
        session?.release()
    }

    private fun buildMetadata(toc: Toc, index: Int): MediaMetadata {
        val current = meta
        title = current?.title(index) ?: context.getString(R.string.track_fallback_fmt, index + 1)
        subtitle = current?.artist(index)
        val builder = MediaMetadata.Builder()
            .putString(MediaMetadata.METADATA_KEY_TITLE, title)
            .putString(MediaMetadata.METADATA_KEY_ARTIST, subtitle)
            .putString(MediaMetadata.METADATA_KEY_ALBUM, current?.album)
            .putString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST, current?.albumArtist)
            .putLong(MediaMetadata.METADATA_KEY_DURATION, toc.getTrack(index).durationSeconds() * 1000L)
            .putLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER, index + 1L)
            .putLong(MediaMetadata.METADATA_KEY_NUM_TRACKS, toc.trackCount().toLong())
        art?.let { builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        return builder.build()
    }

    private fun decodeArt(bytes: ByteArray): Bitmap? = try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= MAX_ART) sample *= 2
        val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
        if (decoded == null) null else {
            val longest = maxOf(decoded.width, decoded.height)
            if (longest <= MAX_ART) decoded else Bitmap.createScaledBitmap(decoded,
                maxOf(1, decoded.width * MAX_ART / longest), maxOf(1, decoded.height * MAX_ART / longest), true)
        }
    } catch (_: RuntimeException) { null } catch (_: OutOfMemoryError) { null }

    private companion object {
        const val MAX_ART = 512
        const val ACTIONS = PlaybackState.ACTION_PLAY or PlaybackState.ACTION_PAUSE or PlaybackState.ACTION_PLAY_PAUSE or
            PlaybackState.ACTION_SKIP_TO_NEXT or PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO or PlaybackState.ACTION_STOP
    }
}
