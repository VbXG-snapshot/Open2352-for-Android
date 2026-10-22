package org.open2352.player.ui.media

import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.PlaybackState
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.engine.CdPlayer
import org.open2352.player.ui.MainActivityFixture
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 33])
class MediaSessionBridgeTest {
    private val calls = mutableListOf<String>()
    private val bridge = MediaSessionBridge(RuntimeEnvironment.getApplication(), object : MediaSessionBridge.Commands {
        override fun play() { calls += "play" }
        override fun pause() { calls += "pause" }
        override fun playPause() { calls += "playPause" }
        override fun next() { calls += "next" }
        override fun previous() { calls += "previous" }
        override fun seekTo(seconds: Int) { calls += "seek:$seconds" }
        override fun stop() { calls += "stop" }
    })
    private val toc = MainActivityFixture.twoTrackDisc()

    @Test fun playingPublishesPositionAndTransportActions() {
        bridge.update(CdPlayer.STATE_PLAYING, toc, 1, 42, false)
        val state = bridge.playbackState!!
        assertEquals(PlaybackState.STATE_PLAYING, state.state)
        assertEquals(42_000L, state.position)
        for (action in longArrayOf(PlaybackState.ACTION_PLAY_PAUSE, PlaybackState.ACTION_SKIP_TO_NEXT,
                PlaybackState.ACTION_SKIP_TO_PREVIOUS, PlaybackState.ACTION_SEEK_TO))
            assertTrue(state.actions and action != 0L)
        assertTrue(bridge.active)
    }

    @Test fun metadataUsesTrackFieldsAndFallsBackToAlbumArtistAndTrackNumber() {
        bridge.setMeta(NowPlayingMeta("Album", "AlbumArtist", listOf(null, "Second"), listOf("", "Guest"), null))
        bridge.update(CdPlayer.STATE_PLAYING, toc, 1, 0, false)
        assertEquals("Second", bridge.metadata!!.getString(MediaMetadata.METADATA_KEY_TITLE))
        assertEquals("Guest", bridge.metadata!!.getString(MediaMetadata.METADATA_KEY_ARTIST))
        assertEquals("Album", bridge.metadata!!.getString(MediaMetadata.METADATA_KEY_ALBUM))
        assertEquals(toc.getTrack(1).durationSeconds() * 1000L, bridge.metadata!!.getLong(MediaMetadata.METADATA_KEY_DURATION))
        bridge.update(CdPlayer.STATE_PLAYING, toc, 0, 0, false)
        assertEquals("音轨 1", bridge.metadata!!.getString(MediaMetadata.METADATA_KEY_TITLE))
        assertEquals("AlbumArtist", bridge.metadata!!.getString(MediaMetadata.METADATA_KEY_ARTIST))
        assertEquals("音轨 1", bridge.title); assertEquals("AlbumArtist", bridge.subtitle)
    }

    @Test fun rippingIsStoppedInactiveWithoutActions() {
        bridge.update(CdPlayer.STATE_READY, toc, 0, 0, true)
        assertEquals(PlaybackState.STATE_STOPPED, bridge.playbackState!!.state)
        assertEquals(0L, bridge.playbackState!!.actions)
        assertFalse(bridge.active)
    }

    @Test fun noDiscIsNoneAndInactive() {
        bridge.update(CdPlayer.STATE_NO_DISC, null, -1, 0, false)
        assertEquals(PlaybackState.STATE_NONE, bridge.playbackState!!.state)
        assertFalse(bridge.active)
    }

    @Test fun coverIsDownscaledToAtMost512() {
        val source = Bitmap.createBitmap(2000, 1000, Bitmap.Config.ARGB_8888)
        val bytes = java.io.ByteArrayOutputStream().also { source.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        bridge.setMeta(NowPlayingMeta("A", "B", listOf("t"), listOf(""), bytes))
        bridge.update(CdPlayer.STATE_PAUSED, toc, 0, 0, false)
        val art = bridge.metadata!!.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)!!
        assertTrue(maxOf(art.width, art.height) <= 512)
        assertSame(art, bridge.art)
    }

    @Test fun transportCallbacksRouteToCommands() {
        bridge.callback.onPlay(); bridge.callback.onPause(); bridge.callback.onSkipToNext()
        bridge.callback.onSkipToPrevious(); bridge.callback.onSeekTo(61_500L); bridge.callback.onStop()
        assertEquals(listOf("play", "pause", "next", "previous", "seek:61", "stop"), calls)
    }
}
