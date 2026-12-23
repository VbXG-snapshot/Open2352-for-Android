// SPDX-License-Identifier: Apache-2.0
package org.open2352.player.rip.verification.ctdb

import android.Manifest
import android.animation.Animator
import android.animation.ValueAnimator
import android.app.Activity
import android.content.DialogInterface
import android.os.Looper
import android.view.View
import android.view.ViewAnimationUtils
import android.widget.CheckBox
import android.widget.TextView
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.ui.Fonts
import org.open2352.player.ui.MainActivity
import org.open2352.player.ui.MainActivityFixture
import org.open2352.player.ui.appearance.AccentColors
import org.open2352.player.ui.overlay.CardHost
import org.open2352.player.ui.ripping.RipCoordinator
import org.open2352.player.ui.ripping.RipOptions
import org.open2352.player.ui.ripping.RipSettingsCard
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [21, 22, 23, 29, 37], shadows = [MainActivityFixture.Engine::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Metadata::class, MainActivityFixture.Ripper::class,
    CtdbDirectSettingsCommitTest.Reveal::class])
@LooperMode(LooperMode.Mode.PAUSED)
class CtdbDirectSettingsCommitTest : MainActivityFixture() {
    /** Hold only outgoing reveals in the handoff tests. No real clock or animator
     * duration scale can deliver completion until the test explicitly requests it. */
    @Implements(ViewAnimationUtils::class)
    class Reveal {
        companion object {
            var held = false
            var close: ValueAnimator? = null
            @JvmStatic @Implementation
            fun createCircularReveal(view: View, x: Int, y: Int, from: Float, to: Float): Animator {
                if (!held || to != 0f) return ValueAnimator.ofFloat(from, to)
                return object : ValueAnimator() {
                    override fun start() {}
                    override fun end() { listeners?.toList()?.forEach { it.onAnimationEnd(this) } }
                }.also { close = it }
            }
        }
    }

    private val main get() = shadowOf(Looper.getMainLooper())
    private val queue = mutableListOf<Runnable>()
    private var paused = false
    private var writable = true
    private val io = Executor { if (paused) queue.add(it) else it.run() }
    private val root get() = org.robolectric.RuntimeEnvironment.getApplication().noBackupFilesDir
    private val owner = CtdbDirectConsent({ if (writable) root else throw IOException("no storage") }, true, true,
        CtdbLookupRepository(offlineClient { error("No network") }), io, revokeIo = io)
    private val shared = CtdbDirectConsent::class.java.getDeclaredField("instance").apply { isAccessible = true }
    private val original = shared.get(null)
    private val direct get() = activity.findViewById<CheckBox>(R.id.rip_ctdb_direct)
    private val coordinator get() = component<RipCoordinator>()
    private inline fun <reified T> component(): T = MainActivity::class.java.declaredFields
        .first { it.type == T::class.java }.apply { isAccessible = true }.get(activity) as T

    @After fun releaseTestOwner() {
        shared.set(null, original)
        Reveal.held = false
        Reveal.close = null
    }

    private fun openSettings(enabled: Boolean = false) {
        if (enabled) owner.commit(fixtureChoice(CtdbLocalChoices(false, true)))
        shared.set(null, owner)
        launch(true); bind(); main.idle()
        shadowOf(org.robolectric.RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_rip)
        main.idleFor(500, TimeUnit.MILLISECONDS)
        assertTrue(direct.isEnabled)
        assertEquals(enabled, direct.isChecked)
        paused = true
    }

    private fun approve() {
        direct.performClick()
        ShadowAlertDialog.getLatestAlertDialog().getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        main.idle()
        assertTrue(direct.isChecked)
    }

    private fun complete() {
        queue.removeAt(0).run()
        main.idle()
    }

    private fun revokeFromSettings() {
        click(R.id.btn_settings)
        main.idle() // CardHost installs its pre-draw listener in a posted callback.
        activity.findViewById<View>(R.id.about_card).viewTreeObserver.dispatchOnPreDraw()
        main.idleFor(500, TimeUnit.MILLISECONDS)
        val actions = ArrayList<View>()
        activity.findViewById<View>(R.id.about_home).findViewsWithText(actions, "撤销 CTDB 联网授权", View.FIND_VIEWS_WITH_TEXT)
        assertEquals("Settings must expose a revoke-only action", 1, actions.size)
        val button = actions.single() as TextView
        assertTrue(button.isShown && button.isEnabled)
        assertEquals(component<org.open2352.player.ui.playback.PlaybackScreen>().appearance.colors.accent,
            button.currentTextColor)
        assertTrue(button.performClick())
    }

    @Test fun ordinarySettingsRevokeBeforeStartupRestoresLocalChoicesAndNextInsertionSendsNothing() {
        val sends = mutableListOf<OfflineHttps>()
        val before = mirrorOwner(root) { error("No disc") }
        before.commit(mirrorDraft().copy(previous = CtdbLocalChoices(true, false)))!!
        val repository = mirrorOwner(root) { OfflineHttps(it, headers = mirrorHeaders).also(sends::add) }.repository
        val pending = CtdbDirectConsent({ root }, true, false, repository, io, { true }, revokeIo = io)
        paused = true
        shared.set(null, pending)
        launch(false); bind(); main.idle()
        assertFalse(albumSession().discPresent)
        assertFalse(activity.findViewById<View>(R.id.btn_rip).isEnabled)
        revokeFromSettings()
        assertNull(pending.restore()) // Another worker cannot re-enable while the UI awaits the receipt.
        assertFalse(text(R.id.toast).contains("已撤销"))
        while (queue.isNotEmpty()) complete()
        assertTrue(coordinator.options.verificationEnabled)
        assertFalse(coordinator.options.ctdbEnabled)
        assertFalse(coordinator.ripMode || coordinator.ripConfirmed)
        assertNull(mirrorOwner(root) { error("No request after restart") }.restore())
        paused = false
        toc = org.open2352.player.scsi.Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,32))
        grant(); permission(true); main.idle()
        assertSame(toc, albumSession().toc)
        assertTrue(sends.isEmpty())
        assertEquals(0, ripStarts)
    }

    @Test fun ordinarySettingsRevokeDuringPlaybackCancelsPrefetchAndReportsFailedStorageAfterRotation() {
        val network = mutableListOf<Runnable>()
        val requests = mutableListOf<OfflineHttps>()
        val repository = mirrorOwner(root, executor = Executor { network.add(it) }) {
            OfflineHttps(it, headers = mirrorHeaders).also(requests::add)
        }.repository
        val active = CtdbDirectConsent({ if (writable) root else throw IOException() }, true, false,
            repository, io, { true }, revokeIo = io)
        active.commit(mirrorDraft())!!
        shared.set(null, active)
        toc = org.open2352.player.scsi.Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,32))
        state = org.open2352.player.engine.CdPlayer.STATE_PLAYING
        launch(true); bind(); main.idle()
        val token = active.access()!!
        assertEquals(1, network.size)
        paused = true
        revokeFromSettings()
        assertNull(active.access())
        assertThrows(CtdbDirectException::class.java) { token.checkActive() }
        assertNull(coordinator.options.ctdbDirect)
        assertFalse(coordinator.options.verificationEnabled)
        network.single().run()
        assertTrue(requests.isEmpty())
        assertEquals(0, stops)
        writable = false
        rotate { while (queue.isNotEmpty()) complete() }
        assertTrue(text(R.id.toast), text(R.id.toast).contains("重试"))
        writable = true
        revokeFromSettings()
        while (queue.isNotEmpty()) complete()
        assertNull(mirrorOwner(root) { error("No network") }.restore())
        assertEquals(0, stops)
    }

    @Test fun ordinarySettingsCanSupersedePendingEnableAndItsRestoredDraft() {
        openSettings(); approve()
        val stale = component<RipSettingsCard>().captureDraft()!!
        click(R.id.rip_confirm); click(R.id.rip_scrim)
        main.idleFor(500, TimeUnit.MILLISECONDS)
        assertNotNull(owner.choice)
        revokeFromSettings()
        assertNull(owner.choice)
        while (queue.isNotEmpty()) complete()
        assertNull(owner.access())
        assertFalse(coordinator.ripConfirmed)
        assertEquals(0, ripStarts)
        rotate()
        component<RipSettingsCard>().restoreDraft(stale, null)
        assertFalse("A stale confirmation cannot become a new grant", direct.isChecked)
        click(R.id.rip_apply)
        while (queue.isNotEmpty()) complete()
        assertNull(owner.access())
    }

    @Test fun ordinarySettingsRevokeDoesNotInterruptAnAcceptedRip() {
        openSettings(enabled = true)
        paused = false
        click(R.id.rip_confirm); main.idleFor(500, TimeUnit.MILLISECONDS); awaitHandoff()
        assertTrue(coordinator.ripping)
        try {
            revokeFromSettings(); main.idle()
            assertNull(owner.access())
            assertTrue(coordinator.ripping)
            assertEquals(1, ripStarts)
            assertEquals(0, ripCancels)
        } finally { handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false)) }
    }

    @Test fun cleanOfflineRipKeepsImmediateApplyWithoutWritesOrWaitingForConsentIo() {
        val offline = CtdbDirectConsent({ root }, false, false, CtdbLookupRepository(), io, revokeIo = io)
        shared.set(null, offline)
        launch(true); bind(); main.idle()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.settings_revoke_ctdb).visibility)
        click(R.id.btn_rip); main.idleFor(500, TimeUnit.MILLISECONDS)
        paused = true
        click(R.id.rip_apply)
        assertTrue("A clean offline apply must still start closing synchronously", coordinator.ripConfirmed)
        assertTrue(queue.isEmpty())
        assertFalse(root.list()!!.any { it.startsWith("ctdb-direct-") })
    }

    @Test fun unconfiguredRipSettingsActuallyClearPriorGrantBeforeAcknowledgingLocalOff() {
        mirrorOwner(root) { error("Old build") }.commit(mirrorDraft())!!
        val offline = CtdbDirectConsent({ if (writable) root else throw IOException() }, true, false,
            unconfiguredRepository(), io, revokeIo = io)
        shared.set(null, offline)
        launch(true); bind(); main.idle()
        click(R.id.btn_rip); main.idleFor(500, TimeUnit.MILLISECONDS)
        assertEquals(View.GONE, direct.visibility)
        val local = activity.findViewById<CheckBox>(R.id.rip_verification)
        if (!local.isChecked) local.performClick()
        local.performClick()
        paused = true
        click(R.id.rip_confirm)
        assertFalse("Must await removal of the old grant", coordinator.ripConfirmed)
        writable = false
        complete()
        assertTrue(text(R.id.toast), text(R.id.toast).contains("重试"))
        assertFalse(coordinator.ripConfirmed)
        assertEquals(0, ripStarts)
        writable = true
        click(R.id.rip_apply); complete()
        assertTrue(coordinator.ripConfirmed)
        assertFalse(coordinator.options.verificationEnabled)
        assertNull(mirrorOwner(root) { error("No resurrected grant") }.restore())
    }

    @Test fun applyOnSurvivesBackAndReopeningReflectsAuthority() = dismissedApply(R.id.rip_back)
    @Test fun applyOnSurvivesScrimAndReopeningReflectsAuthority() = dismissedApply(R.id.rip_scrim)

    private fun dismissedApply(button: Int) {
        openSettings(); approve()
        click(R.id.rip_apply)
        assertNull(owner.access())
        click(button)
        main.idleFor(500, TimeUnit.MILLISECONDS)
        assertNotEquals("A dismissed save was not a cancelled draft",
            activity.getString(R.string.toast_rip_cancelled), text(R.id.toast))
        complete()
        assertNotNull(owner.access())
        assertEquals(owner.choice, coordinator.options.ctdbDirect)
        click(R.id.btn_rip)
        assertTrue(direct.isChecked)
        assertEquals(0, ripStarts)
    }

    @Suppress("DEPRECATION")
    private fun rotate(between: () -> Unit = {}) {
        val old = activity.onRetainNonConfigurationInstance()
        destroy()
        between()
        controller = Robolectric.buildActivity(MainActivity::class.java)
        shadowOf(controller!!.get()).setLastNonConfigurationInstance(old)
        controller!!.create().start().resume().visible(); activity = controller!!.get()
        main.idle()
    }

    @Test fun failedOffSurvivesRotationAndRetriesWithoutAcknowledgingDiskFailure() {
        openSettings(enabled = true)
        val retained = coordinator
        val oldDirect = direct
        direct.performClick()
        click(R.id.rip_confirm)
        assertNull(owner.access())
        assertFalse(retained.ripConfirmed)
        rotate()
        assertSame(retained, coordinator)
        assertFalse(activity.findViewById<View>(R.id.rip_apply).isEnabled)
        writable = false
        complete()
        assertNull(oldDirect.error)
        assertNotNull(direct.error)
        assertFalse(direct.isChecked)
        assertNull(owner.access())
        assertFalse(retained.ripConfirmed)
        assertEquals(0, ripStarts)
        writable = true
        paused = false
        click(R.id.rip_apply); main.idleFor(500, TimeUnit.MILLISECONDS)
        assertTrue(retained.ripConfirmed)
        assertNull(retained.options.ctdbDirect)
        assertNull(CtdbDirectConsent({ root }, true, true, owner.repository, io).restore())
    }

    @Test fun failedOffAfterDismissalWarnsAndRemainsRetryableWhenReopened() {
        openSettings(enabled = true)
        val old = owner.choice
        direct.performClick(); click(R.id.rip_apply); click(R.id.rip_scrim)
        main.idleFor(500, TimeUnit.MILLISECONDS)
        writable = false
        complete()
        assertTrue(text(R.id.toast), text(R.id.toast).contains("重试"))
        assertFalse(coordinator.ripConfirmed)
        assertNull(owner.access())
        assertNull(coordinator.options.ctdbDirect)
        assertEquals("A complete storage outage cannot erase prior bytes", old,
            CtdbDirectConsent({ root }, true, true, owner.repository, io).restore())
        click(R.id.btn_rip)
        assertNotNull(direct.error)
        assertFalse(direct.isChecked)
        writable = true
        click(R.id.rip_apply); complete()
        assertTrue(coordinator.ripConfirmed)
        assertNull(CtdbDirectConsent({ root }, true, true, owner.repository, io).restore())
    }

    @Test fun laterRevocationInvalidatesPostedEnableBeforeItCanStart() {
        openSettings(); approve()
        click(R.id.rip_confirm)
        queue.removeAt(0).run() // Successful enable posted; UI has not consumed it.
        assertNotNull(owner.access())
        paused = false
        owner.commit(null)
        main.idleFor(500, TimeUnit.MILLISECONDS); awaitHandoff()
        assertNull(owner.access())
        assertNull(coordinator.options.ctdbDirect)
        assertEquals(0, ripStarts)
    }

    @Test fun failedOffWhileStoppedDoesNotTouchHiddenCardAndResumesWithRetry() {
        openSettings(enabled = true)
        direct.performClick(); click(R.id.rip_confirm)
        controller!!.pause().stop()
        writable = false
        complete()
        assertNull(direct.error)
        controller!!.start().resume(); main.idle()
        assertNotNull(direct.error)
        assertFalse(direct.isChecked)
        assertTrue(activity.findViewById<View>(R.id.rip_apply).isEnabled)
        assertEquals(0, ripStarts)
    }

    @Test fun completedWhileDetachedRestoresSavedRevisionButNeverStarts() {
        openSettings(); approve()
        click(R.id.rip_confirm)
        rotate { complete() }
        main.idleFor(500, TimeUnit.MILLISECONDS); awaitHandoff()
        assertEquals(0, ripStarts)
        assertNotNull(owner.access())
        assertEquals(owner.choice, coordinator.options.ctdbDirect)
        assertEquals(owner.choice, component<RipSettingsCard>().captureDraft()!!.ctdbDirect)
        assertTrue(activity.findViewById<View>(R.id.rip_apply).isEnabled)
    }

    @Test fun disposedConfirmAnimationCannotStartOnReplacementActivity() {
        openSettings(); approve()
        Reveal.held = true
        click(R.id.rip_confirm); complete()
        val close = Reveal.close!!
        assertEquals("No start before rotation", 0, ripStarts)
        rotate { assertEquals("No start during Activity destruction", 0, ripStarts) }
        assertEquals("No start during Activity recreation", 0, ripStarts)
        close.end(); main.idleFor(500, TimeUnit.MILLISECONDS); awaitHandoff()
        assertEquals("No callback from disposed close", 0, ripStarts)
        assertEquals(owner.choice, coordinator.options.ctdbDirect)
        assertNull(component<RipSettingsCard>().captureDraft())
    }

    @Test fun stopDuringLoanCancelsHandoffWithoutRollingBackSavedConsent() {
        openSettings(); approve()
        Reveal.held = true
        click(R.id.rip_confirm); complete()
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        Engine.handoff = { entered.countDown(); resume.await(5, TimeUnit.SECONDS) }
        try {
            Reveal.close!!.end()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            controller!!.pause().stop()
        } finally {
            resume.countDown(); Engine.handoff = null; awaitHandoff()
        }
        controller!!.start().resume(); main.idle()
        assertFalse(coordinator.driveOccupied)
        assertEquals(0, ripStarts)
        assertEquals(owner.choice, coordinator.options.ctdbDirect)
    }

    @Test fun doubleConfirmDuringCloseDoesNotCancelFirstDriveLoan() {
        openSettings(); approve()
        Reveal.held = true
        val confirm = activity.findViewById<View>(R.id.rip_confirm)
        confirm.performClick(); complete()
        val first = Reveal.close!!
        assertFalse(confirm.isEnabled)
        assertFalse(activity.findViewById<View>(R.id.rip_apply).isEnabled)
        confirm.performClick(); main.idle()
        val second = Reveal.close!!
        val entered = CountDownLatch(1)
        val resume = CountDownLatch(1)
        Engine.handoff = { entered.countDown(); resume.await(5, TimeUnit.SECONDS) }
        try {
            first.end()
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            second.end() // A repeated animation end must be harmless too.
        } finally {
            resume.countDown(); Engine.handoff = null; awaitHandoff()
        }
        assertEquals(1, ripStarts)
        assertSame(first, second)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(0, 0, true))
    }

    @Test fun dismissedPendingConfirmNeverStartsEvenWhenPersistenceSucceeds() {
        openSettings(); approve()
        click(R.id.rip_confirm); click(R.id.rip_scrim)
        main.idleFor(500, TimeUnit.MILLISECONDS)
        complete(); main.idleFor(500, TimeUnit.MILLISECONDS); awaitHandoff()
        assertEquals(0, ripStarts)
        assertEquals(owner.choice, coordinator.options.ctdbDirect)
    }

    @Test fun offWaitsForDurabilityAndFailedConfirmDoesNotCloseOrStart() {
        val scene = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = scene.get()
        activity.setTheme(R.style.Theme_Open2352)
        activity.setContentView(R.layout.activity_main)
        Fonts.init(activity)
        val host = CardHost(activity.findViewById(R.id.overlay_root), activity.findViewById(R.id.btn_rip))
        val pending = mutableListOf<Runnable>()
        val consent = CtdbDirectConsent({ activity.noBackupFilesDir }, true, true,
            CtdbLookupRepository(offlineClient { error("no network") }), Executor { it.run() },
            revokeIo = Executor { pending.add(it) })
        val grant = consent.commit(fixtureChoice(CtdbLocalChoices(false, true)))!!
        var committed = RipOptions().linked(grant)
        var commits = 0
        val settings = RipSettingsCard(activity, host, activity.findViewById(R.id.rip_scrim),
            activity.findViewById(R.id.rip_card), activity.findViewById(R.id.rip_menu),
            activity.findViewById(R.id.rip_menu_items), { AccentColors(-1, -1) }, { true },
            { commits++; committed = it.copy(ctdbDirect = consent.commit(it.ctdbDirect)) }, {},
            { fail("Must not start on persistence failure") }, { fail() },
            committedOptions = { committed }, directService = fixtureIdentity, persistDirect = consent::commitAsync)
        settings.open(null)
        val direct = activity.findViewById<CheckBox>(R.id.rip_ctdb_direct)
        direct.performClick()
        val confirm = activity.findViewById<TextView>(R.id.rip_confirm)
        confirm.performClick()
        assertNull(consent.access())
        assertEquals(0, commits)
        assertFalse(confirm.isEnabled)
        val file = File(activity.noBackupFilesDir, "ctdb-direct-consent")
        assertTrue(file.delete() && file.mkdir())
        File(file, "blocked").writeText("unwritable")
        pending.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(confirm.isEnabled)
        assertNotNull(settings.captureDraft())
        assertNotNull(direct.error)
        assertEquals(0, commits)
        assertTrue(file.deleteRecursively())
        activity.findViewById<TextView>(R.id.rip_apply).performClick()
        assertEquals(0, commits)
        pending.removeAt(0).run()
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(committed.ctdbDirect)
        assertEquals(1, commits)
        assertTrue(pending.isEmpty())
        settings.dispose()
        host.dispose()
        scene.pause().stop().destroy()
    }
}
