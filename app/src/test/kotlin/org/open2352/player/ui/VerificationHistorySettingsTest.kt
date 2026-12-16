// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.ui

import android.os.Looper
import android.view.View
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.rip.verification.jobs.VerificationJobs
import org.open2352.player.rip.verification.jobs.VerificationQueue
import org.open2352.player.ui.ripping.RipCoordinator
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import java.util.UUID
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class VerificationHistorySettingsTest : MainActivityFixture() {
    private val id = UUID.randomUUID().toString()

    private fun saveHistory() {
        val root = activity.noBackupFilesDir
        VerificationJobs.worker.submit {
            VerificationQueue(root).record(id, "原始抓轨 $id\n轨 1") { false }
        }.get(10, TimeUnit.SECONDS)
    }

    private fun openSavedRecord() {
        shadowOf(Looper.getMainLooper()).idle()
        activity.findViewById<View>(R.id.about_card).viewTreeObserver.dispatchOnPreDraw()
        shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        val rip = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as RipCoordinator
        assertEquals(0, rip.pickedCount())
        val before = rip.options
        val home = activity.findViewById<View>(R.id.about_home)
        val history = home.findViewById<TextView>(R.id.settings_verification_history)
        assertNotNull("App settings must expose verification history without entering RIP", history)
        assertTrue(history.isShown && history.isEnabled && history.text.contains("校验记录"))
        assertTrue(history.performClick())
        VerificationJobs.worker.submit {}.get(10, TimeUnit.SECONDS)
        shadowOf(Looper.getMainLooper()).idle()
        val list = ShadowAlertDialog.getLatestAlertDialog().listView
        assertTrue(list.adapter.getItem(0).toString().contains(id))
        list.performItemClick(null, 0, 0L)
        val detail = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(detail.findViewById<TextView>(android.R.id.message).text.contains(id))
        assertTrue(activity.findViewById<View>(R.id.settings_theme).isShown)
        assertEquals(before, rip.options)
        assertFalse(rip.ripMode || rip.ripConfirmed)
        assertEquals(0, rip.pickedCount())
        assertEquals(0, ripStarts)
        assertEquals(0, stops)
        assertNull(shadowOf(activity).nextStartedActivityForResult)
    }

    @Test fun freshLaunchWithoutADriveCanOpenExistingHistory() {
        launch(false); bind(); saveHistory(); destroy()
        launch(false); bind()
        assertFalse(albumSession().discPresent)
        click(R.id.btn_settings)
        openSavedRecord()
        assertTrue(callbacks.isEmpty())
    }

    @Test fun noTrackSelectionNeededAfterSettingsRecreation() {
        launch(true); bind(); saveHistory()
        click(R.id.btn_settings)
        controller!!.recreate()
        activity = controller!!.get()
        bind()
        assertTrue(albumSession().discPresent)
        openSavedRecord()
        assertEquals(1, callbacks.size)
    }

    @Test fun ejectDoesNotHideHistory() {
        launch(true); bind(); saveHistory()
        engineListeners.last().onTrackList(null)
        assertFalse(albumSession().discPresent)
        click(R.id.btn_settings)
        openSavedRecord()
    }
}
