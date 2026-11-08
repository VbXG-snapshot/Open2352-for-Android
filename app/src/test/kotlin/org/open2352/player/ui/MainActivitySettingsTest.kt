package org.open2352.player.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.os.Bundle
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.open2352.player.R
import org.open2352.player.meta.AlbumMeta
import org.open2352.player.ui.playback.PlaybackScreen
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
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
        val bitmap = Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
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
        }
        assertArtwork()
        for (position in listOf(0, 1)) {
            selectPlaceholderTheme(position)
            assertArtwork()
            repeat(3) { bind(); assertArtwork() }
        }
        assertEquals(1, callbacks.size)
        bitmap.recycle()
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
        assertEquals("characterized warning", text(R.id.toast))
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
        assertEquals(activity.getString(R.string.perm_storage_rationale), text(R.id.toast))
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
