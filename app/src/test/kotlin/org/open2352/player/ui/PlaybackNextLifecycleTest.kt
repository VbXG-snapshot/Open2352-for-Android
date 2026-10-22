package org.open2352.player.ui

import android.content.ComponentName
import android.content.Intent
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.engine.CdPlayer
import org.open2352.player.scsi.Toc
import org.open2352.player.ui.connection.PlaybackServiceBinding
import org.robolectric.*
import org.robolectric.annotation.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
@LooperMode(LooperMode.Mode.PAUSED)
class PlaybackNextLifecycleTest {
    @Test fun realSequentialLastTrackNextIsNoOpWithoutStartingForeground() {
        val controller = Robolectric.buildService(PlayerService::class.java).create()
        val service = controller.get()
        val engine = CdPlayer(service)
        val toc = Toc.parse(byteArrayOf(0, 18, 1, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0, 0, -86, 0, 0, 0, 17, -108))
        fun set(name: String, value: Any) {
            CdPlayer::class.java.getDeclaredField(name).apply { isAccessible = true }.set(engine, value)
        }
        set("toc", toc); set("state", CdPlayer.STATE_READY); set("currentTrackIndex", 0)
        PlayerService::class.java.getDeclaredField("player").apply { isAccessible = true }.set(service, engine)
        val context = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(context).setComponentNameAndServiceForBindService(
            ComponentName(context, PlayerService::class.java), service.onBind(Intent()))
        val ui = object : CdPlayer.Listener {
            override fun onState(state: Int) {}
            override fun onTrackList(toc: Toc?) {}
            override fun onProgress(trackIndex: Int, secInTrack: Int, trackTotalSec: Int) {}
            override fun onTrackChanged(trackIndex: Int) {}
            override fun onError(message: String?) {}
        }
        val binding = PlaybackServiceBinding(context, { ui }, {})
        binding.startAndBind()
        Shadows.shadowOf(context).boundServiceConnections.last().onServiceConnected(
            ComponentName(context, PlayerService::class.java), service.onBind(Intent()))
        binding.setVisible(true)
        try {
            binding.next()
            assertEquals(CdPlayer.STATE_READY, engine.state)
            assertEquals(0, engine.currentTrackIndex)
            assertNull("real next has no callback; must not leave idle FGS", Shadows.shadowOf(service).lastForegroundNotification)
        } finally { binding.onDestroyed(); controller.destroy() }
    }
}
