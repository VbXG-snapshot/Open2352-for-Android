package org.open2352.player.ui

import android.Manifest
import android.content.DialogInterface
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.rip.verification.ctdb.fixtureChoice
import org.open2352.player.rip.verification.ctdb.CtdbDirectConsent
import org.open2352.player.rip.verification.ctdb.CtdbLocalChoices
import org.open2352.player.rip.verification.ctdb.CtdbLookupRepository
import org.open2352.player.rip.verification.ctdb.OfflineHttps
import org.open2352.player.rip.verification.ctdb.offlineClient
import org.open2352.player.ui.ripping.RipCoordinator
import org.open2352.player.ui.ripping.RipOptions
import org.open2352.player.ui.playback.PlaybackScreen
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import org.robolectric.shadows.ShadowAlertDialog
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], shadows = [MainActivityFixture.Engine::class, MainActivityFixture.Metadata::class,
    MainActivityFixture.Devices::class, MainActivityFixture.Ripper::class, RevealsTest.RevealFactory::class])
@LooperMode(LooperMode.Mode.PAUSED)
class MainActivitySettingsTest : MainActivityFixture() {
    @Test fun placeholderThemeChangesKeepDesignWithoutPlayer() {
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_DARK)
        launch(false); bind(); forceVeilPlaceholder()
        assertPlaceholder("veil", R.drawable.placeholder_veil_dark)
        for ((position, resource) in listOf(0 to R.drawable.placeholder_veil_light, 1 to R.drawable.placeholder_veil_dark)) {
            selectPlaceholderTheme(position)
            assertPlaceholder("veil", resource)
            repeat(3) { bind(); assertPlaceholder("veil", resource) }
            assertNull(service.getPlayer())
            assertNull(albumSession().toc)
            assertFalse(albumSession().discPresent)
        }
        assertEquals(0, connects)
        assertEquals(0, releases)
    }

    @Test fun placeholderThemeChangesKeepDesignForSameDiscWithoutArt() {
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_DARK)
        launch(true); bind(); deliver(0, "Placeholder album"); forceVeilPlaceholder()
        val engine = service.getPlayer()
        val originalToc = toc
        val originalMeta = albumSession().meta
        assertNull(originalMeta!!.coverArt)
        assertPlaceholder("veil", R.drawable.placeholder_veil_dark)
        for ((position, resource) in listOf(0 to R.drawable.placeholder_veil_light, 1 to R.drawable.placeholder_veil_dark)) {
            selectPlaceholderTheme(position)
            assertPlaceholder("veil", resource)
            repeat(3) { bind(); assertPlaceholder("veil", resource) }
            assertSame(engine, service.getPlayer())
            assertSame(originalToc, albumSession().toc)
            assertSame(originalMeta, albumSession().meta)
            assertEquals("Placeholder album", text(R.id.app_title))
        }
        assertEquals(1, callbacks.size)
        assertEquals(1, connects)
        assertEquals(0, releases)
    }

    @Test fun placeholderSaveInstanceStateStoresCurrentDesign() {
        launch(false); forceVeilPlaceholder()
        val saved = Bundle()
        controller!!.saveInstanceState(saved)
        assertEquals("veil", saved.getString("placeholder_design"))
    }

    @Test fun placeholderBundleOnlyRestoresDesignAndNextResetRolls() {
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_LIGHT)
        launch(false); forceVeilPlaceholder()
        val saved = Bundle()
        controller!!.saveInstanceState(saved)
        assertEquals("veil", saved.getString("placeholder_design"))
        destroy()
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_DARK)
        controller = Robolectric.buildActivity(MainActivity::class.java).create(saved).start().resume()
        activity = controller!!.get()
        assertNull(activity.lastNonConfigurationInstance)
        assertPlaceholder("veil", R.drawable.placeholder_veil_dark)
        repeat(3) { bind(); assertPlaceholder("veil", R.drawable.placeholder_veil_dark) }
        placeholderScreen().resetMetaViews()
        val next = placeholderScreen().appearance.placeholders.current!!
        assertNotEquals("A real reset must resume rolling after restoration", "veil", next)
        assertPlaceholder(next, placeholderScreen().appearance.placeholders.resource(next, false))
    }

    @Test fun placeholderBundleOnlyIgnoresUnknownDesign() {
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_LIGHT)
        val saved = Bundle().apply { putString("placeholder_design", "unknown-design") }
        controller = Robolectric.buildActivity(MainActivity::class.java).create(saved).start().resume()
        activity = controller!!.get()
        val placeholders = placeholderScreen().appearance.placeholders
        val current = placeholders.current!!
        assertTrue(current in placeholders.designs)
        assertPlaceholder(current, placeholders.resource(current, true))
        repeat(3) { bind(); assertPlaceholder(current, placeholders.resource(current, true)) }
    }

    @Test fun placeholderMetadataArtWinsAcrossThemeChanges() {
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_DARK)
        launch(true); bind(); forceVeilPlaceholder()
        val bitmap = artwork(Color.GREEN)
        val art = java.io.ByteArrayOutputStream().also {
            assertTrue(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
        }.toByteArray()
        callbacks[0].onResult(AlbumMeta.empty(toc).also {
            it.album = "Real artwork"
            it.coverArt = art
        })
        fun assertArtwork() {
            assertEquals("veil", placeholderScreen().appearance.placeholders.current)
            val displayed = activity.findViewById<ImageView>(R.id.cover).drawable as BitmapDrawable
            assertTrue("Metadata bitmap must stay ahead of the placeholder", bitmap.sameAs(displayed.bitmap))
            assertEquals("Real artwork", text(R.id.app_title))
            val accent = placeholderScreen().appearance.colors.accent
            assertTrue(Color.green(accent) > maxOf(Color.red(accent), Color.blue(accent)))
            assertAccent(accent)
        }
        assertArtwork()
        val dark = placeholderScreen().appearance.colors
        for (position in listOf(0, 1)) {
            selectPlaceholderTheme(position)
            assertArtwork()
            if (position == 0) assertNotEquals(dark.accent, placeholderScreen().appearance.colors.accent)
            else assertEquals(dark, placeholderScreen().appearance.colors)
            repeat(3) { bind(); assertArtwork() }
        }
        assertEquals(1, callbacks.size)
        val default = ThemeUtils.themeColor(activity, android.R.attr.colorAccent)
        toc = twoTrackDisc()
        service.onTrackList(toc)
        assertAccent(default)
        val screen = placeholderScreen()
        screen.showCover(artwork(Color.RED))
        val red = screen.appearance.colors.accent
        assertNotEquals(default, red)
        assertNotEquals(dark.accent, red)
        assertAccent(red)
        val gray = artwork(Color.GRAY)
        screen.showCover(gray)
        assertAccent(default)
        assertSame(gray, (activity.findViewById<ImageView>(R.id.cover).drawable as BitmapDrawable).bitmap)
        screen.showCover(bitmap)
        assertAccent(dark.accent)
        service.onTrackList(null)
        assertAccent(default)
        bitmap.recycle()
    }

    @Test fun accentRepaintsRipIconPickAllPartialAndRecycledRows() {
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_DARK)
        toc = twoTrackDisc()
        launch(true); bind()
        val screen = placeholderScreen()
        screen.showCover(artwork(Color.GREEN))
        openSettings()
        val (accent, ink) = screen.appearance.colors
        paints(activity.findViewById<ImageView>(R.id.rip_icon).drawable, accent)
        paints(activity.findViewById<View>(R.id.pick_all_box).background, accent)
        paints(activity.findViewById<ImageView>(R.id.pick_all_check).drawable, ink)
        val adapter = list().adapter
        val row = adapter.getView(0, null, list())
        row.findViewById<View>(R.id.track_pick).performClick()
        screen.rows[1].frac = .5f
        screen.showCover(artwork(Color.RED))
        val next = screen.appearance.colors
        assertNotEquals(accent, next.accent)
        paints(activity.findViewById<ImageView>(R.id.rip_icon).drawable, next.accent)
        paints(activity.findViewById<View>(R.id.pick_all_box).background, next.accent)
        val dash = activity.findViewById<View>(R.id.pick_all_dash)
        assertEquals(View.VISIBLE, dash.visibility)
        paints(dash.background, next.ink)
        adapter.getView(1, row, list())
        paints(row.findViewById<View>(R.id.track_box).background, next.accent)
        paints(row.findViewById<ImageView>(R.id.track_check).drawable, next.ink)
        assertEquals(next.accent, row.findViewById<TextView>(R.id.track_dur).currentTextColor)
        val bar = row.findViewById<BarView>(R.id.track_bar)
        assertTrue(next.accent in rendered { bar.layout(0, 0, 240, 24); bar.draw(it) })
        adapter.getView(0, row, list())
        assertEquals(View.GONE, row.findViewById<View>(R.id.track_check).visibility)
        paints(row.findViewById<View>(R.id.track_box).background, ThemeUtils.themeColor(activity, R.attr.cCheck))
        assertEquals(ThemeUtils.themeColor(activity, R.attr.cMuted), row.findViewById<TextView>(R.id.track_dur).currentTextColor)
        click(R.id.btn_stop)
        val icon = activity.findViewById<ImageView>(R.id.rip_icon)
        val inactive = ThemeUtils.themeColor(activity, R.attr.cFg)
        paints(icon.drawable, inactive)
        openSettings()
        screen.cancelledRipMode()
        paints(icon.drawable, inactive)
    }

    @Test fun accentUpdatesVisibleMetadataAndAudioButtonsWithoutReplacingOrDismissingDialogs() {
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_DARK)
        launch(true); bind()
        val screen = placeholderScreen()
        callbacks[0].onError("metadata failure")
        val report = ShadowAlertDialog.getLatestAlertDialog()
        screen.showCover(artwork(Color.GREEN))
        val green = screen.appearance.colors.accent
        for (which in listOf(DialogInterface.BUTTON_POSITIVE, DialogInterface.BUTTON_NEGATIVE, DialogInterface.BUTTON_NEUTRAL)) {
            assertEquals(green, report.getButton(which).currentTextColor)
        }
        assertTrue(report.isShowing)
        report.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertNull(albumSession().pendingReport)
        val actions = MainActivity::class.java.getDeclaredField("actions").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.playback.PlaybackActions
        actions.audioErrorSummary(3, 2)
        val audio = ShadowAlertDialog.getLatestAlertDialog()
        val ok = audio.getButton(DialogInterface.BUTTON_POSITIVE)
        assertEquals(green, ok.currentTextColor)
        screen.resetMetaViews()
        assertEquals(ThemeUtils.themeColor(activity, android.R.attr.colorAccent), ok.currentTextColor)
        assertTrue(audio.isShowing)
        ok.performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        assertFalse(audio.isShowing)
    }

    private fun artwork(color: Int) = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun assertAccent(expected: Int) {
        val colors = placeholderScreen().appearance.colors
        assertEquals(expected, colors.accent)
        val play = activity.findViewById<PlayPauseButton>(R.id.btn_play)
        assertEquals(expected, play.getPlayColor())
        assertEquals(colors.ink, play.getInkColor())
        for (id in listOf(R.id.rip_back, R.id.rip_apply, R.id.rip_confirm, R.id.rip_verification_history,
                R.id.settings_verification_history, R.id.about_back, R.id.edit_cover, R.id.edit_save)) {
            assertEquals(activity.resources.getResourceEntryName(id), expected,
                activity.findViewById<TextView>(id).currentTextColor)
        }
        val seek = activity.findViewById<BarView>(R.id.seek_bar)
        seek.setFraction(.5f)
        assertTrue(expected in rendered { seek.layout(0, 0, 240, 24); seek.draw(it) })
    }

    private fun rendered(draw: (Canvas) -> Unit): IntArray {
        val image = Bitmap.createBitmap(240, 48, Bitmap.Config.ARGB_8888)
        draw(Canvas(image))
        val pixels = IntArray(240 * 48)
        image.getPixels(pixels, 0, 240, 0, 0, 240, 48)
        image.recycle()
        return pixels
    }

    private fun paints(drawable: Drawable, color: Int) {
        val bounds = drawable.copyBounds()
        val pixels = rendered { drawable.setBounds(0, 0, 48, 48); drawable.draw(it) }
        drawable.bounds = bounds
        assertTrue("Missing ${color.toUInt().toString(16)} in $drawable", color in pixels)
    }

    private fun placeholderScreen(): PlaybackScreen =
        MainActivity::class.java.getDeclaredField("screen").apply { isAccessible = true }.get(activity) as PlaybackScreen

    private fun forceVeilPlaceholder() {
        placeholderScreen().appearance.placeholders.restore("veil")
        placeholderScreen().resetMetaViews()
    }

    private fun assertPlaceholder(design: String, resource: Int) {
        assertEquals(design, placeholderScreen().appearance.placeholders.current)
        assertEquals(resource, Shadows.shadowOf(activity.findViewById<ImageView>(R.id.cover).drawable).createdFromResId)
    }

    private fun selectPlaceholderTheme(position: Int) {
        val previous = activity
        if (activity.findViewById<View>(R.id.about_scrim).visibility != View.VISIBLE) click(R.id.btn_settings)
        click(R.id.settings_theme)
        val menu = activity.findViewById<View>(R.id.screen).findViewWithTag<ScrollView>("settings-theme-menu")
        assertTrue((menu.getChildAt(0) as LinearLayout).getChildAt(position).performClick())
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        activity = controller!!.get()
        assertNotSame(previous, activity)
        assertEquals(if (position == 0) ThemeUtils.MODE_LIGHT else ThemeUtils.MODE_DARK, ThemeUtils.loadMode(activity))
    }

    private fun resizeBook(width: Int = 873, height: Int = 903) {
        val screen = MainActivity::class.java.getDeclaredField("screen").apply { isAccessible = true }.get(activity) as org.open2352.player.ui.playback.PlaybackScreen
        screen.adaptiveLayout.windowLayoutController = null
        val root = activity.findViewById<View>(R.id.screen)
        repeat(3) {
            root.forceLayout()
            root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, width, height)
        }
    }

    @Test fun globalBackCollapsesPassiveAndExplicitResidentDraftsWithoutCancelling() {
        launch(true); bind(); deliver(0, "Back album"); resizeBook()
        val screen = MainActivity::class.java.getDeclaredField("screen").apply { isAccessible = true }.get(activity) as org.open2352.player.ui.playback.PlaybackScreen
        val panel = screen.adaptiveLayout.residentEditorHost.getChildAt(0) as org.open2352.player.ui.overlay.ResidentPanelHost
        fun collapse() {
            panel.setExpanded(true, false)
            assertTrue(panel.translationY < 0f)
            activity.onBackPressed()
            (panel.javaClass.getDeclaredField("animator").apply { isAccessible = true }.get(panel) as? android.animation.ValueAnimator)?.end()
            assertFalse("Back must not finish the Activity", activity.isFinishing)
            assertEquals(0f, panel.translationY, .01f)
        }
        collapse()
        val input = activity.findViewById<View>(R.id.screen).findViewWithTag<android.widget.EditText>("title")
        input.setText("Keep my draft")
        collapse()
        assertTrue(screen.cardHost.capturePresentation().explicit)
        assertSame(input, activity.findViewById<View>(R.id.screen).findViewWithTag<android.widget.EditText>("title"))
        assertEquals("Keep my draft", input.text.toString())
        assertEquals("Back album", albumSession().albumName())
        openSettings(); resizeBook()
        choose(R.id.spin_format_btn, 0); resizeBook()
        collapse()
        assertEquals(R.id.rip_card, screen.cardHost.capturePresentation().cardId)
        assertEquals("FLAC", text(R.id.spin_format_value))
        assertEquals(0, ripStarts); assertEquals(0, ripCancels); assertEquals(0, releases); assertEquals(0, stops)
    }

    private fun assertResidentAlbumAfterStop() {
        val screen = MainActivity::class.java.getDeclaredField("screen").apply { isAccessible = true }.get(activity) as org.open2352.player.ui.playback.PlaybackScreen
        activity.findViewById<View>(R.id.btn_stop).performClick()
        settle(); resizeBook()
        assertEquals(R.id.edit_card, screen.cardHost.capturePresentation().cardId)
        assertNotNull(screen.adaptiveLayout.residentEditorHost.findViewById<View>(R.id.edit_cover))
        assertNull(screen.adaptiveLayout.residentEditorHost.findViewById<View>(R.id.rip_card))
        assertFalse(screen.cardHost.isPresented(screen.ripScrim))
        assertEquals("Stop album", screen.adaptiveLayout.residentEditorHost.findViewWithTag<android.widget.EditText>("title").text.toString())
    }

    private fun stopInModal(width: Int, height: Int, running: Boolean) {
        launch(true); bind(); deliver(0, "Stop album"); resizeBook()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        openSettings()
        if (running) { click(R.id.rip_confirm); settle() }
        // Start in BOOK, then migrate: the return must use the presentation at Stop time.
        resizeBook(width, height)
        val screen = MainActivity::class.java.getDeclaredField("screen").apply { isAccessible = true }.get(activity) as org.open2352.player.ui.playback.PlaybackScreen
        assertEquals(if (width == 990) org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.WIDE else org.open2352.player.ui.layout.AdaptiveLayoutPolicy.Mode.COMPACT,
            screen.adaptiveLayout.renderedPaneLayout!!.mode)
        val before = stops
        activity.findViewById<View>(R.id.btn_stop).performClick()
        settle(); resizeBook(width, height)
        assertFalse("modal Stop must not open album editor", screen.cardHost.isPresented(screen.editScrim))
        assertFalse(screen.cardHost.isPresented(screen.ripScrim))
        val rip = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }.get(activity) as org.open2352.player.ui.ripping.RipCoordinator
        assertFalse(rip.ripMode)
        assertEquals(before, stops)
        assertEquals(if (running) 1 else 0, ripCancels)
        assertEquals(0, releases)
        if (!running) {
            click(R.id.btn_edit_album); settle(); resizeBook(width, height)
            assertTrue("explicit editing still opens", screen.cardHost.isPresented(screen.editScrim))
        }
    }

    @Test fun stopFromWideSettingsDoesNotOpenEditor() = stopInModal(990, 640, false)
    @Test fun stopFromCompactSettingsDoesNotOpenEditor() = stopInModal(400, 800, false)
    @Test fun stopRunningRipInWideDoesNotOpenEditor() = stopInModal(990, 640, true)
    @Test fun stopRunningRipInCompactDoesNotOpenEditor() = stopInModal(400, 800, true)

    @Test fun stopFromResidentSettingsReturnsAlbumWithoutStartingOrCommitting() {
        launch(true); bind(); deliver(0, "Stop album"); resizeBook(); openSettings(); resizeBook()
        assertResidentAlbumAfterStop()
        assertEquals(0, ripStarts); assertEquals(0, ripCancels)
        assertEquals("Stop album", albumSession().albumName())
    }

    @Test fun stopFromSelectionReturnsAlbumWithoutPlaybackStop() {
        launch(true); bind(); deliver(0, "Stop album"); resizeBook(); openSettings(); resizeBook()
        click(R.id.rip_apply); settle(); resizeBook()
        val before = stops
        assertResidentAlbumAfterStop()
        assertEquals(before, stops); assertEquals(0, ripStarts)
    }

    @Test fun stopDuringRunningRipReturnsAlbumButKeepsWorkerOwnershipUntilTermination() {
        launch(true); bind(); deliver(0, "Stop album"); resizeBook()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        openSettings(); click(R.id.rip_confirm); settle(); resizeBook()
        assertEquals(1, ripStarts)
        val before = stops
        assertResidentAlbumAfterStop()
        assertEquals(1, ripCancels); assertEquals(before, stops)
        assertEquals(0, releases)
    }

    @Test fun stopAfterCompletionReplacesReopenedResidentSettingsWithAlbum() {
        launch(true); bind(); deliver(0, "Stop album"); resizeBook()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        openSettings(); click(R.id.rip_confirm); settle()
        handedListener!!.onAllDone(1, 0)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        settle(); openSettings(); resizeBook()
        assertResidentAlbumAfterStop()
        assertEquals(1, ripStarts); assertEquals(0, ripCancels)
    }

    @Test fun verificationHistorySelectsCheckpointBeforeOpeningLocalDocument() {
        ThemeUtils.saveMode(RuntimeEnvironment.getApplication(), ThemeUtils.MODE_DARK)
        launch(true); bind(); openSettings()
        val id = java.util.UUID.randomUUID().toString()
        val root = activity.noBackupFilesDir
        val jobs = org.open2352.player.rip.verification.jobs.VerificationJobs
        jobs.worker.submit {
            org.open2352.player.rip.verification.jobs.VerificationQueue(root).record(id, "原始抓轨 $id\n轨 1") { false }
        }.get(10, TimeUnit.SECONDS)
        click(R.id.rip_verification_history)
        jobs.worker.submit {}.get(10, TimeUnit.SECONDS)
        settle()
        val history = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull("History should open even after window focus changes", history)
        val screen = placeholderScreen()
        screen.showCover(artwork(Color.GREEN))
        assertEquals(screen.appearance.colors.accent, history.getButton(DialogInterface.BUTTON_NEGATIVE).currentTextColor)
        history.listView.performItemClick(null, 0, 0L)
        val detail = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(screen.appearance.colors.accent, detail.getButton(DialogInterface.BUTTON_NEUTRAL).currentTextColor)
        screen.showCover(artwork(Color.RED))
        assertTrue(detail.isShowing)
        val exports = ArrayList<View>()
        detail.window!!.decorView.findViewsWithText(exports, "导出报告", View.FIND_VIEWS_WITH_TEXT)
        assertEquals(screen.appearance.colors.accent, (exports.single() as TextView).currentTextColor)
        assertEquals(screen.appearance.colors.accent, detail.getButton(DialogInterface.BUTTON_POSITIVE).currentTextColor)
        detail.getButton(DialogInterface.BUTTON_POSITIVE).performClick()
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val pick = Shadows.shadowOf(activity).nextStartedActivityForResult
        assertEquals(android.content.Intent.ACTION_OPEN_DOCUMENT, pick.intent.action)
        assertTrue(pick.intent.getBooleanExtra(android.content.Intent.EXTRA_LOCAL_ONLY, false))
        assertEquals(0, ripStarts)
    }

    @Test fun directCtdbIsSeparateAndUnavailableInProduction() {
        launch(true); bind(); openSettings()
        val direct = activity.findViewById<android.widget.CheckBox>(R.id.rip_ctdb_direct)
        assertFalse(direct.isChecked)
        assertEquals(CtdbDirectConsent.available, direct.isEnabled)
        if (CtdbDirectConsent.available) {
            assertEquals(View.VISIBLE, direct.visibility)
            direct.performClick()
            val dialog = ShadowAlertDialog.getLatestAlertDialog()
            val warning = dialog.findViewById<TextView>(android.R.id.message).text.toString()
            for (notice in listOf("局域网", "明文", "TOC", "不下载恢复数据", "可随时", "运营方"))
                assertTrue(warning, warning.contains(notice))
            assertTrue(warning, warning.contains(requireNotNull(CtdbLookupRepository().service).origin.toASCIIString()))
            dialog.cancel(); settle()
            assertFalse(direct.isChecked)
        }
        val local = activity.findViewById<android.widget.CheckBox>(R.id.rip_verification)
        local.performClick()
        assertTrue(local.isChecked)
        click(R.id.rip_apply); settle(); openSettings()
        assertFalse("Local verification must not migrate into online consent", direct.isChecked)
        assertEquals(CtdbDirectConsent.available, direct.isEnabled)
        assertEquals(0, ripStarts)
    }

    @Test fun retainedCtdbPreflightSurvivesRotationAndOnlyDeliversToReplacementSink() {
        val raw = byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,32)
        toc = org.open2352.player.scsi.Toc.parse(raw)
        launch(true); bind()
        val coordinator = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as RipCoordinator
        val pending = mutableListOf<Runnable>()
        val consent = CtdbDirectConsent({ activity.noBackupFilesDir }, true, true,
            CtdbLookupRepository(offlineClient { OfflineHttps(it) }, { pending.add(it) }), { it.run() })
        val speed = org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }
        speed.set(service.getPlayer(), org.open2352.player.scsi.DriveSpeedSnapshot(9))
        coordinator.attachCtdb(consent) { fail("Old presentation retained") }
        coordinator.commitOptions(RipOptions().linked(fixtureChoice(CtdbLocalChoices(false, false))))
        val choice = coordinator.options.ctdbDirect!!
        val prefetch = RipCoordinator::class.java.getDeclaredField("prefetch").apply { isAccessible = true }
            .get(coordinator) as org.open2352.player.rip.verification.ctdb.CtdbPrefetch
        val probe = prefetch.preparePreflight(choice, toc, 9)!!
        var replacement = 0
        coordinator.attachCtdb(consent) { replacement++ }
        val script = org.open2352.player.scsi.DriveTest.Script(byteArrayOf(0,10,1,1,0,16,1,0,0,0,0,0), raw)
        val result = java.util.concurrent.FutureTask {
            probe.run(org.open2352.player.scsi.Drive(script, { 0L }, {})) { true }
        }
        Thread(result).start()
        assertEquals(org.open2352.player.scsi.SessionProof.SINGLE, result.get(5, TimeUnit.SECONDS))
        pending.single().run(); settle()
        assertEquals(1, replacement)
        assertNotNull(prefetch.capture(choice))
        coordinator.ctdbMediaChanged(null)
        assertNull(prefetch.capture(choice))
    }

    @Test fun serviceEjectDuringRotationCancelsPreRipNetworkButKeepsHandedOffProof() {
        toc = org.open2352.player.scsi.Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,32))
        launch(true); bind()
        val coordinator = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as RipCoordinator
        val pending = mutableListOf<Runnable>()
        var sends = 0
        val root = activity.noBackupFilesDir
        val consent = CtdbDirectConsent({ root }, true, true,
            CtdbLookupRepository(offlineClient { sends++; OfflineHttps(it) }, { pending.add(it) }), { it.run() }, { true })
        coordinator.attachCtdb(consent) { fail("Stale UI delivery") }
        coordinator.commitOptions(RipOptions().linked(fixtureChoice(CtdbLocalChoices(false, false))))
        val choice = coordinator.options.ctdbDirect!!
        val prefetch = RipCoordinator::class.java.getDeclaredField("prefetch").apply { isAccessible = true }
            .get(coordinator) as org.open2352.player.rip.verification.ctdb.CtdbPrefetch
        val handoff = prefetch.capture(choice)!!
        val store = org.open2352.player.rip.verification.VerificationJobStore(root)
        store.begin(toc.discSnapshot.layout!!.tracks).use { sink ->
            handoff.bind(sink, "1:16:0|170:16:32")
            coordinator.detachUi(activity)
            service.setUiListener(null)
            service.onState(org.open2352.player.engine.CdPlayer.STATE_NO_DISC)
            assertNull(prefetch.capture(choice))
            pending.single().run(); settle()
            assertEquals(0, sends)
            assertTrue(java.io.File(root, "verification-jobs/${sink.jobId}/ctdb-direct").isFile)
        }
    }

    private fun heldApply(): () -> Unit {
        toc = org.open2352.player.scsi.Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,32))
        launch(true); bind()
        val coordinator = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as RipCoordinator
        val consent = CtdbDirectConsent({ activity.noBackupFilesDir }, true, true,
            CtdbLookupRepository(offlineClient { error("No network") }, { fail() }), { it.run() })
        org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }
            .set(service.getPlayer(), org.open2352.player.scsi.DriveSpeedSnapshot(9))
        coordinator.attachCtdb(consent)
        assertTrue(coordinator.requestSettings())
        var release: (() -> Unit)? = null
        Engine.idleProbe = { complete -> release = { complete(org.open2352.player.scsi.SessionProof.UNSUPPORTED) } }
        coordinator.commitOptions(RipOptions().linked(fixtureChoice(CtdbLocalChoices(false, false))))
        coordinator.appliedOptions()
        assertTrue(service.getPlayer()!!.sessionProbeBusy)
        return release!!
    }

    @Test fun heldApplyDefersPermissionUntilReleaseAndNeverRepeatsBeginOnGrant() {
        val release = heldApply()
        click(R.id.btn_play); click(R.id.btn_play)
        assertNull(Shadows.shadowOf(activity).lastRequestedPermission)
        assertTrue(text(R.id.toast).contains("停止"))
        release(); settle()
        assertEquals(1001, Shadows.shadowOf(activity).lastRequestedPermission.requestCode)
        assertEquals(0, ripStarts)
        activity.onRequestPermissionsResult(1001, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        awaitHandoff()
        assertEquals(1, ripStarts)
    }

    @Test fun heldApplyThenRotationCancelsRipEvenAfterResume() {
        val release = heldApply()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_play)
        val retained = activity.onRetainNonConfigurationInstance()
        destroy()
        controller = Robolectric.buildActivity(MainActivity::class.java)
        Shadows.shadowOf(controller!!.get()).setLastNonConfigurationInstance(retained)
        controller!!.create().start().resume().visible(); activity = controller!!.get()
        release(); settle()
        assertEquals(0, ripStarts)
    }

    @Test fun heldApplyDuringStorageGrantResumesAfterProbeWithoutAnotherPrompt() {
        val firstRelease = heldApply()
        firstRelease()
        click(R.id.btn_play)
        val permission = Shadows.shadowOf(activity).lastRequestedPermission
        assertNotNull(permission)
        val coordinator = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as RipCoordinator
        lateinit var release: () -> Unit
        Engine.idleProbe = { complete -> release = { complete(org.open2352.player.scsi.SessionProof.UNSUPPORTED) } }
        coordinator.appliedOptions()
        activity.onRequestPermissionsResult(1001, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        assertEquals(0, ripStarts)
        release(); settle()
        assertSame(permission, Shadows.shadowOf(activity).lastRequestedPermission)
        assertEquals(1, ripStarts)
    }

    @Test fun heldApplyThenChangedOptionsRequiresFreshRequest() {
        val release = heldApply()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_play)
        val coordinator = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as RipCoordinator
        coordinator.commitOptions(RipOptions(speed = 4))
        click(R.id.btn_play)
        assertTrue(text(R.id.toast), text(R.id.toast).contains("重试"))
        release(); settle()
        assertEquals(0, ripStarts)
    }

    @Test fun heldApplyThenDisconnectDoesNotReplayPlay() {
        val release = heldApply()
        click(R.id.btn_stop); click(R.id.btn_play)
        service.deviceDetached()
        release(); settle()
        assertTrue(commands.isEmpty()); assertEquals(0, ripStarts)
    }

    @Test fun heldApplyThenStartDefersOneRipUntilProbeReturns() {
        val release = heldApply()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_play); click(R.id.btn_play)
        assertEquals(0, ripStarts); assertFalse(service.ripDriveOccupied)
        release(); settle()
        assertEquals(1, ripStarts)
    }

    @Test fun heldApplyThenPlayDefersOnePlaybackUntilProbeReturns() {
        val release = heldApply()
        click(R.id.btn_stop); click(R.id.btn_play); click(R.id.btn_play)
        assertTrue(commands.isEmpty())
        release(); settle()
        assertEquals(listOf("play"), commands)
    }

    @Test fun heldApplyThenStopDoesNotReplayPlayback() {
        val release = heldApply()
        click(R.id.btn_stop); click(R.id.btn_play); click(R.id.btn_stop)
        release(); settle()
        assertTrue(commands.isEmpty()); assertEquals(0, ripStarts)
    }

    @Test fun heldApplyThenReplacementNeverStartsOldRip() {
        val release = heldApply()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.btn_play)
        toc = twoTrackDisc()
        release(); settle()
        assertEquals(0, ripStarts)
    }

    @Test fun appliedOptInWithoutIdleOwnershipExplainsWhyProofIsDeferred() {
        toc = org.open2352.player.scsi.Toc.parse(byteArrayOf(0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,32))
        launch(true); bind()
        val coordinator = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as RipCoordinator
        val consent = CtdbDirectConsent({ activity.noBackupFilesDir }, true, true,
            CtdbLookupRepository(offlineClient { error("No permission to send") }, { fail() }), { it.run() })
        coordinator.attachCtdb(consent)
        coordinator.commitOptions(RipOptions().linked(fixtureChoice(CtdbLocalChoices(false, false))))
        coordinator.appliedOptions()
        settle()
        assertTrue(text(R.id.toast), text(R.id.toast).contains("整盘抓轨"))
        assertEquals(0, ripStarts)
    }

    @Test fun obsoleteInvalidationCannotClearReplacementGenerationOnTheSameDrive() {
        launch(true); bind(); openSettings()
        val speed = org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }
        speed.set(service.getPlayer(), org.open2352.player.scsi.DriveSpeedSnapshot(10))
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        click(R.id.rip_confirm); settle()
        val listener = handedListener!!
        try {
            val replacement = org.open2352.player.scsi.DriveSpeedSnapshot(11)
            speed.set(service.getPlayer(), replacement)
            listener.onMediaInvalidated()
            assertSame(replacement, speed.get(service.getPlayer()))
        } finally { listener.onTerminated(org.open2352.player.rip.RipSummary(0, 1, false)) }
    }

    @Test fun directCtdbReusesAppliedDiscAcrossReconnectAndRipAndInvalidatesOldCallbacks() {
        fun trustedDisc() = org.open2352.player.scsi.Toc.parse(byteArrayOf(
            0,18,1,1,0,16,1,0,0,0,0,0,0,16,-86,0,0,0,0,32))
        toc = trustedDisc()
        launch(true); bind()
        val coordinator = MainActivity::class.java.getDeclaredField("ripCoordinator").apply { isAccessible = true }
            .get(activity) as RipCoordinator
        val pending = mutableListOf<Runnable>()
        var sends = 0
        val consent = CtdbDirectConsent({ activity.noBackupFilesDir }, true, true,
            CtdbLookupRepository(offlineClient { sends++; OfflineHttps(it) }, { pending.add(it) }),
            { it.run() }, trustedSession = { true })
        var callbacks = 0
        coordinator.attachCtdb(consent) { callbacks++ }
        val local = RipOptions(verificationEnabled = true, ctdbEnabled = true)
        coordinator.commitOptions(local)
        bind()
        assertTrue(pending.isEmpty())
        val draft = local.linked(fixtureChoice(CtdbLocalChoices(true, true)))
        coordinator.commitOptions(draft)
        val granted = coordinator.options
        assertTrue(granted.ctdbDirect!!.revision > 0L)
        bind()
        assertEquals(1, pending.size)
        pending[0].run() // The result is posted, not delivered yet.
        toc = trustedDisc()
        engineListeners.last().onTrackList(toc)
        settle()
        assertEquals(0, callbacks)
        assertEquals(2, pending.size)
        assertEquals(0, ripStarts)
        assertTrue(coordinator.requestSettings())
        coordinator.commitOptions(granted)
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        coordinator.begin(); settle()
        assertEquals(1, ripStarts)
        assertEquals(2, pending.size)
        coordinator.commitOptions(granted.copy(ctdbEnabled = false))
        pending[1].run(); settle()
        assertNull(consent.access())
        assertEquals(1, sends)
        assertEquals(0, callbacks)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        coordinator.commitOptions(draft)
        coordinator.commitOptions(coordinator.options.copy(verificationEnabled = false))
        assertNull(consent.access())
    }

    @Test @Config(sdk = [21, 22, 28]) fun upgradeNeverRestoresRetiredOptionsOrGrantsServiceAccess() {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("rip", 0).edit().putBoolean("accurateRipEnabled", true)
            .putInt("driveOffsetFrames", -6).putBoolean("ctdbDirect", true).commit()
        launch(true); bind(); openSettings()
        val fields = RipOptions::class.java.declaredFields.map { it.name }
        assertFalse(fields.toString(), fields.any { it == "accurateRipEnabled" || it == "driveOffsetFrames" })
        val ids = R.id::class.java.declaredFields.map { it.name }
        assertFalse(ids.any { it in listOf("rip_accuraterip", "rip_drive_offset", "rip_offset_label") })
        assertFalse(activity.findViewById<android.widget.CheckBox>(R.id.rip_verification).isChecked)
        val direct = activity.findViewById<android.widget.CheckBox>(R.id.rip_ctdb_direct)
        assertEquals(if (CtdbDirectConsent.available) View.VISIBLE else View.GONE, direct.visibility)
        assertFalse(direct.isChecked)
        assertNull(CtdbDirectConsent.shared(activity).access())
        assertEquals(0, ripStarts)
    }

    @Test fun verificationChoicesAreLocalOnlyAndCommitOnlyOnApply() {
        launch(true); bind(); openSettings()
        val card = activity.findViewById<View>(R.id.rip_card)
        val enabled = card.findViewById<android.widget.CheckBox>(R.id.rip_verification)
        val ctdb = card.findViewById<android.widget.CheckBox>(R.id.rip_ctdb)
        val privacy = text(R.id.rip_verification_privacy)
        val scope = if (CtdbDirectConsent.available) listOf("默认关闭", "明文", "局域网", "TOC")
            else listOf("仅在本地", "未获准", "CTDB XML")
        for (notice in scope + listOf("不上传", "不提交", "自建")) assertTrue(privacy, privacy.contains(notice))
        assertFalse(enabled.isChecked)
        assertTrue(ctdb.isChecked && !ctdb.isEnabled)
        enabled.performClick(); ctdb.performClick()
        click(R.id.rip_back); settle(); openSettings()
        assertFalse(enabled.isChecked)
        assertTrue(ctdb.isChecked)
        enabled.performClick(); ctdb.performClick()
        choose(R.id.spin_format_btn, 0)
        click(R.id.rip_apply); settle(); openSettings()
        assertTrue(enabled.isChecked && !ctdb.isChecked)
        ctdb.performClick()
        click(R.id.rip_apply); settle(); openSettings()
        assertTrue(enabled.isChecked && ctdb.isChecked)
        assertFalse(card.findViewById<android.widget.CheckBox>(R.id.rip_ctdb_direct).isChecked)
        assertEquals(0, ripStarts)
    }

    @Test fun restoredVerificationDraftAndHistoryDoNotCommitOrStart() {
        launch(true); bind()
        val screen = placeholderScreen()
        var visits = 0
        val settings = org.open2352.player.ui.ripping.RipSettingsCard(
            activity, screen.cardHost, screen.ripScrim, activity.findViewById(R.id.rip_card),
            activity.findViewById(R.id.rip_menu), activity.findViewById(R.id.rip_menu_items),
            { screen.appearance.colors }, { false }, { fail() }, { fail() }, { fail() }, { fail() },
            onVerificationHistory = { visits++ })
        val draft = settings.options.copy(verificationEnabled = true, ctdbEnabled = false)
        settings.restoreDraft(draft, null); settle()
        val history = activity.findViewById<View>(R.id.rip_verification_history)
        assertEquals(View.VISIBLE, history.visibility)
        assertTrue(history.performClick())
        assertEquals(1, visits)
        assertEquals(draft, settings.captureDraft())
        assertFalse(settings.options.verificationEnabled)
        assertTrue(settings.options.ctdbEnabled)
        assertNull(settings.options.ctdbDirect)
        assertEquals(0, ripStarts)
    }

    @Test fun verificationSettingsStayAboveActionsWithoutPublicationPolicy() {
        launch(true); bind(); openSettings()
        val root = activity.findViewById<View>(R.id.rip_apply).rootView
        val mode = root.findViewWithTag<View>("extraction-mode")
        assertNull(root.findViewWithTag<View>("publication-policy"))
        assertEquals("校验方式", activity.getString(R.string.rip_spin_mode))
        assertEquals(activity.findViewById<View>(R.id.spin_format_btn).layoutParams.height,
            activity.findViewById<View>(R.id.spin_mode_btn).layoutParams.height)
        val settings = activity.findViewById<View>(R.id.spin_format_btn).parent.parent
        assertSame(settings, mode.parent.parent.parent)
        mode.performClick(); settle()
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        val names = (0 until items.childCount).map {
            ((items.getChildAt(it) as LinearLayout).getChildAt(0) as android.widget.TextView).text.toString()
        }.toSet()
        assertEquals(setOf("无校验", "多轮读取校验", "本地多轮校验与恢复"), names)
        assertFalse(org.open2352.player.ui.ripping.RipOptions().jobLine(activity).contains("发布政策"))
    }

    @Test fun stalePermissionCannotStartAfterSafeFastOptionsChange() {
        launch(true); bind()
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).denyPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        openSettings(); click(R.id.rip_confirm); settle()
        assertNotNull(Shadows.shadowOf(activity).lastRequestedPermission)
        assertEquals(0,ripStarts)
        openSettings()
        activity.findViewById<View>(R.id.rip_apply).rootView.findViewWithTag<View>("extraction-mode").performClick(); settle()
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        items.getChildAt(1).performClick(); settle(); click(R.id.rip_apply); settle()
        activity.onRequestPermissionsResult(1001,arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),intArrayOf(PackageManager.PERMISSION_GRANTED))
        settle()
        assertEquals("Old permission continuation reused changed extraction mode",0,ripStarts)
    }

    @Test fun extractionModeDraftDiscardAndCommitKeepHonestJobLabel() {
        launch(true); bind(); openSettings()
        fun modeButton() = activity.findViewById<View>(R.id.rip_apply).rootView.findViewWithTag<android.widget.TextView>("extraction-mode")
        assertTrue(modeButton().text.contains("本地多轮"))
        modeButton().performClick(); settle()
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        val fast = (0 until items.childCount).map { items.getChildAt(it) as LinearLayout }.first { row ->
            (0 until row.childCount).any { (row.getChildAt(it) as android.widget.TextView).text.contains("无校验") }
        }
        fast.performClick(); settle()
        assertTrue(modeButton().text.contains("无校验"))
        click(R.id.rip_back); settle(); openSettings()
        assertTrue(modeButton().text.contains("本地多轮"))
        modeButton().performClick(); settle()
        val reopened = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        (0 until reopened.childCount).map { reopened.getChildAt(it) as LinearLayout }.first { row ->
            (0 until row.childCount).any { (row.getChildAt(it) as android.widget.TextView).text.contains("无校验") }
        }.performClick(); settle()
        click(R.id.rip_apply); settle(); openSettings()
        assertTrue(modeButton().text.contains("无校验"))
        val fastLine = org.open2352.player.ui.ripping.RipOptions(mode = org.open2352.player.rip.secure.ExtractionMode.FastReadOnly).jobLine(activity)
        assertTrue("Fast job summary hides unverified quality", fastLine.contains("无校验"))
        val safeLine = org.open2352.player.ui.ripping.RipOptions().jobLine(activity)
        assertTrue(safeLine.contains("本地多轮"))
        assertFalse(safeLine.contains(activity.getString(R.string.rip_policy_local)))
    }

    // Missing draft commit or wrong engine arguments must fail at the handoff boundary.
    @Test fun appliedSettingsReachRipperAndUnconfirmedChangesAreDiscarded() {
        launch(true)
        bind()
        deliver(0, "Handoff album")
        Shadows.shadowOf(RuntimeEnvironment.getApplication()).grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        openSettings()
        choose(R.id.spin_format_btn, 0)
        chooseSpeed(16)
        choose(R.id.spin_compress_btn, 8)
        click(R.id.rip_apply)
        settle()
        assertEquals(0, ripStarts)
        openSettings()
        chooseSpeed(4)
        click(R.id.rip_back)
        settle()
        openSettings()
        assertEquals("FLAC", text(R.id.spin_format_value))
        assertEquals("16×", text(R.id.spin_speed_value))
        assertEquals("FLAC 8", text(R.id.spin_compress_value))
        click(R.id.rip_confirm)
        settle()
        assertEquals(1, ripStarts)
        assertSame(drive, handedDrive)
        assertSame(toc, handedToc)
        assertEquals("Handoff album", handedMeta!!.album)
        assertEquals("FLAC", handedFormat)
        assertEquals(16, handedSpeed)
        assertEquals(8, handedCompress)
        assertArrayEquals(intArrayOf(0), handedTracks)
        assertSame(activity.contentResolver, handedResolver)
        assertNull(handedTree)
        assertTrue(handedOutput!!.isDirectory)
        handedListener!!.onWarning("characterized warning")
        assertEquals("characterized warning", org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        handedListener!!.onAllDone(1, 0)
        handedListener!!.onTerminated(org.open2352.player.rip.RipSummary(1, 0, false))
        destroy()
        assertEquals(0, ripCancels)
        assertEquals(0, releases)
    }

    // The legacy storage gate must block handoff, leave denial recoverable, and resume on grant.
    @Test fun legacyStorageDenialBlocksRipAndGrantResumesWithDefaults() {
        launch(true)
        bind()
        openSettings()
        click(R.id.rip_confirm)
        settle()
        assertEquals(0, ripStarts)
        val request = Shadows.shadowOf(activity).lastRequestedPermission
        assertNotNull(request)
        assertEquals(1001, request.requestCode)
        assertArrayEquals(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), request.requestedPermissions)
        activity.onRequestPermissionsResult(1001, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            intArrayOf(PackageManager.PERMISSION_DENIED))
        assertEquals(0, ripStarts)
        assertEquals(activity.getString(R.string.perm_storage_rationale), org.robolectric.shadows.ShadowToast.getTextOfLatestToast())
        activity.onRequestPermissionsResult(1001, arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            intArrayOf(PackageManager.PERMISSION_GRANTED))
        awaitHandoff()
        assertEquals(1, ripStarts)
        assertEquals("WAV", handedFormat)
        assertEquals(8, handedSpeed)
        assertEquals(5, handedCompress)
    }

    // Removing either end of the M..P gate must not introduce a permission request outside it.
    @Test @Config(sdk = [22, 29]) fun outsideLegacyStorageRangeStartsWithoutPermissionRequest() {
        launch(true)
        bind()
        openSettings()
        click(R.id.rip_confirm)
        settle()
        assertEquals(1, ripStarts)
        assertNull(Shadows.shadowOf(activity).lastRequestedPermission)
    }

    // SDK S mutable PendingIntent and T receiver-registration branches must still deliver USB grants.
    @Test @Config(sdk = [31, 33]) fun modernUsbGrantStillConnectsOnceAfterBinding() {
        launch(false)
        bind()
        assertNull(service.getPlayer())
        grant()
        permission(true)
        assertNotNull(service.getPlayer())
        assertEquals(1, connects)
        permission(true)
        assertEquals(1, connects)
        assertEquals(0, releases)
    }

    // Parent nodes must expose field + changed value, not an unlabeled caret.
    @Test fun settingsParentsNameFieldsAndRefreshSelectedValues() {
        launch(true)
        bind()
        openSettings()
        assertEquals("格式：WAV", activity.findViewById<View>(R.id.spin_format_btn).contentDescription.toString())
        assertEquals("抓轨速度：8×", activity.findViewById<View>(R.id.spin_speed_btn).contentDescription.toString())
        choose(R.id.spin_format_btn, 0)
        chooseSpeed(16)
        choose(R.id.spin_compress_btn, 8)
        assertEquals("格式：FLAC", activity.findViewById<View>(R.id.spin_format_btn).contentDescription.toString())
        assertEquals("抓轨速度：16×", activity.findViewById<View>(R.id.spin_speed_btn).contentDescription.toString())
        assertEquals("压缩比率：FLAC 8", activity.findViewById<View>(R.id.spin_compress_btn).contentDescription.toString())
    }

    @Test fun stage3SpeedMenuDistinguishesAutomaticAndUnconfirmedRequests() {
        launch(true); bind(); openSettings()
        click(R.id.spin_speed_btn); settle()
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        val labels = (0 until items.childCount).map { index ->
            val row = items.getChildAt(index) as LinearLayout
            (0 until row.childCount).map { (row.getChildAt(it) as android.widget.TextView).text.toString() }.joinToString(" ")
        }
        assertTrue("Automatic max must be selectable", labels.any { it.contains("自动") && it.contains("最大") })
        assertTrue("Manual request is not proven support", labels.any { it.contains("8×") && it.contains("未确认") })
        val auto = labels.indexOfFirst { it.contains("自动") && it.contains("最大") }
        items.getChildAt(auto).performClick(); settle()
        click(R.id.rip_apply); settle(); openSettings()
        assertTrue(text(R.id.spin_speed_value).contains("自动"))
        val line = org.open2352.player.ui.ripping.RipOptions(speed = 0).jobLine(activity)
        assertTrue("Job summary must not claim zero physical speed", line.contains("自动") && !line.contains("0×"))
    }

    @Test fun stage3DeviceReportIsSeparateAndNotSelectableAsSupport() {
        launch(true); bind()
        val player = service.getPlayer()!!
        val field = org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }
        field.set(player, org.open2352.player.scsi.DriveSpeedSnapshot(0, 5644, 1411,
            org.open2352.player.scsi.SpeedSource.MODE_SENSE_10))
        openSettings(); click(R.id.spin_speed_btn); settle()
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        val rows = (0 until items.childCount).map { items.getChildAt(it) as LinearLayout }
        val report = rows.firstOrNull { row -> (0 until row.childCount).any {
            (row.getChildAt(it) as android.widget.TextView).text.contains("5644") } }
        assertNotNull("Raw maximum report must be separate", report)
        assertFalse("Report is not a speed choice", report!!.hasOnClickListeners())
    }

    @Test @Config(sdk = [21, 28]) fun stage3UnknownAndRangeReportsNeverBecomeDiscreteSpeedChoices() {
        launch(true); bind()
        val player = service.getPlayer()!!
        val field = org.open2352.player.engine.CdPlayer::class.java.getDeclaredField("speedSnapshot").apply { isAccessible = true }
        field.set(player, org.open2352.player.scsi.DriveSpeedSnapshot(0,
            ranges = listOf(org.open2352.player.scsi.ReadPerformanceRange(0,256,1411,5644)),
            unknownReason = org.open2352.player.scsi.SpeedUnknownReason.UNSUPPORTED))
        openSettings(); click(R.id.spin_speed_btn); settle()
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        val rows = (0 until items.childCount).map { items.getChildAt(it) as LinearLayout }
        assertEquals(7, rows.count { it.hasOnClickListeners() })
        val info = rows.filterNot { it.hasOnClickListeners() }.joinToString(" ") { row ->
            (0 until row.childCount).joinToString(" ") { (row.getChildAt(it) as android.widget.TextView).text.toString() }
        }
        assertTrue(info.contains("UNSUPPORTED"))
        assertTrue(info.contains("非离散档位"))
    }

    @Test fun reopenedAppSettingsDuringReadingOutlivePreviousDismissAnimation() = reopenedAppSettings(400, 800)
    @Test fun reopenedAppSettingsDuringReadingOnFold() = reopenedAppSettings(873, 903)
    @Test fun reopenedAppSettingsDuringReadingOnTablet() = reopenedAppSettings(990, 640)

    private fun reopenedAppSettings(width: Int, height: Int) {
        launch(true); bind(); resizeBook(width, height)
        val about = MainActivity::class.java.getDeclaredField("about").apply { isAccessible = true }
            .get(activity) as org.open2352.player.ui.about.AboutCard
        click(R.id.btn_settings); settle()
        activity.findViewById<View>(R.id.about_card).viewTreeObserver.dispatchOnPreDraw()
        settle()
        about.javaClass.getDeclaredField("openedAt").apply { isAccessible = true }.setLong(about, 0)
        activity.onBackPressed()
        val oldClose = RevealsTest.RevealFactory.animation!!
        state = org.open2352.player.engine.CdPlayer.STATE_READING_TOC
        engineListeners.last().onState(state)
        // A new user entry supersedes the outgoing session before its close completes.
        click(R.id.btn_settings)
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        resizeBook(width, height)
        activity.findViewById<View>(R.id.about_card).viewTreeObserver.dispatchOnPreDraw()
        oldClose.end()
        settle()
        assertEquals("Old close must not hide reopened Settings", View.VISIBLE,
            activity.findViewById<View>(R.id.about_scrim).visibility)
        assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.about_card).visibility)
        assertEquals(1f, activity.findViewById<View>(R.id.about_scrim).alpha, .01f)
        assertEquals(0, stops); assertEquals(0, releases); assertTrue(commands.isEmpty())
    }

    @Test fun appSettingsOpenedConnectingStayOpenAcrossUpdates() =
        appSettingsStayOpenAcrossUpdates(org.open2352.player.engine.CdPlayer.STATE_CONNECTING)

    @Test fun appSettingsOpenedReadingStayOpenAcrossUpdates() =
        appSettingsStayOpenAcrossUpdates(org.open2352.player.engine.CdPlayer.STATE_READING_TOC)

    private fun appSettingsStayOpenAcrossUpdates(openingState: Int) {
        launch(true); bind()
        val listener = engineListeners.last()
        for ((width, height) in listOf(400 to 800, 873 to 903, 990 to 640)) {
            state = openingState
            listener.onState(state)
            resizeBook(width, height)
            click(R.id.btn_settings)
            settle(); resizeBook(width, height)
            activity.findViewById<View>(R.id.about_card).viewTreeObserver.dispatchOnPreDraw()
            settle()
            fun visible(stage: String) {
                assertEquals(stage, View.VISIBLE, activity.findViewById<View>(R.id.about_scrim).visibility)
                assertEquals(stage, View.VISIBLE, activity.findViewById<View>(R.id.about_card).visibility)
                assertEquals(stage, 1f, activity.findViewById<View>(R.id.about_scrim).alpha, .01f)
            }
            visible("opened while connecting $width")
            state = org.open2352.player.engine.CdPlayer.STATE_READING_TOC
            repeat(3) { listener.onState(state); resizeBook(width, height); settle() }
            visible("reading $width")
            listener.onTrackList(toc)
            deliver(callbacks.lastIndex, "Read complete")
            state = org.open2352.player.engine.CdPlayer.STATE_READY
            listener.onState(state)
            settle(); resizeBook(width, height)
            visible("metadata $width")
            // Live fold/rotation must not dismiss the modal either.
            resizeBook(if (width == 400) 873 else 400, if (width == 400) 903 else 800)
            settle()
            visible("reflow $width")
            val about = MainActivity::class.java.getDeclaredField("about").apply { isAccessible = true }.get(activity)
            about.javaClass.getDeclaredField("openedAt").apply { isAccessible = true }.setLong(about, 0)
            activity.onBackPressed()
            settle()
            assertEquals(View.GONE, activity.findViewById<View>(R.id.about_scrim).visibility)
        }
        assertEquals(0, stops); assertEquals(0, releases)
        assertEquals(0, ripStarts); assertEquals(0, ripCancels); assertTrue(commands.isEmpty())
    }

    private fun settle() {
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(1, TimeUnit.SECONDS)
        awaitHandoff()
    }

    private fun openSettings() {
        click(R.id.btn_rip)
        settle()
    }
    private fun chooseSpeed(value: Int) {
        click(R.id.spin_speed_btn)
        settle()
        val label = activity.getString(if (value == 0) R.string.rip_speed_auto else R.string.rip_speed_value_fmt, value)
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        val matching = (0 until items.childCount).map { items.getChildAt(it) as LinearLayout }.filter { row ->
            row.hasOnClickListeners() && (row.getChildAt(0) as android.widget.TextView).text.toString() == label
        }
        assertEquals("Unique selectable speed label: $label", 1, matching.size)
        assertTrue(matching.single().performClick())
        settle()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.rip_menu).visibility)
    }
    private fun choose(id: Int, index: Int) {
        click(id)
        settle()
        val items = activity.findViewById<LinearLayout>(R.id.rip_menu_items)
        assertTrue(items.getChildAt(index).performClick())
        settle()
        assertEquals(View.GONE, activity.findViewById<View>(R.id.rip_menu).visibility)
    }
}
