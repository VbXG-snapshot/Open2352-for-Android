package org.open2352.player.ui

import android.Manifest
import android.app.Notification
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.os.Looper
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.open2352.player.ui.media.NowPlayingMeta
import org.robolectric.*
import org.robolectric.annotation.*
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class,
    MainActivityFixture.Metadata::class, MainActivityFixture.Devices::class,
    MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class PlayerServiceMediaTest : MainActivityFixture() {
    private fun token(n: Notification): MediaSession.Token? =
        n.extras.getParcelable(Notification.EXTRA_MEDIA_SESSION)

    @Test fun playbackForegroundIsMediaStyleWithSessionAndThreeControls() {
        launch(true); bind()
        click(R.id.btn_play)
        val note = Shadows.shadowOf(service).lastForegroundNotification!!
        assertNotNull(token(note))
        assertEquals(3, note.actions.size)
        assertEquals("android.app.Notification\$MediaStyle", note.extras.getString(Notification.EXTRA_TEMPLATE))
    }

    @Test fun ripForegroundHasNoSessionAndInactiveBridge() {
        launch(true); bind()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_rip)
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        click(R.id.btn_play)
        assertEquals(1, ripStarts)
        assertNull(token(Shadows.shadowOf(service).lastForegroundNotification!!))
        assertFalse(service.mediaBridge!!.active)
    }

    @Test fun mediaPauseAndNextRouteToEngineOnlyWhileForeground() {
        toc = twoTrackDisc(); currentTrackIndex = 0
        launch(true); bind()
        click(R.id.btn_play)
        state = CdPlayer.STATE_PLAYING; service.onState(CdPlayer.STATE_PLAYING)
        commands.clear()
        service.mediaBridge!!.callback.onPause()
        service.mediaBridge!!.callback.onSkipToNext()
        assertEquals(listOf("pause", "next"), commands)
    }

    @Test fun backgroundPlayFromStoppedIsRejected() {
        launch(true); bind()
        controller!!.pause().stop()
        commands.clear()
        service.mediaBridge!!.callback.onPlay()
        assertTrue(commands.isEmpty())
        assertNull(Shadows.shadowOf(service).lastForegroundNotification)
        controller!!.start().resume()
    }

    @Test fun serviceKeepsNowPlayingAfterActivityDestroy() {
        launch(true); bind()
        service.setNowPlaying(NowPlayingMeta("Alb", "Art", listOf("Song"), listOf(""), null))
        destroy()
        service.onState(CdPlayer.STATE_READY)
        assertEquals("Song", service.mediaBridge!!.metadata!!.getString(MediaMetadata.METADATA_KEY_TITLE))
    }

    @Test fun discRemovalClearsSession() {
        launch(true); bind()
        service.setNowPlaying(NowPlayingMeta("Alb", "Art", listOf("Song"), listOf(""), null))
        service.onTrackList(null)
        assertNull(service.mediaBridge!!.metadata)
        assertFalse(service.mediaBridge!!.active)
    }

    @Test fun deliveredAlbumMetadataReachesSessionAndDiscRemovalClearsIt() {
        launch(true); bind()
        deliver(0, "My Album")
        assertEquals("My Album", service.mediaBridge!!.metadata!!.getString(MediaMetadata.METADATA_KEY_ALBUM))
        engineListeners.last().onTrackList(null)
        assertNull(service.mediaBridge!!.metadata)
    }

    @Test fun deviceDetachClearsActiveSession() {
        launch(true); bind()
        click(R.id.btn_play)
        state = CdPlayer.STATE_PLAYING; service.onState(CdPlayer.STATE_PLAYING)
        service.setNowPlaying(NowPlayingMeta("Alb", "Art", listOf("Song"), listOf(""), null))
        assertTrue(service.mediaBridge!!.active)
        service.deviceDetached()
        assertFalse(service.mediaBridge!!.active)
        assertNull(service.mediaBridge!!.metadata)
    }

    @Test fun newTocWithoutActivityDoesNotReusePreviousDiscTitles() {
        launch(true); bind()
        service.setNowPlaying(NowPlayingMeta("Old", "Art", listOf("OldSong"), listOf(""), null))
        destroy()
        val disc = twoTrackDisc()
        toc = disc; state = CdPlayer.STATE_READY
        service.onTrackList(disc)
        val meta = service.mediaBridge!!.metadata!!
        assertNull(meta.getString(MediaMetadata.METADATA_KEY_ALBUM))
        assertEquals(service.getString(R.string.track_fallback_fmt, 1), meta.getString(MediaMetadata.METADATA_KEY_TITLE))
    }

    @Test fun ripReleaseOnWorkerThreadUpdatesSessionOnlyOnMainThread() {
        launch(true); bind()
        assertTrue(service.prepareRip(drive, true))
        assertFalse(service.mediaBridge!!.active)
        val worker = Thread { service.releaseRipDrive(drive) }
        worker.start(); worker.join(5000)
        assertFalse("Worker must not mutate the main-thread session bridge", service.mediaBridge!!.active)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertTrue(service.mediaBridge!!.active)
    }

    @Test fun reopeningActivityKeepsServiceSnapshotUntilLookupReturns() {
        launch(true); bind()
        service.setNowPlaying(NowPlayingMeta("Keep", "Art", listOf("Song"), listOf(""), null))
        destroy()
        launch(true); bind()
        assertEquals("Keep", service.mediaBridge!!.metadata!!.getString(MediaMetadata.METADATA_KEY_ALBUM))
    }
}
