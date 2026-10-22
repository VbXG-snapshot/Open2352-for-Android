package org.open2352.player.ui

import android.os.Looper
import android.view.View
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.engine.CdPlayer
import org.robolectric.*
import org.robolectric.annotation.*
import java.util.concurrent.TimeUnit

/** Characterizes real button and seek routes before their owners move. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivityPlaybackTest : MainActivityFixture() {
    @Test fun playDispatchesPauseResumeAndReadyPlay() {
        launch(true)
        bind()
        state = CdPlayer.STATE_PLAYING
        click(R.id.btn_play)
        assertEquals(listOf("pause"), commands)
        state = CdPlayer.STATE_PAUSED
        click(R.id.btn_play)
        state = CdPlayer.STATE_READY
        click(R.id.btn_play)
        assertEquals(listOf("pause", "resume", "play"), commands)
    }

    @Test fun pausedSeekSuppressesProgressUntilReleaseAndRetainsPosition() {
        launch(true)
        bind()
        state = CdPlayer.STATE_PAUSED
        seek(0.5f, true, false)
        val displayed = text(R.id.elapsed)
        service.onProgress(0, 1, 120)
        assertEquals(displayed, text(R.id.elapsed))
        seek(0.75f, false, true)
        assertEquals("seek:${Math.round(0.75f * toc.getTrack(0).durationSeconds())}", commands.last())
        service.onProgress(0, 7, 120)
        assertEquals("0:07", text(R.id.elapsed))
    }

    @Test fun readingAndRipModeIgnoreSeekIncludingRelease() {
        launch(true)
        bind()
        state = CdPlayer.STATE_READING_TOC
        seek(0.5f, true, true)
        assertTrue(commands.isEmpty())
        state = CdPlayer.STATE_READY
        click(R.id.btn_rip)
        seek(0.5f, true, true)
        service.onProgress(0, 9, 120)
        assertTrue(commands.isEmpty())
        assertEquals("0:00", text(R.id.elapsed))
    }

    @Test fun modesCyclePersistAndBlockDuringReadingAndRip() {
        launch(true)
        bind()
        repeat(4) { click(R.id.btn_loop) }
        assertEquals(listOf(CdPlayer.MODE_REPEAT_ONE, CdPlayer.MODE_REPEAT_ALL,
            CdPlayer.MODE_SHUFFLE, CdPlayer.MODE_SEQUENCE), modes.takeLast(4))
        assertEquals(CdPlayer.MODE_SEQUENCE, activity.getSharedPreferences("open2352", 0).getInt("play_mode", -1))
        val count = modes.size
        state = CdPlayer.STATE_READING_TOC
        click(R.id.btn_loop)
        assertEquals(count, modes.size)
        assertEquals(activity.getString(R.string.toast_drive_busy), text(R.id.toast))
        state = CdPlayer.STATE_READY
        click(R.id.btn_rip)
        click(R.id.btn_loop)
        assertEquals(count, modes.size)
    }

    @Test fun ejectFallbackRemainsPendingAcrossDestroy() {
        launch(true)
        bind()
        click(R.id.btn_tray)
        assertEquals(listOf("eject"), commands)
        assertEquals(activity.getString(R.string.desc_ejecting), activity.findViewById<View>(R.id.btn_tray).contentDescription)
        destroy()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1500, TimeUnit.MILLISECONDS)
        assertFalse(albumSession().discPresent)
        assertEquals(0, list().adapter.count)
        assertEquals(activity.getString(R.string.toast_ejected), text(R.id.toast))
    }

    @Test fun noDiscCallbackClearsRowsAndOldTrackListCanRestoreThem() {
        launch(true)
        bind()
        click(R.id.btn_stop)
        assertEquals(1, stops)
        service.onState(CdPlayer.STATE_NO_DISC)
        click(R.id.btn_play)
        assertTrue(commands.isEmpty())
        assertEquals(activity.getString(R.string.toast_no_disc), text(R.id.toast))
        assertEquals(0, list().adapter.count)
        service.onTrackList(toc)
        assertEquals(1, list().adapter.count)
        assertTrue(albumSession().discPresent)
        assertTrue(activity.findViewById<View>(R.id.btn_next).isEnabled)
    }

    private fun seek(ratio: Float, down: Boolean, up: Boolean) {
        val bar = activity.findViewById<BarView>(R.id.seek_bar)
        val listener = BarView::class.java.getDeclaredField("listener").apply { isAccessible = true }.get(bar)
        (listener as BarView.OnSeekListener).onSeek(ratio, down, up)
    }
}
